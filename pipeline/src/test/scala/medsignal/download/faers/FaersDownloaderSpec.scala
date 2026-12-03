package medsignal.download.faers

import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import scala.jdk.CollectionConverters._
import scala.util.Using

import com.typesafe.config.ConfigFactory
import medsignal.download.faers.FakeFetcher.{fixture, page, zipOf, zipUrl, Page}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class FaersDownloaderSpec extends AnyFlatSpec with should.Matchers {

  private val first = FaersQuarter(2014, 3)
  private val old = "faers_ascii_2015Q1.zip"
  private val recent = "faers_ascii_2024q3.zip"
  private val fixedTime = Instant.parse("2026-12-03T05:00:00Z")

  private def tempDataDir(): Path = Files.createTempDirectory("medsignal-faers")

  /** The two fixture quarters behind a two-link listing page. */
  private def twoQuarters(): FakeFetcher =
    FakeFetcher(
      Page -> page(recent, old),
      zipUrl(old) -> fixture("tiny_2015Q1.zip"),
      zipUrl(recent) -> fixture("tiny_2024q3.zip")
    )

  private def quiet(
      sleeps: AtomicReference[Vector[Long]] = new AtomicReference(Vector.empty)
  ): FaersDownloader.Options =
    FaersDownloader.Options(
      sleep = millis => { sleeps.updateAndGet(all => all :+ millis); () },
      now = () => fixedTime
    )

  private def run(
      fetcher: Fetcher,
      dataDir: Path,
      only: Option[FaersQuarter] = None,
      options: FaersDownloader.Options = quiet()
  ) =
    FaersDownloader.run(fetcher, dataDir, Page, first, only, options)

  private def manifest(dataDir: Path): Seq[ManifestRow] =
    FaersManifest.read(FaersDownloader.manifestPath(dataDir)).getOrElse(Nil)

  private def files(dir: Path): List[String] =
    if (!Files.exists(dir)) Nil
    else Using.resource(Files.list(dir))(_.iterator().asScala.map(_.getFileName.toString).toList.sorted)

  private def sha256(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  behavior of "FaersDownloader.run"

  it should "download two quarters and write two manifest rows" in {
    val dataDir = tempDataDir()
    run(twoQuarters(), dataDir) shouldBe Right(Summary(listed = 2, downloaded = 2, skipped = 0, failed = Nil))

    val faers = FaersDownloader.faersDir(dataDir)
    files(faers) shouldBe List("2015Q1", "2024Q3", "manifest.tsv", "zips")
    files(faers.resolve("zips")) shouldBe List(old, recent)
    files(faers.resolve("2015Q1")) shouldBe List("DEMO.txt", "DRUG.txt", "INDI.txt", "OUTC.txt", "REAC.txt")
    files(faers.resolve("2024Q3")) shouldBe List(
      "DELETED.txt",
      "DEMO.txt",
      "DRUG.txt",
      "INDI.txt",
      "OUTC.txt",
      "REAC.txt"
    )

    val rows = manifest(dataDir)
    rows.map(_.quarter) shouldBe Seq("2015Q1", "2024Q3")
    val row = rows.last
    row.url shouldBe zipUrl(recent)
    row.zipFile shouldBe recent
    row.bytes shouldBe fixture("tiny_2024q3.zip").length.toLong
    row.sha256 shouldBe sha256(fixture("tiny_2024q3.zip"))
    row.downloadedAt shouldBe "2026-12-03T05:00:00Z"
    row.files shouldBe Seq("DELETED.txt", "DEMO.txt", "DRUG.txt", "INDI.txt", "OUTC.txt", "REAC.txt")
    Files.readAllBytes(faers.resolve("zips").resolve(recent)) shouldBe fixture("tiny_2024q3.zip")
  }

  it should "download nothing on a second run, and request only the listing" in {
    val dataDir = tempDataDir()
    run(twoQuarters(), dataDir)
    val second = twoQuarters()
    run(second, dataDir) shouldBe Right(Summary(listed = 2, downloaded = 0, skipped = 2, failed = Nil))
    second.requests shouldBe Vector(Page)
    manifest(dataDir) should have length 2
  }

  it should "re-download when the zip is missing or has another size" in {
    val dataDir = tempDataDir()
    run(twoQuarters(), dataDir)
    val zips = FaersDownloader.zipsDir(dataDir)
    Files.delete(zips.resolve(old))
    Files.write(zips.resolve(recent), "cut short".getBytes("UTF-8"))

    val again = twoQuarters()
    run(again, dataDir) shouldBe Right(Summary(listed = 2, downloaded = 2, skipped = 0, failed = Nil))
    again.requests shouldBe Vector(Page, zipUrl(old), zipUrl(recent))
    Files.size(zips.resolve(recent)) shouldBe fixture("tiny_2024q3.zip").length.toLong
  }

  it should "report a quarter whose zip lacks DRUG as failed and continue" in {
    val dataDir = tempDataDir()
    val broken = "faers_ascii_2019q2.zip"
    val withoutDrug =
      zipOf(Seq("DEMO", "REAC", "OUTC", "INDI").map(t => s"ascii/${t}19Q2.txt" -> "h\r\n1\r\n"): _*)
    val fetcher = FakeFetcher(
      Page -> page(old, broken, recent),
      zipUrl(old) -> fixture("tiny_2015Q1.zip"),
      zipUrl(broken) -> withoutDrug,
      zipUrl(recent) -> fixture("tiny_2024q3.zip")
    )
    val summary = run(fetcher, dataDir).getOrElse(fail("the run did not start"))
    (summary.listed, summary.downloaded, summary.skipped) shouldBe ((3, 2, 0))
    summary.failed should have length 1
    summary.failed.head should (startWith("2019Q2: ") and include("missing DRUG.txt"))
    manifest(dataDir).map(_.quarter) shouldBe Seq("2015Q1", "2024Q3")
  }

  it should "try again after a failed download, waiting twice as long each time" in {
    val dataDir = tempDataDir()
    val sleeps = new AtomicReference(Vector.empty[Long])
    val flaky = new FakeFetcher(
      Map(
        Page -> Seq(Right(page(old))),
        zipUrl(old) -> Seq(
          Left("connection reset"),
          Left("connection reset"),
          Right(fixture("tiny_2015Q1.zip"))
        )
      )
    )
    val options = quiet(sleeps).copy(attempts = 3, pauseMillis = 100L, gapMillis = 7L)
    run(flaky, dataDir, options = options) shouldBe Right(Summary(1, 1, 0, Nil))
    flaky.requests.count(_ == zipUrl(old)) shouldBe 3
    sleeps.get() shouldBe Vector(7L, 100L, 200L)
  }

  it should "report the quarter as failed when every try fails, leaving no partial file behind" in {
    val dataDir = tempDataDir()
    val down =
      new FakeFetcher(Map(Page -> Seq(Right(page(old))), zipUrl(old) -> Seq(Left("connection reset"))))
    val summary =
      run(down, dataDir, options = quiet().copy(attempts = 2)).getOrElse(fail("the run did not start"))
    summary.failed shouldBe Seq("2015Q1: connection reset")
    down.requests.count(_ == zipUrl(old)) shouldBe 2
    files(FaersDownloader.zipsDir(dataDir)) shouldBe Nil
    manifest(dataDir) shouldBe empty
  }

  it should "download only the quarter asked for" in {
    val dataDir = tempDataDir()
    val fetcher = twoQuarters()
    run(fetcher, dataDir, only = Some(FaersQuarter(2024, 3))) shouldBe Right(Summary(1, 1, 0, Nil))
    fetcher.requests shouldBe Vector(Page, zipUrl(recent))
  }

  it should "not start when the listing cannot be fetched or has no links" in {
    run(new FakeFetcher(Map.empty), tempDataDir()).left.map(_.contains("HTTP 404")) shouldBe Left(true)
    run(FakeFetcher(Page -> "<html>no links</html>".getBytes("UTF-8")), tempDataDir()).left
      .map(_.contains("no quarterly zip links found")) shouldBe Left(true)
    run(twoQuarters(), tempDataDir(), only = Some(FaersQuarter(2020, 1))).left
      .map(_.contains("for 2020Q1")) shouldBe Left(true)
  }

  behavior of "FaersDownloader.execute"

  private def execute(args: Seq[String], dataDir: Path, fetcher: Fetcher): (Int, Vector[String]) = {
    val printed = new AtomicReference(Vector.empty[String])
    val config = ConfigFactory
      .parseMap(
        Map[String, AnyRef](
          "medsignal.dataDir" -> dataDir.toString,
          "medsignal.faers.listingUrl" -> Page
        ).asJava
      )
      .withFallback(ConfigFactory.load())
    val code = FaersDownloader.execute(
      args,
      config,
      line => { printed.updateAndGet(_ :+ line); () },
      _ => fetcher,
      _ => ()
    )
    (code, printed.get())
  }

  it should "print the summary, then Nothing to download on a second run" in {
    val dataDir = tempDataDir()
    val (firstCode, firstOutput) = execute(Nil, dataDir, twoQuarters())
    firstCode shouldBe 0
    firstOutput.last shouldBe "listed 2, downloaded 2, already on disk 0, failed 0"
    firstOutput.count(_.contains(": downloaded ")) shouldBe 2

    val (secondCode, secondOutput) = execute(Nil, dataDir, twoQuarters())
    secondCode shouldBe 0
    secondOutput shouldBe Vector("listed 2, downloaded 0, already on disk 2, failed 0", "Nothing to download")
  }

  it should "return 1 and name the quarter when one fails" in {
    val failing =
      new FakeFetcher(Map(Page -> Seq(Right(page(old))), zipUrl(old) -> Seq(Left("connection reset"))))
    val (code, output) = execute(Nil, tempDataDir(), failing)
    code shouldBe 1
    output should contain("  failed: 2015Q1: connection reset")
    output should not contain "Nothing to download"
  }

  it should "accept --only and reject other arguments" in {
    val (code, output) = execute(Seq("--only", "2024q3"), tempDataDir(), twoQuarters())
    code shouldBe 0
    output.last shouldBe "listed 1, downloaded 1, already on disk 0, failed 0"
    execute(Seq("--everything"), tempDataDir(), twoQuarters()) shouldBe ((1, Vector(FaersDownloader.usage)))
    execute(Seq("--only", "soon"), tempDataDir(), twoQuarters())._1 shouldBe 1
  }
}
