package medsignal.download

import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

class DailyMedDownloaderSpec extends AnyFlatSpec with Matchers with EitherValues:

  private val idA = "98258e5f-5dd0-4a3e-8eec-1600bbe4eb41"
  private val idB = "5f6da02c-aec6-2129-e063-6294a90abb11" // the id in label_rx.xml
  private val idC = "5f949b81-ad41-60b3-e063-6394a90a638c"
  private val idD = "bbd5475c-fab7-476c-b0cf-dc6ca8392fe3"

  private def xml(id: String, version: Int, fixture: String = "label_rx.xml"): Array[Byte] =
    Fixtures
      .text(fixture)
      .replace(idB, id)
      .replace("versionNumber value=\"4\"", s"versionNumber value=\"$version\"")
      .getBytes(StandardCharsets.UTF_8)

  private def history(versions: Int*): Array[Byte] =
    val items = versions.map(v => s"""{"spl_version": $v, "published_date": "Jan 01, 2026"}""").mkString(",")
    s"""{"data": {"history": [$items]}, "metadata": {"total_pages": 1}}""".getBytes(StandardCharsets.UTF_8)

  private val noLabels = """{"data": [], "metadata": {"total_pages": 0}}""".getBytes(StandardCharsets.UTF_8)

  /** Sitagliptin has a, b, c and d over two pages; metformin has the first page, so a and b again. */
  private val site: Map[String, Array[Byte]] = Map(
    DailyMedApi.listUrl("sitagliptin", 1) -> Fixtures.bytes("spls_page1.json"),
    DailyMedApi.listUrl("sitagliptin", 2) -> Fixtures.bytes("spls_page2.json"),
    DailyMedApi.listUrl("metformin", 1) -> Fixtures
      .text("spls_page1.json")
      .replace("\"total_pages\": 2", "\"total_pages\": 1")
      .getBytes(StandardCharsets.UTF_8),
    DailyMedApi.historyUrl(idA) -> history(1),
    DailyMedApi.historyUrl(idB) -> history(4, 3),
    DailyMedApi.historyUrl(idC) -> history(1),
    DailyMedApi.historyUrl(idD) -> history(1),
    DailyMedApi.versionUrl(idA, 1) -> xml(idA, 1),
    DailyMedApi.versionUrl(idB, 4) -> Fixtures.bytes("version.zip"),
    DailyMedApi.versionUrl(idB, 3) -> xml(idB, 3),
    DailyMedApi.versionUrl(idC, 1) -> xml(idC, 1),
    DailyMedApi.versionUrl(idD, 1) -> xml(idD, 1)
  )

  private def fake(pages: Map[String, Array[Byte]]): Http =
    url => pages.get(url).toRight(s"HTTP 404 $url")

  private def newDataDir(): Path =
    val dir = Files.createTempDirectory("i4")
    Files.createDirectories(dir.resolve("reference"))
    Files.copy(Fixtures.path("formulary.csv"), dir.resolve("reference").resolve("formulary.csv"))
    dir

  private def run(
      dir: Path,
      pages: Map[String, Array[Byte]] = site,
      change: Options => Options = identity
  ): Summary = DailyMedDownloader.run(fake(pages), dir, change(Options(dir))).value

  private def saved(dir: Path, id: String, version: Int): Path =
    dir.resolve("raw").resolve("dailymed").resolve(id).resolve(s"$version.xml")

  private def manifest(dir: Path): Seq[ManifestRow] =
    LabelManifest.read(dir.resolve("raw").resolve("dailymed").resolve("manifest.tsv")).value

  behavior of "DailyMedDownloader"

  it should "follow paging across two pages" in {
    val summary = run(newDataDir())
    summary.setIds shouldBe 4
    summary.versionsListed shouldBe 5
    summary.downloaded shouldBe 5
    summary.failed shouldBe empty
  }

  it should "save each version under setId/version.xml with its size and checksum" in {
    val dir = newDataDir()
    run(dir)
    Files.readAllBytes(saved(dir, idB, 3)) shouldBe xml(idB, 3)
    val row = manifest(dir).find(r => r.setId == idB && r.version == 3).get
    row.bytes shouldBe xml(idB, 3).length
    row.sha256 should fullyMatch regex "[0-9a-f]{64}"
    row.file shouldBe s"${idB}/3.xml"
  }

  it should "extract the XML from a zip and drop images" in {
    val dir = newDataDir()
    run(dir)
    Files.readAllBytes(saved(dir, idB, 4)) shouldBe Fixtures.bytes("label_rx.xml")
    saved(dir, idB, 4).getParent.toFile.list().toSet shouldBe Set("3.xml", "4.xml")
  }

  it should "download nothing on a second run" in {
    val dir = newDataDir()
    run(dir)
    val before = manifest(dir)
    val second = run(dir, site.filterNot(_._1.contains("getFile")))
    second.downloaded shouldBe 0
    second.alreadyPresent shouldBe 5
    second.failed.size shouldBe 0
    manifest(dir) shouldBe before
  }

  it should "fetch again a version whose file is gone" in {
    val dir = newDataDir()
    run(dir)
    Files.delete(saved(dir, idC, 1))
    run(dir).downloaded shouldBe 1
    Files.exists(saved(dir, idC, 1)) shouldBe true
  }

  it should "skip a non-prescription label and record it" in {
    val dir = newDataDir()
    val pages = site.updated(DailyMedApi.versionUrl(idB, 4), xml(idB, 4, "label_otc.xml"))
    val summary = run(dir, pages)
    summary.skipped shouldBe 1
    Files.exists(saved(dir, idB, 4)) shouldBe false
    Files.exists(saved(dir, idB, 3)) shouldBe false
    Files.readString(dir.resolve("raw").resolve("dailymed").resolve("skipped.tsv")) should
      include(s"${idB}\tsitagliptin\tdocument type 34390-5")
    run(dir, pages).skipped shouldBe 1
  }

  it should "keep an older version that has the earlier prescription code" in {
    val dir = newDataDir()
    val older = new String(xml(idB, 3), StandardCharsets.UTF_8).replace("34391-3", "45129-4")
    val summary =
      run(dir, site.updated(DailyMedApi.versionUrl(idB, 3), older.getBytes(StandardCharsets.UTF_8)))
    summary.failed.size shouldBe 0
    Files.exists(saved(dir, idB, 3)) shouldBe true
  }

  it should "save a set id found under two ingredients once, for the first" in {
    val dir = newDataDir()
    run(dir)
    manifest(dir).filter(_.setId == idA).map(_.ingredient) shouldBe Seq("sitagliptin")
  }

  it should "report a 404 for one version and continue" in {
    val dir = newDataDir()
    val summary = run(dir, site - DailyMedApi.versionUrl(idB, 4))
    summary.failed.map(_.item) shouldBe Seq(s"${idB}/4")
    summary.unavailable shouldBe 1
    summary.downloaded shouldBe 4
    Files.exists(saved(dir, idB, 3)) shouldBe true
  }

  it should "reject a file of another version" in {
    val dir = newDataDir()
    val summary = run(dir, site.updated(DailyMedApi.versionUrl(idB, 3), xml(idB, 2)))
    summary.failed.map(_.reason) shouldBe Seq("the file has version 2")
    Files.exists(saved(dir, idB, 3)) shouldBe false
  }

  it should "write no label files with --list-only" in {
    val dir = newDataDir()
    val summary = run(dir, change = _.copy(listOnly = true))
    summary.versionsListed shouldBe 5
    summary.downloaded shouldBe 0
    Files.exists(dir.resolve("raw")) shouldBe false
  }

  it should "list an ingredient that has no prescription label" in {
    run(newDataDir(), site.updated(DailyMedApi.listUrl("metformin", 1), noLabels)).noLabel shouldBe
      Seq("metformin")
  }

  it should "stop at --max-setids and take one ingredient" in {
    run(newDataDir(), change = _.copy(maxSetIds = 2)).setIds shouldBe 2
    run(newDataDir(), change = _.copy(ingredient = Some("metformin"))).setIds shouldBe 2
  }

  it should "limit the labels of an ingredient" in {
    val pages =
      DailyMedApi.brandCategories.map(k => DailyMedApi.brandListUrl("sitagliptin", k, 1) -> noLabels)
    val change = (o: Options) => o.copy(perIngredient = 1, ingredient = Some("sitagliptin"))
    val dir = newDataDir()
    run(dir, site ++ pages, change).labelsFound shouldBe 4
    manifest(dir).map(_.setId).distinct shouldBe Seq(idB)
  }

  it should "read its options and refuse unknown ones" in {
    val start = Options(Paths.get("data"))
    DailyMedDownloader
      .parse(List("--data-dir", "x", "--max-setids", "3", "--per-ingredient", "0"), start)
      .value shouldBe start.copy(dataDir = Paths.get("x"), maxSetIds = 3, perIngredient = 0)
    DailyMedDownloader.parse(List("--requests-per-second", "0"), start).isLeft shouldBe true
    DailyMedDownloader.parse(List("--data-dir"), start).isLeft shouldBe true
  }
