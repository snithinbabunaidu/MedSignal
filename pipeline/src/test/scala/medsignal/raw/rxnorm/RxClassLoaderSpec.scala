package medsignal.raw.rxnorm

import java.nio.file.{Files, Path}

import medsignal.common.{
  Cadence,
  Delta,
  ManifestEntry,
  Reject,
  RunContext,
  SparkTestSession,
  StageResult,
  Tables
}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** What one load left behind, read back once so that later loads in the suite cannot change it. */
final case class RxClassRun(
    ctx: RunContext,
    result: StageResult,
    table: Seq[RxClassMember],
    rejects: Seq[Reject],
    requests: Vector[String],
    dir: Path
)

class RxClassLoaderSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val Base = "https://example.test/REST/rxclass"
  private val Today = "20261203"

  // fixtures: three saved real responses, and one hand-made response without classes
  private val Canagliflozin = "1373458"
  private val Ciprofloxacin = "2551"
  private val Levothyroxine = "10582"
  private val NoClasses = RxClassLoaderSpec.NoClasses

  private val formulary = Seq(
    FormularyDrug(Canagliflozin, "canagliflozin", "SGLT2 inhibitor", "Test row one"),
    FormularyDrug(Ciprofloxacin, "ciprofloxacin", "Fluoroquinolone", "Test row two"),
    FormularyDrug(NoClasses, "no classes", "Hospital common", "Test row three")
  )

  private def url(rxcui: String): String = s"$Base/class/byRxcui.json?rxcui=$rxcui&relaSource=ATC"

  private def fixtures: Seq[(String, Array[Byte])] =
    Seq(Canagliflozin, Ciprofloxacin, NoClasses).map(id => url(id) -> FakeHttp.fixture(s"rxclass/$id.json"))

  /** A folder of its own for the responses, so "already saved" is what the test made it. */
  private def responsesDir(): Path = Files.createTempDirectory(dataDir, "rxclass-responses")

  private def client(http: HttpSource, dir: Path): RxClassClient = new RxClassClient(http, Base, "ATC", dir)

  private def writeFormulary(rows: Seq[FormularyDrug]): Unit =
    Delta.overwrite(rows.toDS(), Tables.raw("formulary"))

  private def table: Seq[RxClassMember] =
    Delta.read[RxClassMember](Tables.raw("rxclass")).collect().toSeq.sortBy(m => (m.rxcui, m.classId))

  private def rejectsOf(ctx: RunContext): Seq[Reject] =
    Delta
      .readOrEmpty[Reject](Tables.ops("rejects"))
      .filter(_.runId == ctx.runId)
      .collect()
      .toSeq
      .sortBy(_.file)

  /** Writes the formulary, loads, and reads back what the load wrote. */
  private def run(
      drugs: Seq[FormularyDrug],
      http: FakeHttp,
      dir: Path = responsesDir(),
      cadence: Cadence = Cadence.Full
  ): RxClassRun = {
    writeFormulary(drugs)
    val ctx = testContext(cadence)
    val result = RxClassLoader.load(ctx, client(http, dir), Today)
    RxClassRun(ctx, result, table, rejectsOf(ctx), http.requests, dir)
  }

  /** The three formulary drugs and their fixture responses, loaded once. */
  private lazy val standard: RxClassRun = run(formulary, FakeHttp(fixtures: _*))

  behavior of "RxClassLoader"

  it should "do nothing when raw.formulary is missing or empty" in {
    val http = FakeHttp(fixtures: _*)
    val dir = responsesDir()
    RxClassLoader.load(testContext(), client(http, dir), Today) shouldBe StageResult(0L, 0L, 0L)

    writeFormulary(Nil)
    RxClassLoader.load(testContext(), client(http, dir), Today) shouldBe StageResult(0L, 0L, 0L)

    http.requests shouldBe empty
    Delta.exists(Tables.raw("rxclass")) shouldBe false
  }

  it should "write one row per ingredient and class" in {
    standard.table shouldBe RxClassLoaderSpec.Expected
    // six class entries were read; one of them is about a combination
    standard.result shouldBe StageResult(rowsIn = 6L, rowsOut = 5L, rowsRejected = 1L)
    standard.requests.sorted shouldBe Seq(Canagliflozin, Ciprofloxacin, NoClasses).map(url).sorted
  }

  it should "leave out the class of a combination that contains the ingredient" in {
    // the saved response for canagliflozin also lists the class of "canagliflozin / metformin"
    new String(FakeHttp.fixture(s"rxclass/$Canagliflozin.json"), "UTF-8") should include("A10BD")
    standard.table.filter(_.rxcui == Canagliflozin) shouldBe Seq(
      RxClassMember(Canagliflozin, "A10BK", "Sodium-glucose co-transporter 2 (SGLT2) inhibitors")
    )
  }

  it should "save each response unchanged" in {
    Seq(Canagliflozin, Ciprofloxacin, NoClasses).foreach { id =>
      Files.readAllBytes(standard.dir.resolve(s"$id.json")) shouldBe FakeHttp.fixture(s"rxclass/$id.json")
    }
  }

  it should "produce a reject for an ingredient with no class" in {
    standard.rejects.map(r => (r.source, r.file, r.line, r.raw, r.reason)) shouldBe Seq(
      ("rxclass", s"$NoClasses.json", 0L, "{}", "no class returned")
    )
    standard.table.map(_.rxcui) should not contain NoClasses
  }

  it should "record the formulary list in the run manifest" in {
    val id = RxClassLoader.listId(formulary.map(_.rxcui))
    id should fullyMatch regex "[0-9a-f]{16}"
    RxClassLoader.listId(Seq("2", "1")) shouldBe RxClassLoader.listId(Seq("1", "2", "2"))

    standard.result.rowsOut shouldBe 5L
    val entries = Delta
      .read[ManifestEntry](Tables.ops("run_manifest"))
      .filter(e => e.source == "rxclass" && e.unit == id)
      .collect()
    entries should not be empty
    entries.map(e => (e.checksum, e.watermark)).toSet shouldBe Set((id, Some(Today)))
  }

  it should "have the schema of RxClassMember" in {
    standard.table should not be empty
    val written = spark.read.format("delta").load(Tables.raw("rxclass")).schema
    written.map(f => f.name -> f.dataType) shouldBe
      Encoders.product[RxClassMember].schema.map(f => f.name -> f.dataType)
  }

  it should "not refetch saved responses, except under the full cadence" in {
    val quarterly = run(formulary, FakeHttp(fixtures: _*), standard.dir, Cadence.Quarterly)
    quarterly.requests shouldBe empty
    quarterly.table shouldBe RxClassLoaderSpec.Expected

    val full = run(formulary, FakeHttp(fixtures: _*), standard.dir, Cadence.Full)
    full.requests should have length 3
    full.table shouldBe RxClassLoaderSpec.Expected
  }

  it should "keep a class given for a salt of the ingredient" in {
    // the saved response for levothyroxine has one entry, and it is about levothyroxine sodium
    val http = FakeHttp(url(Levothyroxine) -> FakeHttp.fixture(s"rxclass/$Levothyroxine.json"))
    val salt = run(Seq(FormularyDrug(Levothyroxine, "levothyroxine", "Hospital common", "Test row")), http)
    salt.result shouldBe StageResult(1L, 1L, 0L)
    salt.table shouldBe Seq(RxClassMember(Levothyroxine, "H03AA", "Thyroid hormones"))
  }

  it should "produce a reject for a response that is not JSON, and for an empty one" in {
    val http = FakeHttp(
      url(Canagliflozin) -> FakeHttp.fixture(s"rxclass/$Canagliflozin.json"),
      url(Ciprofloxacin) -> "<html>Service unavailable</html>".getBytes("UTF-8"),
      url(NoClasses) -> Array.emptyByteArray
    )
    val broken = run(formulary, http)
    broken.result.rowsRejected shouldBe 2L
    broken.rejects.map(r => (r.file, r.raw, r.reason)) shouldBe Seq(
      (s"$Ciprofloxacin.json", "<html>Service unavailable</html>", "unparseable response"),
      (s"$NoClasses.json", "", "unparseable response")
    )
    broken.table.map(_.rxcui).distinct shouldBe Seq(Canagliflozin)
  }

  it should "reject a failed request and ask again on the next run" in {
    // one drug whose request fails, and one whose identifier cannot be used in a request at all
    val drugs =
      formulary :+ FormularyDrug("../escape", "not an identifier", "Hospital common", "Test row four")
    val failing =
      run(drugs, FakeHttp(fixtures.filterNot(_._1 == url(Ciprofloxacin)): _*), cadence = Cadence.Quarterly)
    failing.requests should have length 3
    failing.rejects.map(r => (r.file, r.reason)) shouldBe Seq(
      ("../escape.json", "request failed: '../escape' is not an rxcui"),
      (s"$Ciprofloxacin.json", s"request failed: ${url(Ciprofloxacin)}: HTTP 404"),
      (s"$NoClasses.json", "no class returned")
    )
    Files.exists(failing.dir.resolve(s"$Ciprofloxacin.json")) shouldBe false

    val repaired = run(formulary, FakeHttp(fixtures: _*), failing.dir, Cadence.Quarterly)
    repaired.requests shouldBe Vector(url(Ciprofloxacin))
    repaired.table shouldBe RxClassLoaderSpec.Expected
  }

  behavior of "RxClassClient"

  it should "wait between requests and try a failed request again" in {
    val waits = Vector.newBuilder[Long]
    val policy =
      HttpPolicy(attempts = 3, pauseMillis = 100L, gapMillis = 250L, sleep = millis => waits += millis)
    val http = FakeHttp()
    new RxClassClient(http, Base, "ATC", responsesDir(), policy).fetch(Canagliflozin) shouldBe
      Left(s"${url(Canagliflozin)}: HTTP 404")
    http.requests should have length 3
    waits.result() shouldBe Vector(250L, 100L, 200L)
  }

  it should "use only digits as an rxcui" in {
    RxClassClient.isIdentifier("1373458") shouldBe true
    Seq("", "../escape", "12a", "1 2", "1&relaSource=MEDRT").foreach { text =>
      RxClassClient.isIdentifier(text) shouldBe false
    }
  }

  behavior of "RxClassLoader.rejectReason"

  it should "tell an unparseable response from one without classes" in {
    RxClassLoader.rejectReason(RxClassFile("1", corrupt = true, entries = 0, classes = 0)) shouldBe
      Some("unparseable response")
    RxClassLoader.rejectReason(RxClassFile("1", corrupt = false, entries = 0, classes = 0)) shouldBe
      Some("no class returned")
    // every class in the response is the class of a combination
    RxClassLoader.rejectReason(RxClassFile("1", corrupt = false, entries = 2, classes = 0)) shouldBe
      Some("no class returned")
    RxClassLoader.rejectReason(RxClassFile("1", corrupt = false, entries = 3, classes = 2)) shouldBe None
  }
}

object RxClassLoaderSpec {

  /** The concept whose (hand-made) response holds no class. It is a dose form, not a drug. */
  val NoClasses: String = "317541"

  /** The rows from the saved responses for canagliflozin and ciprofloxacin, sorted by rxcui and class. */
  val Expected: Seq[RxClassMember] = Seq(
    RxClassMember("1373458", "A10BK", "Sodium-glucose co-transporter 2 (SGLT2) inhibitors"),
    RxClassMember("2551", "J01MA", "Fluoroquinolones"),
    RxClassMember("2551", "S01AE", "Fluoroquinolones"),
    RxClassMember("2551", "S02AA", "Antiinfectives"),
    RxClassMember("2551", "S03AA", "Antiinfectives")
  )
}
