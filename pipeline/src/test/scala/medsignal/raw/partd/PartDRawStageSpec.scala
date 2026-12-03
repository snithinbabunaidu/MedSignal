package medsignal.raw.partd

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardCopyOption}

import scala.jdk.CollectionConverters._
import scala.util.Using

import medsignal.common.{
  Cadence,
  Checksum,
  Delta,
  ManifestEntry,
  Reject,
  RunContext,
  RunManifest,
  SparkTestSession,
  StageResult,
  StageRunner,
  Tables
}
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PartDRawStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  /** Where the stage looks for files: `<dataDir>/raw/partd`. */
  private def folder: Path = dataDir.resolve("raw").resolve("partd")

  private def clear(): Unit =
    if (Files.isDirectory(folder))
      Using.resource(Files.list(folder))(_.iterator().asScala.toList).foreach(Files.delete)

  /** Leaves the sample as the only file in the folder. */
  private def installSample(): Path = {
    clear()
    Files.createDirectories(folder)
    Files.copy(
      Paths.get(resource(PartDSample.Resource)),
      folder.resolve(PartDSample.FileName),
      StandardCopyOption.REPLACE_EXISTING
    )
  }

  private def write(name: String, lines: String*): Path = {
    Files.createDirectories(folder)
    Files.write(folder.resolve(name), lines.mkString("", "\n", "\n").getBytes(StandardCharsets.UTF_8))
  }

  private def table: Array[PartDDrug] = Delta.read[PartDDrug](Tables.raw("partd_drug")).collect()

  private def rejectsOf(ctx: RunContext): Array[Reject] =
    Delta.readOrEmpty[Reject](Tables.ops("rejects")).filter(_.runId == ctx.runId).collect().sortBy(_.line)

  private def manifest: Array[ManifestEntry] =
    Delta.readOrEmpty[ManifestEntry](Tables.ops("run_manifest")).filter(_.source == "partd").collect()

  behavior of "PartDRawStage"

  it should "load the sample to the expected row count" in {
    installSample()
    // 7 data lines: 3 Overall lines give 5 + 5 + 4 rows, 2 manufacturer lines are skipped, 2 are rejected
    new PartDRawStage().run(testContext()) shouldBe StageResult(7L, 14L, 2L)
    val rows = table
    rows should have length 14
    rows.filter(_.brandName == "Alphadrug").sortBy(_.year).head shouldBe
      PartDDrug(2020, "Alphadrug Sodium", "Alphadrug", 25L, None)
    rows.filter(_.genericName == "Pen Needle, Diabetic").map(_.totalClaims).sum shouldBe 12657L
    // the manufacturer lines repeat claims that the Overall lines already hold
    rows.map(_.brandName).toSet shouldBe Set("1st Tier Unifine Pentips", "Alphadrug", "Betadrug XR")
  }

  it should "record the years present" in {
    val file = installSample()
    new PartDRawStage().run(testContext())
    table.groupBy(_.year).map { case (year, rows) => year -> rows.length } shouldBe
      Map(2020 -> 2, 2021 -> 3, 2022 -> 3, 2023 -> 3, 2024 -> 3)
    val entries = manifest
    entries.map(_.unit).toSet shouldBe Set(PartDSample.FileName)
    entries.map(_.watermark).toSet shouldBe Set(Some("2024"))
    entries.map(_.checksum).toSet shouldBe Set(Checksum.sha256(file.toString))
    RunManifest.watermark("partd") shouldBe Some("2024")
  }

  it should "write exactly two rejects with line numbers" in {
    installSample()
    val ctx = testContext()
    new PartDRawStage().run(ctx)
    val rejects = rejectsOf(ctx)
    rejects.map(r => (r.source, r.file, r.line, r.reason)) shouldBe Array(
      ("partd", PartDSample.FileName, 7L, "bad Tot_Clms_2020: n/a"),
      ("partd", PartDSample.FileName, 8L, "expected 46 fields, found 6")
    )
    rejects.map(_.raw) shouldBe Array(PartDSample.line(7), PartDSample.line(8))
  }

  it should "account for every data line as parsed, skipped or rejected" in {
    val file = installSample()
    val loaded = PartDRawStage.readFile(spark, file)
    try {
      loaded.tally shouldBe LineTally(overall = 3L, manufacturer = 2L, rejected = 2L)
      loaded.parsed.count() shouldBe loaded.tally.total
      loaded.parsed.map(_.line).collect().sorted shouldBe (2L to 8L).toArray
    } finally loaded.parsed.unpersist()
    val result = new PartDRawStage().run(testContext())
    result.rowsIn shouldBe loaded.tally.total
    result.rowsRejected shouldBe loaded.tally.rejected
  }

  it should "write a table whose schema equals PartDDrug" in {
    installSample()
    new PartDRawStage().run(testContext())
    val written = spark.read.format("delta").load(Tables.raw("partd_drug")).schema
    written.map(f => (f.name, f.dataType)) shouldBe
      Encoders.product[PartDDrug].schema.map(f => (f.name, f.dataType))
    written.map(_.name) shouldBe Seq("year", "genericName", "brandName", "totalClaims", "totalBeneficiaries")
  }

  it should "give the same rows when run again" in {
    installSample()
    new PartDRawStage().run(testContext())
    val first = table.toSet
    new PartDRawStage().run(testContext()) shouldBe StageResult(7L, 14L, 2L)
    table should have length 14
    table.toSet shouldBe first
  }

  it should "do nothing when there is no file" in {
    installSample()
    new PartDRawStage().run(testContext())
    val entries = manifest.length
    clear()
    val ctx = testContext()
    new PartDRawStage().run(ctx) shouldBe StageResult(0L, 0L, 0L)
    table should have length 14
    manifest should have length entries.toLong
    rejectsOf(ctx) shouldBe empty
  }

  it should "take each year from the newest release only" in {
    installSample()
    write(
      "partd_next.csv",
      "Brnd_Name,Gnrc_Name,Tot_Mftr,Mftr_Name,Tot_Clms_2024,Tot_Benes_2024,Tot_Clms_2025,Tot_Benes_2025",
      "Alphadrug,Alphadrug Sodium,2,Overall,51,17,60,18",
      "Alphadrug,Alphadrug Sodium,2,Acme Pharma,31,12,40,13"
    )
    new PartDRawStage().run(testContext()) shouldBe StageResult(9L, 13L, 2L)
    val rows = table
    // 2024 comes from the newer file alone; the sample's three 2024 rows are left out
    rows.filter(_.year == 2024) shouldBe Array(
      PartDDrug(2024, "Alphadrug Sodium", "Alphadrug", 51L, Some(17L))
    )
    rows.filter(_.year == 2025) shouldBe Array(
      PartDDrug(2025, "Alphadrug Sodium", "Alphadrug", 60L, Some(18L))
    )
    rows.count(_.year < 2024) shouldBe 11
    manifest.filter(_.unit == "partd_next.csv").map(_.watermark).toSet shouldBe Set(Some("2025"))
  }

  it should "fail for a file whose header lacks a column it needs" in {
    clear()
    write(
      "partd_broken.csv",
      "Brnd_Name,Tot_Mftr,Mftr_Name,Tot_Clms_2024,Tot_Benes_2024",
      "Alphadrug,2,Overall,51,17"
    )
    val failure = intercept[IllegalStateException](new PartDRawStage().run(testContext()))
    failure.getMessage shouldBe "raw.partd: partd_broken.csv: missing column Gnrc_Name"
  }

  it should "be registered as raw.partd for the full cadence" in {
    installSample()
    val stage = StageRunner.load("raw.partd")
    stage.map(_.getClass.getSimpleName) shouldBe Right("PartDRawStage")
    stage.map(_.name) shouldBe Right("raw.partd")
    stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Full))
    stage.map(StageRunner.run(_, testContext())) shouldBe Right(StageResult(7L, 14L, 2L))
  }

  behavior of "PartDRawStage.yearsToKeep"

  it should "give an overlapping year to the file with the greatest latest year" in {
    PartDRawStage.yearsToKeep(
      Seq("old.csv" -> Seq(2019, 2020, 2021, 2022, 2023), "new.csv" -> Seq(2020, 2021, 2022, 2023, 2024))
    ) shouldBe Map("old.csv" -> Set(2019), "new.csv" -> Set(2020, 2021, 2022, 2023, 2024))
  }

  it should "keep every year of a single file" in {
    PartDRawStage.yearsToKeep(Seq("only.csv" -> Seq(2022, 2023))) shouldBe Map("only.csv" -> Set(2022, 2023))
  }

  it should "choose one of two files of the same release by name" in {
    PartDRawStage.yearsToKeep(Seq("a.csv" -> Seq(2023, 2024), "b.csv" -> Seq(2023, 2024))) shouldBe
      Map("a.csv" -> Set.empty[Int], "b.csv" -> Set(2023, 2024))
  }
}
