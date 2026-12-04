package medsignal.raw.faers

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardCopyOption, StandardOpenOption}

import scala.jdk.CollectionConverters._
import scala.util.Using

import cats.data.NonEmptyList
import cats.data.Validated.Invalid
import io.delta.tables.DeltaTable
import medsignal.common.{
  Cadence,
  Delta,
  ManifestEntry,
  Reject,
  RunContext,
  RunMetric,
  SparkTestSession,
  StageResult,
  StageRunner,
  Tables
}
import org.apache.spark.sql.{Encoder, Encoders}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class FaersRawStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val tables =
    Seq("faers_demo", "faers_drug", "faers_reac", "faers_outc", "faers_indi", "faers_deleted")

  private val drugHeader =
    "primaryid$caseid$drug_seq$role_cod$drugname$prod_ai$val_vbm$route$dose_vbm$cum_dose_chr$cum_dose_unit$dechal$rechal$lot_num$exp_dt$nda_num$dose_amt$dose_unit$dose_form$dose_freq"

  /** Where the stage looks for quarters: `<dataDir>/raw/faers`. */
  private def faersDir: Path = dataDir.resolve("raw").resolve("faers")

  private def copyTree(from: Path, to: Path): Unit =
    Using.resource(Files.walk(from))(_.iterator().asScala.toList).foreach { source =>
      val target = to.resolve(from.relativize(source).toString)
      if (Files.isDirectory(source)) Files.createDirectories(target)
      else Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
    }

  private def writeFile(path: Path, lines: Seq[String]): Path = {
    Option(path.getParent).foreach(Files.createDirectories(_))
    Files.write(path, lines.mkString("", "\r\n", "\r\n").getBytes(StandardCharsets.UTF_8))
  }

  /** Rows per quarter of each table. */
  private def rowCounts: Map[String, Map[String, Long]] =
    tables.map { table =>
      table -> spark.read
        .format("delta")
        .load(Tables.raw(table))
        .groupBy($"quarter")
        .count()
        .as[(String, Long)]
        .collect()
        .toMap
    }.toMap

  private def rejectsOf(ctx: RunContext): Array[Reject] =
    Delta.readOrEmpty[Reject](Tables.ops("rejects")).filter(_.runId == ctx.runId).collect().sortBy(_.line)

  private def manifest: Seq[ManifestEntry] =
    Delta
      .readOrEmpty[ManifestEntry](Tables.ops("run_manifest"))
      .filter(_.source == "faers")
      .collect()
      .toSeq
      .sortBy(_.unit)

  private final case class FirstRun(
      ctx: RunContext,
      result: StageResult,
      manifest: Seq[ManifestEntry],
      rows: Map[String, Map[String, Long]]
  )

  /** The first run of the suite: both sample quarters, loaded under the quarterly cadence. */
  private lazy val first: FirstRun = {
    copyTree(Paths.get(resource("I2/raw")), dataDir.resolve("raw"))
    val ctx = testContext(Cadence.Quarterly)
    val result = new FaersRawStage().run(ctx)
    FirstRun(ctx, result, manifest, rowCounts)
  }

  private val sevenEach = Map("2014Q3" -> 7L, "2024Q3" -> 7L)

  behavior of "FaersRawStage"

  it should "load every quarter on disk and return the summed counts" in {
    // 2014Q3: 5 files of 7 lines. 2024Q3: the same, with one short DRUG line, and 5 deleted case ids
    first.result shouldBe StageResult(75L, 74L, 1L, Some("2024Q3"))
    first.rows shouldBe Map(
      "faers_demo" -> sevenEach,
      "faers_drug" -> Map("2014Q3" -> 7L, "2024Q3" -> 6L),
      "faers_reac" -> sevenEach,
      "faers_outc" -> sevenEach,
      "faers_indi" -> sevenEach,
      "faers_deleted" -> Map("2024Q3" -> 5L)
    )
  }

  it should "produce exactly one reject for the file with a known bad line" in {
    rejectsOf(first.ctx) shouldBe Array(
      Reject(
        "faers",
        "2024Q3/DRUG.txt",
        5L,
        "1002310548$10023105$2",
        "expected 20 fields, found 3",
        first.ctx.runId
      )
    )
  }

  it should "have lines in equal to rows plus rejects for every file" in {
    val counts = FaersAccounting.audit(first.ctx.runId)
    counts.map(c => (c.file, c.linesIn, c.rows, c.rejects)).toSet shouldBe Set(
      ("2014Q3/DEMO.txt", 7L, 7L, 0L),
      ("2014Q3/DRUG.txt", 7L, 7L, 0L),
      ("2014Q3/REAC.txt", 7L, 7L, 0L),
      ("2014Q3/OUTC.txt", 7L, 7L, 0L),
      ("2014Q3/INDI.txt", 7L, 7L, 0L),
      ("2024Q3/DEMO.txt", 7L, 7L, 0L),
      ("2024Q3/DRUG.txt", 7L, 6L, 1L),
      ("2024Q3/REAC.txt", 7L, 7L, 0L),
      ("2024Q3/OUTC.txt", 7L, 7L, 0L),
      ("2024Q3/INDI.txt", 7L, 7L, 0L),
      ("2024Q3/DELETED.txt", 5L, 5L, 0L)
    )
    counts.forall(_.balanced) shouldBe true
    counts.map(_.blankSkipped).sum shouldBe 1L
    FaersAccounting.totals(counts) shouldBe LineTotals(75L, 74L, 1L, 1L)
    FaersAccounting.reasons(first.ctx.runId) shouldBe
      Seq(ReasonCount("DRUG.txt", "expected 20 fields, found 3", 1L))
  }

  it should "partition every table by quarter and carry the quarter in the rows" in {
    first.result.rowsOut shouldBe 74L
    tables.foreach { table =>
      withClue(table) {
        val partitionColumns = DeltaTable
          .forPath(spark, Tables.raw(table))
          .detail()
          .select($"partitionColumns")
          .as[Seq[String]]
          .head()
        partitionColumns shouldBe Seq("quarter")
      }
    }
    Files.isDirectory(Paths.get(Tables.raw("faers_drug")).resolve("quarter=2024Q3")) shouldBe true
    Delta
      .read[FaersDrug](Tables.raw("faers_drug"))
      .filter(d => d.quarter == "2014Q3" && d.primaryid == 100035243L && d.drug_seq == 1)
      .collect() shouldBe Array(
      FaersDrug(100035243L, 10003524L, 1, "PS", "LETAIRIS", Some("AMBRISENTAN"), "2014Q3")
    )
    Delta.read[FaersDemo](Tables.raw("faers_demo")).map(_.quarter).distinct().collect().toSet shouldBe
      Set("2014Q3", "2024Q3")
  }

  it should "write tables whose schemas equal the case class schemas" in {
    first.result.rowsOut shouldBe 74L
    def same[T: Encoder](table: String): Unit = withClue(table) {
      val written = spark.read.format("delta").load(Tables.raw(table)).schema
      written.map(f => (f.name, f.dataType)) shouldBe implicitly[Encoder[T]].schema.map(f =>
        (f.name, f.dataType)
      )
    }
    same[FaersDemo]("faers_demo")(Encoders.product[FaersDemo])
    same[FaersDrug]("faers_drug")(Encoders.product[FaersDrug])
    same[FaersReac]("faers_reac")(Encoders.product[FaersReac])
    same[FaersOutc]("faers_outc")(Encoders.product[FaersOutc])
    same[FaersIndi]("faers_indi")(Encoders.product[FaersIndi])
    same[FaersDeleted]("faers_deleted")(Encoders.product[FaersDeleted])
  }

  it should "load the deleted list into faers_deleted" in {
    first.result.rowsOut shouldBe 74L
    Delta.read[FaersDeleted](Tables.raw("faers_deleted")).collect().toSet shouldBe
      Set(11368571L, 11864979L, 11981504L, 12499658L, 12592647L).map(FaersDeleted(_, "2024Q3"))
  }

  it should "record one manifest entry per quarter" in {
    first.manifest.map(e => (e.unit, e.checksum, e.watermark)) shouldBe Seq(
      ("2014Q3", "8b8b79a7381103f5f653ec5c011444e54401bdab1a92e78e6d2bbeca37ce40a2", Some("2014Q3")),
      ("2024Q3", "c13ce123e26e12d1533ebf494e482e7ae697d18b7169b9627f8b576a75111030", Some("2024Q3"))
    )
  }

  it should "load nothing the second time under Quarterly" in {
    first.result.rowsOut shouldBe 74L
    val ctx = testContext(Cadence.Quarterly)
    new FaersRawStage().run(ctx) shouldBe StageResult(0L, 0L, 0L)
    rowCounts shouldBe first.rows
    rejectsOf(ctx) shouldBe empty
    manifest should have length 2
  }

  it should "leave the same row counts when run twice under Full" in {
    first.result.rowsOut shouldBe 74L
    new FaersRawStage().run(testContext(Cadence.Full)) shouldBe first.result
    rowCounts shouldBe first.rows
    val ctx = testContext(Cadence.Full)
    new FaersRawStage().run(ctx) shouldBe first.result
    rowCounts shouldBe first.rows
    rejectsOf(ctx) should have length 1
  }

  it should "be registered as raw.faers, and StageRunner.run records one metrics row" in {
    first.result.rowsOut shouldBe 74L
    val stage = StageRunner.load("raw.faers")
    stage.map(_.name) shouldBe Right("raw.faers")
    stage.map(_.cadences) shouldBe Right(Set[Cadence](Cadence.Quarterly, Cadence.Full))
    val ctx = testContext(Cadence.Full)
    stage.map(StageRunner.run(_, ctx)) shouldBe Right(first.result)
    val metrics = Delta
      .read[RunMetric](Tables.ops("run_metrics"))
      .filter(m => m.runId == ctx.runId && m.stage == "raw.faers")
      .collect()
    metrics.map(m => (m.cadence, m.rowsIn, m.rowsOut, m.rowsRejected, m.newestSourceDate)) shouldBe
      Array(("full", 75L, 74L, 1L, Some("2024Q3")))
  }

  it should "load only a new quarter under Quarterly" in {
    first.result.rowsOut shouldBe 74L
    copyTree(faersDir.resolve("2014Q3"), faersDir.resolve("2015Q1"))
    Files.write(
      faersDir.resolve("manifest.tsv"),
      "2015Q1\thttps://example.org/faers_ascii_2015q1.zip\tfaers_ascii_2015q1.zip\t10\tabc123\t2026-12-03T00:00:00Z\tDEMO.txt\n"
        .getBytes(StandardCharsets.UTF_8),
      StandardOpenOption.APPEND
    )
    new FaersRawStage().run(testContext(Cadence.Quarterly)) shouldBe StageResult(35L, 35L, 0L, Some("2015Q1"))
    rowCounts("faers_demo") shouldBe sevenEach + ("2015Q1" -> 7L)
    rowCounts("faers_deleted") shouldBe Map("2024Q3" -> 5L)
    manifest.filter(_.unit == "2015Q1").map(e => (e.checksum, e.watermark)) shouldBe
      Seq(("abc123", Some("2015Q1")))
  }

  behavior of "FaersRawStage.plan"

  it should "report every problem of every quarter before anything is loaded" in {
    val root = Files.createTempDirectory("faers-plan")
    copyTree(Paths.get(resource("I2/raw/faers")), root)
    Files.delete(root.resolve("2014Q3").resolve("REAC.txt"))
    Files.delete(root.resolve("2014Q3").resolve("OUTC.txt"))
    copyTree(root.resolve("2024Q3"), root.resolve("2025Q2"))
    FaersRawStage.quartersOnDisk(root) shouldBe Seq("2014Q3", "2024Q3", "2025Q2")
    FaersRawStage.plan(root, Seq("2014Q3", "2024Q3", "2025Q2")) shouldBe Invalid(
      NonEmptyList.of(
        "2014Q3: missing REAC.txt",
        "2014Q3: missing OUTC.txt",
        "2025Q2: no row in manifest.tsv"
      )
    )
    val ready = FaersRawStage.plan(root, Seq("2024Q3")).toEither
    ready.map(_.map(p => (p.quarter, p.deletedFiles))) shouldBe Right(List(("2024Q3", Seq("DELETED.txt"))))
  }

  it should "list only folders named like a quarter, in order" in {
    val root = Files.createTempDirectory("faers-quarters")
    Seq("2020Q1", "2019Q4", "zips", "2020Q5", "2020q2").foreach(name =>
      Files.createDirectories(root.resolve(name))
    )
    Files.write(root.resolve("2021Q1"), Array.emptyByteArray)
    FaersRawStage.quartersOnDisk(root) shouldBe Seq("2019Q4", "2020Q1")
    FaersRawStage.quartersOnDisk(root.resolve("absent")) shouldBe Seq.empty
  }

  behavior of "FaersFileLoader"

  it should "fail a file whose header lacks a column it needs" in {
    val file = writeFile(
      Files.createTempDirectory("faers-header").resolve("DRUG.txt"),
      Seq("primaryid$caseid$drug_seq$role_cod$drugname", "7001$77$2$SS$ASPIRIN")
    )
    val failure = intercept[IllegalStateException](
      FaersFileLoader.load[FaersDrug](
        file.toString,
        "2024Q3/DRUG.txt",
        "2024Q3",
        "faers_drug",
        Layout.Table,
        FaersLineParsers.DrugColumns,
        testContext()
      )(FaersLineParsers.drug)
    )
    failure.getMessage shouldBe "raw.faers: 2024Q3/DRUG.txt: missing column prod_ai"
  }

  it should "fail an empty file" in {
    val file = Files.write(Files.createTempDirectory("faers-empty").resolve("REAC.txt"), Array.emptyByteArray)
    val failure = intercept[IllegalStateException](
      FaersFileLoader.load[FaersReac](
        file.toString,
        "2024Q3/REAC.txt",
        "2024Q3",
        "faers_reac",
        Layout.Table,
        FaersLineParsers.ReacColumns,
        testContext()
      )(FaersLineParsers.reac)
    )
    failure.getMessage shouldBe "raw.faers: 2024Q3/REAC.txt: the file is empty"
  }

  it should "give each reject its line number in the file when the file is read in many partitions" in {
    // 200 data lines; lines 41, 120 and 201 of the file are bad in three different ways
    val lines = (2 to 201).map {
      case 41  => "7041$77$1"
      case 120 => ""
      case 201 => "x$77$1$$ASPIRIN$" + "$" * 14
      case n   => s"70$n$$77$$1$$PS$$ASPIRIN$$ACETYLSALICYLIC ACID" + "$" * 14
    }
    val file = writeFile(Files.createTempDirectory("faers-lines").resolve("DRUG.txt"), drugHeader +: lines)
    val before = spark.conf.get("spark.sql.files.maxPartitionBytes")
    spark.conf.set("spark.sql.files.maxPartitionBytes", "512")
    val ctx = testContext()
    val loaded =
      try
        FaersFileLoader.load[FaersDrug](
          file.toString,
          "2024Q3/DRUG.txt",
          "2024Q3",
          "faers_drug",
          Layout.Table,
          FaersLineParsers.DrugColumns,
          ctx
        )(FaersLineParsers.drug)
      finally spark.conf.set("spark.sql.files.maxPartitionBytes", before)
    try {
      loaded.parsed.rdd.getNumPartitions should be > 4
      loaded.count shouldBe FileCount("2024Q3", "faers_drug", "2024Q3/DRUG.txt", 200L, 197L, 3L)
      FaersAccounting.check(loaded.count) shouldBe Right(loaded.count)
      loaded.rows.count() shouldBe 197L
      loaded.rejects.collect().sortBy(_.line).map(r => (r.line, r.raw, r.reason)) shouldBe Array(
        (41L, "7041$77$1", "expected 20 fields, found 3"),
        (120L, "", "blank line"),
        (201L, lines.last, "bad primaryid: x; missing role_cod")
      )
      loaded.rejects.map(_.runId).distinct().collect() shouldBe Array(ctx.runId)
      loaded.parsed.map(_.line).collect().sorted shouldBe (2L to 201L).toArray
      loaded.rows.filter(_.primaryid == 7077L).count() shouldBe 1L
    } finally loaded.release()
  }

  it should "skip blank lines and a header in a deleted list, and reject what is not a case id" in {
    def load(name: String, lines: Seq[String]): FaersFileLoader.Loaded[FaersDeleted] =
      FaersFileLoader.load[FaersDeleted](
        writeFile(Files.createTempDirectory("faers-deleted").resolve(name), lines).toString,
        s"2024Q3/$name",
        "2024Q3",
        "faers_deleted",
        Layout.IdList,
        FaersLineParsers.DeletedColumns,
        testContext()
      )(FaersLineParsers.deleted)

    val blankFirst = load("DELETED.txt", Seq(" ", "101", "102\t", "", "12ab", "104"))
    try {
      blankFirst.count shouldBe FileCount("2024Q3", "faers_deleted", "2024Q3/DELETED.txt", 4L, 3L, 1L, 2L)
      blankFirst.rows.collect().map(_.caseid).sorted shouldBe Array(101L, 102L, 104L)
      blankFirst.rejects.collect().map(r => (r.line, r.raw, r.reason)) shouldBe
        Array((5L, "12ab", "bad caseid: 12ab"))
    } finally blankFirst.release()

    val withHeader = load("DELETED_ALL.txt", Seq("CASEID", "201", "202"))
    try {
      withHeader.count shouldBe FileCount("2024Q3", "faers_deleted", "2024Q3/DELETED_ALL.txt", 2L, 2L, 0L, 0L)
      withHeader.rows.collect().map(_.caseid).sorted shouldBe Array(201L, 202L)
    } finally withHeader.release()
  }
}
