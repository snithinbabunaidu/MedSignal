package medsignal.raw.rxnorm

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters._
import scala.util.Using

import io.delta.tables.DeltaTable
import medsignal.common.{
  Cadence,
  Checksum,
  Delta,
  ManifestEntry,
  Reject,
  RunContext,
  RunManifest,
  RunMetric,
  Settings,
  SparkTestSession,
  StageResult,
  StageRunner,
  Tables
}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** The tests share one data folder and run in order: the first loads the fixture release, and the tests about
  * a second run and a new release build on it.
  */
class RxNormRawStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val Today = "20261203"

  private def zipUrl: String = Settings.config.getString("medsignal.rxnorm.prescribeUrl")

  private def classUrl(rxcui: String): String =
    s"${Settings.config.getString("medsignal.rxnorm.rxclassBaseUrl")}/class/byRxcui.json?rxcui=$rxcui&relaSource=ATC"

  /** Built once: the release is identified by the checksum of these bytes. */
  private lazy val fixtureZip: Array[Byte] =
    FakeHttp.release(FakeHttp.fixture("RXNCONSO.RRF"), FakeHttp.fixture("RXNREL.RRF"))

  // a later release with two names and one relationship (real lines)
  private val laterNames = Seq(
    "1373458|ENG||||||5082785|5082785|1373458||RXNORM|IN|1373458|canagliflozin||N|4096|",
    "1373464|ENG||||||5082791|5082791|1373464||RXNORM|BN|1373464|Invokana||N|4096|"
  )
  private val laterRelationships = Seq("1373458||CUI|RN|1373464||CUI|tradename_of|37252073||RXNORM|||||4096|")
  private lazy val laterZip: Array[Byte] = FakeHttp.release(
    laterNames.mkString("", "\n", "\n").getBytes("UTF-8"),
    laterRelationships.mkString("", "\n", "\n").getBytes("UTF-8")
  )

  private val formulary = Seq(
    FormularyDrug("1373458", "canagliflozin", "SGLT2 inhibitor", "Test row one"),
    FormularyDrug("2551", "ciprofloxacin", "Fluoroquinolone", "Test row two"),
    FormularyDrug("317541", "no classes", "Hospital common", "Test row three")
  )

  private def http(zip: Array[Byte]): FakeHttp =
    FakeHttp(
      (zipUrl -> zip) +: formulary.map(d =>
        classUrl(d.rxcui) -> FakeHttp.fixture(s"rxclass/${d.rxcui}.json")
      ): _*
    )

  private def stage(source: HttpSource): RxNormRawStage = new RxNormRawStage(source, _ => (), () => Today)

  private def names: Seq[RxNormName] = Delta.read[RxNormName](Tables.raw("rxnorm_names")).collect().toSeq

  private def rejectsOf(ctx: RunContext): Seq[Reject] =
    Delta
      .readOrEmpty[Reject](Tables.ops("rejects"))
      .filter(_.runId == ctx.runId)
      .collect()
      .toSeq
      .sortBy(_.file)

  private def versions(table: String): Long = DeltaTable.forPath(spark, table).history().count()

  private def metricsOf(ctx: RunContext): Seq[RunMetric] =
    Delta.readOrEmpty[RunMetric](Tables.ops("run_metrics")).filter(_.runId == ctx.runId).collect().toSeq

  /** With the three formulary drugs: names 21, 20, 1; ingredient map 21, 15, 1; classes 6, 5, 1. */
  private val summed = StageResult(rowsIn = 48L, rowsOut = 40L, rowsRejected = 3L)

  private def rxnormDir: Path = dataDir.resolve("raw").resolve("rxnorm")

  private def filesUnder(dir: Path): Seq[String] =
    Using.resource(Files.walk(dir))(
      _.iterator().asScala.filter(Files.isRegularFile(_)).map(dir.relativize(_).toString).toList.sorted
    )

  behavior of "RxNormRawStage"

  it should "load 20 rows and 1 reject from the fixture" in {
    val ctx = testContext(Cadence.Full)
    // names 21 lines, relationships 21 lines; raw.formulary does not exist yet, so no classes
    stage(http(fixtureZip)).run(ctx) shouldBe StageResult(rowsIn = 42L, rowsOut = 35L, rowsRejected = 2L)

    names should have length 20
    names should contain(RxNormName("1373458", "IN", "canagliflozin", "RXNORM"))
    names should contain(RxNormName("1373458", "SU", "CANAGLIFLOZIN", "MTHSPL"))
    names.filter(_.rxcui == "1373463").map(_.tty).sorted shouldBe Seq("PSN", "SCD", "SY")

    rejectsOf(ctx)
      .filter(_.file == "RXNCONSO.RRF")
      .map(r => (r.source, r.line, r.raw, r.reason)) shouldBe Seq(
      (
        "rxnorm",
        9L,
        "1373463|ENG|RXNORM|SCD|canagliflozin 100 MG Oral Tablet|",
        "expected 18 fields, found 5"
      )
    )
  }

  it should "account for every line: lines equal rows plus rejects" in {
    val fixtureDir = Paths.get(resource("I3/RXNCONSO.RRF")).getParent.toString
    val result = RxNormNamesLoader.load(fixtureDir, testContext())
    result shouldBe StageResult(rowsIn = 21L, rowsOut = 20L, rowsRejected = 1L)
    result.rowsIn shouldBe result.rowsOut + result.rowsRejected
  }

  it should "keep the zip and unpack only the two files it reads" in {
    val zip = Files.createTempFile(dataDir, "fixture", ".zip")
    Files.write(zip, fixtureZip)
    val id = Checksum.sha256(zip.toString).take(16)
    Files.delete(zip)

    RunManifest.loaded("rxnorm") shouldBe Set(id)
    filesUnder(rxnormDir) shouldBe Seq(
      s"$id/RxNorm_full_prescribe_current.zip",
      s"$id/rrf/RXNCONSO.RRF",
      s"$id/rrf/RXNREL.RRF"
    )
    Files.readAllBytes(rxnormDir.resolve(id).resolve("rrf").resolve("RXNCONSO.RRF")) shouldBe
      FakeHttp.fixture("RXNCONSO.RRF")
  }

  it should "do nothing on a second run with the same release" in {
    val before = (versions(Tables.raw("rxnorm_names")), versions(Tables.raw("rxnorm_ingredient_map")))
    val ctx = testContext(Cadence.Quarterly)
    stage(http(fixtureZip)).run(ctx) shouldBe StageResult(0L, 0L, 0L)

    (versions(Tables.raw("rxnorm_names")), versions(Tables.raw("rxnorm_ingredient_map"))) shouldBe before
    names should have length 20
    rejectsOf(ctx) shouldBe empty
    RunManifest.loaded("rxnorm") should have size 1
  }

  it should "replace the tables when a new release arrives" in {
    stage(http(laterZip)).run(testContext(Cadence.Quarterly)) shouldBe
      StageResult(rowsIn = 3L, rowsOut = 2L + 2L, rowsRejected = 0L)

    names.toSet shouldBe Set(
      RxNormName("1373458", "IN", "canagliflozin", "RXNORM"),
      RxNormName("1373464", "BN", "Invokana", "RXNORM")
    )
    Delta.read[RxNormIngredientMap](Tables.raw("rxnorm_ingredient_map")).collect().toSet shouldBe Set(
      RxNormIngredientMap("1373458", "1373458", "IN"),
      RxNormIngredientMap("1373464", "1373458", "BN")
    )
    RunManifest.loaded("rxnorm") should have size 2
    RunManifest.watermark("rxnorm") shouldBe Some(Today)
    val entries = Delta.read[ManifestEntry](Tables.ops("run_manifest")).filter(_.source == "rxnorm").collect()
    all(entries.map(e => e.checksum.take(16))) should fullyMatch regex "[0-9a-f]{16}"
    entries.map(e => e.unit).toSet shouldBe entries.map(_.checksum.take(16)).toSet
  }

  it should "write raw.rxnorm_names with the schema of RxNormName" in {
    val written = spark.read.format("delta").load(Tables.raw("rxnorm_names")).schema
    written.map(f => f.name -> f.dataType) shouldBe
      Encoders.product[RxNormName].schema.map(f => f.name -> f.dataType)
  }

  it should "be registered under the name raw.rxnorm and write all three tables" in {
    val registered = StageRunner.load("raw.rxnorm")
    registered.map(_.getClass.getSimpleName) shouldBe Right("RxNormRawStage")
    registered.map(_.name) shouldBe Right("raw.rxnorm")
    registered.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Quarterly, Cadence.Full))

    // the fixture release is already in the manifest and the tables hold the later one:
    // the full cadence loads it again
    Delta.overwrite(formulary.toDS(), Tables.raw("formulary"))
    val ctx = testContext(Cadence.Full)
    StageRunner.run(stage(http(fixtureZip)), ctx) shouldBe summed

    // the runner is what records the one metrics row of the stage
    metricsOf(ctx).map(m => (m.stage, m.rowsIn, m.rowsOut, m.rowsRejected)) shouldBe Seq(
      ("raw.rxnorm", 48L, 40L, 3L)
    )
    Delta.read[RxNormName](Tables.raw("rxnorm_names")).count() shouldBe 20L
    Delta.read[RxNormIngredientMap](Tables.raw("rxnorm_ingredient_map")).count() shouldBe 15L
    Delta
      .read[RxClassMember](Tables.raw("rxclass"))
      .collect()
      .toSeq
      .sortBy(m => (m.rxcui, m.classId)) shouldBe
      RxClassLoaderSpec.Expected
  }

  it should "return the summed StageResult and not write run_metrics itself" in {
    val direct = testContext(Cadence.Full)
    stage(http(fixtureZip)).run(direct) shouldBe summed
    metricsOf(direct) shouldBe empty
    rejectsOf(direct).map(r => (r.source, r.file)) shouldBe Seq(
      ("rxclass", "317541.json"),
      ("rxnorm", "RXNCONSO.RRF"),
      ("rxnorm", "RXNREL.RRF")
    )
  }

  it should "ask for the classes only once while the responses are on disk" in {
    val source = http(fixtureZip)
    stage(source).run(testContext(Cadence.Quarterly))
    source.requests shouldBe Vector(zipUrl)
  }

  it should "fail, and change nothing, when the zip cannot be downloaded" in {
    val before = versions(Tables.raw("rxnorm_names"))
    val failure = intercept[IllegalStateException](stage(FakeHttp()).run(testContext(Cadence.Full)))
    failure.getMessage should include("HTTP 404")
    versions(Tables.raw("rxnorm_names")) shouldBe before
    filesUnder(rxnormDir).filter(_.endsWith(".part")) shouldBe empty
  }

  it should "fail when the zip does not hold both files" in {
    val incomplete = FakeHttp.zipOf("rrf/RXNCONSO.RRF" -> FakeHttp.fixture("RXNCONSO.RRF"))
    val failure = intercept[IllegalStateException](stage(http(incomplete)).run(testContext(Cadence.Full)))
    failure.getMessage should include("missing rrf/RXNREL.RRF")
  }

  behavior of "RxNormDownload"

  it should "unpack only rrf/RXNCONSO.RRF and rrf/RXNREL.RRF, in any letter case" in {
    RxNormDownload.classify("rrf/RXNCONSO.RRF") shouldBe Some("RXNCONSO.RRF")
    RxNormDownload.classify("RRF/rxnrel.rrf") shouldBe Some("RXNREL.RRF")
    RxNormDownload.classify("rrf/RXNSAT.RRF") shouldBe None
    RxNormDownload.classify("prescribe/rrf/RXNCONSO.RRF") shouldBe None
    RxNormDownload.classify("scripts/oracle/RXNCONSO.ctl") shouldBe None
    RxNormDownload.classify("RXNCONSO.RRF") shouldBe None
  }

  it should "try a failed download again" in {
    val waits = Vector.newBuilder[Long]
    val policy = HttpPolicy(attempts = 2, pauseMillis = 2000L, sleep = millis => waits += millis)
    val source = FakeHttp()
    val target = Files.createTempDirectory(dataDir, "download")
    new RxNormDownload(source, "https://example.test/release.zip", target, policy).fetch() shouldBe
      Left("https://example.test/release.zip: HTTP 404")
    source.requests should have length 2
    waits.result() shouldBe Vector(2000L)
  }
}
