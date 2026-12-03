package medsignal.spike.tableparser

import scala.io.Source
import scala.util.{Failure, Success, Using}

import medsignal.common.SparkTestSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class TableParserDrugParserSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val header =
    "primaryid$caseid$drug_seq$role_cod$drugname$prod_ai$val_vbm$route$dose_vbm$cum_dose_chr$cum_dose_unit$dechal$rechal$lot_num$exp_dt$nda_num$dose_amt$dose_unit$dose_form$dose_freq"

  /** The lines of a fixture as they are in the file, including any carriage return. */
  private def fixture(name: String): List[String] =
    Using.resource(Source.fromFile(resource(s"F4/$name"), "UTF-8"))(_.mkString.split("\n").toList)

  behavior of "TableParserDrugParser"

  it should "parse a 2014Q3 line by header name" in {
    val lines = fixture("drug_2014q3_head.txt")
    val row = TableParserDrugParser.parser(lines.head)(lines(1))
    row shouldBe Success(DrugRow(100035243L, 10003524L, 1, "PS", "LETAIRIS", Some("AMBRISENTAN")))
  }

  it should "parse a latest-quarter line with the same code" in {
    val lines = fixture("drug_latest_head.txt")
    val row = TableParserDrugParser.parser(lines.head)(lines(1))
    row shouldBe Success(DrugRow(100168843L, 10016884L, 1, "PS", "CELLCEPT", Some("MYCOPHENOLATE MOFETIL")))
  }

  it should "parse all twenty lines of both samples" in {
    Seq("drug_2014q3_head.txt", "drug_latest_head.txt").foreach { name =>
      val lines = fixture(name)
      val parse = TableParserDrugParser.parser(lines.head)
      val results = lines.tail.map(parse)
      results should have length 20
      withClue(s"$name: ${results.collect { case Failure(e) => e.getMessage }}")(
        results.forall(_.isSuccess) shouldBe true
      )
    }
  }

  it should "find columns by name when the header order changes" in {
    val reordered = "drugname$prod_ai$role_cod$drug_seq$caseid$primaryid"
    TableParserDrugParser.parser(reordered)("ASPIRIN$$SS$2$77$7001") shouldBe
      Success(DrugRow(7001L, 77L, 2, "SS", "ASPIRIN", None))
  }

  it should "return Failure for a short line" in {
    val lines = fixture("drug_bad.txt")
    val result = TableParserDrugParser.parser(lines.head)(lines(3))
    result.isFailure shouldBe true
    result.failed.get.getMessage shouldBe "expected 20 fields, found 3"
  }

  it should "return Failure for a line whose number is not a number" in {
    val line = "abc$10016884$1$PS$CELLCEPT$MYCOPHENOLATE MOFETIL$1$$$$$U$U$$$$$$$"
    TableParserDrugParser.parser(header)(line).isFailure shouldBe true
  }

  it should "keep a double quote inside drugname" in {
    val line = "100168843$10016884$1$PS$\"ASPIRIN 81$ACETYLSALICYLIC ACID$1$$$$$U$U$$$$$$$"
    TableParserDrugParser.parser(header)(line).map(_.drugname) shouldBe Success("\"ASPIRIN 81")
  }

  it should "keep braces, bars and commas inside drugname" in {
    val line = "100168843$10016884$1$PS${VITAMIN A|D, E}$$1$$$$$U$U$$$$$$$"
    TableParserDrugParser.parser(header)(line).map(_.drugname) shouldBe Success("{VITAMIN A|D, E}")
  }

  it should "give None for an empty prod_ai" in {
    val line = "100168843$10016884$1$PS$CELLCEPT$$1$$$$$U$U$$$$$$$"
    TableParserDrugParser.parser(header)(line).map(_.prod_ai) shouldBe Success(None)
  }

  behavior of "TableParser inside Spark"

  it should "run inside a Dataset" in {
    val parsed = DrugParsing.withTableParser(spark, resource("F4/drug_bad.txt")).collect()
    parsed.count(_.row.isDefined) shouldBe 2
    parsed.flatMap(_.error) shouldBe Array("expected 20 fields, found 3")
    DrugParsing.counts(DrugParsing.withTableParser(spark, resource("F4/drug_bad.txt"))) shouldBe ((2L, 1L))
  }

  it should "not serialize a parser built on the driver" in {
    val lines = spark.read.textFile(resource("F4/drug_bad.txt"))
    val driverParser = TableParserDrugParser.parser(lines.first())
    val thrown = the[Exception] thrownBy lines.map(line => Parsed.from(driverParser(line))).count()
    Iterator
      .iterate[Throwable](thrown)(_.getCause)
      .takeWhile(_ != null)
      .map(_.getClass.getSimpleName)
      .toList should
      contain("NotSerializableException")
  }

  it should "number lines in file order across partitions" in {
    val path = resource("F4/drug_latest_head.txt")
    val expected = fixture("drug_latest_head.txt").map(_.stripSuffix("\r"))
    val before = spark.conf.get("spark.sql.files.maxPartitionBytes")
    spark.conf.set("spark.sql.files.maxPartitionBytes", "512")
    try {
      val numbered = DrugParsing.withLineNumbers(spark, path)
      numbered.rdd.getNumPartitions should be > 1
      val rows = numbered.collect().sortBy(_.line)
      rows.map(_.line).toList shouldBe (2L to 21L).toList
      rows.map(_.raw).toList shouldBe expected.tail
    } finally spark.conf.set("spark.sql.files.maxPartitionBytes", before)
  }

  it should "report the line number and text of a bad line" in {
    val bad =
      DrugParsing.withLineNumbers(spark, resource("F4/drug_bad.txt")).filter(_.error.isDefined).collect()
    bad.map(b => (b.line, b.error)) shouldBe Array((4L, Some("expected 20 fields, found 3")))
    bad.head.raw shouldBe "100168843$10016884$3"
  }

  behavior of "Spark's CSV reader"

  private def csvCounts(path: String, pruning: Boolean): (Long, Long) =
    DrugParsing.withColumnPruning(spark, enabled = pruning)(
      DrugParsing.csvCounts(DrugParsing.withSparkCsv(spark, path))
    )

  it should "give the same counts as TableParser on the bad sample when column pruning is off" in {
    csvCounts(resource("F4/drug_bad.txt"), pruning = false) shouldBe ((2L, 1L))
  }

  it should "miss the short line with its default settings" in {
    // Recorded as a finding: with column pruning on, a line with too few fields is counted as good.
    csvCounts(resource("F4/drug_bad.txt"), pruning = true) shouldBe ((3L, 0L))
  }

  it should "give the same counts as TableParser on both real samples" in {
    Seq("drug_2014q3_head.txt", "drug_latest_head.txt").foreach { name =>
      val path = resource(s"F4/$name")
      csvCounts(path, pruning = false) shouldBe DrugParsing.counts(DrugParsing.withTableParser(spark, path))
    }
  }
}
