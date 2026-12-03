package medsignal.spike.tableparser

import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, count, lit, sum, when}
import org.apache.spark.sql.types.{StringType, StructField, StructType}

/** The ways of reading a FAERS DRUG file that the spike compares. */
object DrugParsing {

  /** TableParser inside the executors: the parser is built once per partition. */
  def withTableParser(spark: SparkSession, path: String): Dataset[Parsed] = {
    import spark.implicits._
    val lines = spark.read.textFile(path)
    val header = lines.first()
    lines.filter(_ != header).mapPartitions { it =>
      val parse = TableParserDrugParser.parser(header)
      it.map(line => Parsed.from(parse(line)))
    }
  }

  /** The same, keeping each line's number and text, which a reject needs. */
  def withLineNumbers(spark: SparkSession, path: String): Dataset[NumberedParsed] = {
    import spark.implicits._
    val indexed = spark.read.textFile(path).rdd.zipWithIndex()
    val header = indexed.first()._1
    indexed
      .filter { case (_, index) => index > 0 }
      .mapPartitions { it =>
        val parse = TableParserDrugParser.parser(header)
        it.map { case (line, index) =>
          val parsed = Parsed.from(parse(line))
          NumberedParsed(index + 1, line, parsed.row, parsed.error)
        }
      }
      .toDS()
  }

  private val corrupt = "_corrupt_record"

  /** Spark's CSV reader, every column as text, with quoting off and a corrupt-record column. */
  def withSparkCsv(spark: SparkSession, path: String): DataFrame = {
    val header = spark.read.textFile(path).first()
    val schema = StructType(
      header.split('$').toSeq.map(StructField(_, StringType)) :+ StructField(corrupt, StringType)
    )
    spark.read
      .option("sep", "$")
      .option("header", value = true)
      .option("quote", "")
      .option("mode", "PERMISSIVE")
      .option("columnNameOfCorruptRecord", corrupt)
      .schema(schema)
      .csv(path)
  }

  private val pruningKey = "spark.sql.csv.parser.columnPruning.enabled"

  /** Runs `body` with CSV column pruning switched on or off, then restores the setting.
    *
    * With pruning on (Spark's default) the CSV reader only looks at the columns a query uses, so a line with
    * too few fields is not reported as corrupt when the columns used happen to be present. Counting bad lines
    * correctly needs pruning off.
    */
  def withColumnPruning[A](spark: SparkSession, enabled: Boolean)(body: => A): A = {
    val before = spark.conf.get(pruningKey)
    spark.conf.set(pruningKey, enabled.toString)
    try body
    finally spark.conf.set(pruningKey, before)
  }

  /** (good rows, bad rows) for the TableParser path, in one pass. */
  def counts(parsed: Dataset[Parsed]): (Long, Long) = okAndBad(parsed.toDF(), col("row").isNotNull)

  /** (good rows, bad rows) for the CSV path, with the same rules: field count, then the three numbers. */
  def csvCounts(csv: DataFrame): (Long, Long) =
    okAndBad(
      csv,
      col(corrupt).isNull && col("primaryid").cast("long").isNotNull && col("caseid")
        .cast("long")
        .isNotNull &&
        col("drug_seq").cast("int").isNotNull
    )

  private def okAndBad(df: DataFrame, ok: org.apache.spark.sql.Column): (Long, Long) = {
    val row = df.agg(count(lit(1)), sum(when(ok, 1L).otherwise(0L))).head()
    val total = row.getLong(0)
    val good = if (row.isNullAt(1)) 0L else row.getLong(1)
    (good, total - good)
  }
}

/** Runs each way of reading one DRUG file and prints counts and timings.
  *
  * `sbt "pipeline/runMain medsignal.spike.tableparser.SpikeMain <path to DRUG file> [master] [runs]"`
  */
object SpikeMain {

  def main(args: Array[String]): Unit = args.toSeq match {
    case Seq(path, rest @ _*) =>
      val master = rest.headOption.getOrElse("local[8]")
      val runs = rest.drop(1).headOption.map(_.toInt).getOrElse(3)
      val spark = SparkSession
        .builder()
        .master(master)
        .appName("F4 spike")
        .config("spark.ui.enabled", "false")
        .getOrCreate()
      spark.sparkContext.setLogLevel("WARN")
      try report(spark, path, master, runs)
      finally spark.stop()
    case _ =>
      System.err.println("usage: SpikeMain <path to DRUG file> [master, default local[8]] [runs, default 3]")
      sys.exit(1)
  }

  private def report(spark: SparkSession, path: String, master: String, runs: Int): Unit = {
    import spark.implicits._

    println(s"file: $path")
    println(s"master: $master, cores seen by the JVM: ${Runtime.getRuntime.availableProcessors()}")
    println(s"header: ${spark.read.textFile(path).first()}")

    val readers: Seq[(String, () => (Long, Long))] = Seq(
      "(a) TableParser in mapPartitions" -> (() =>
        DrugParsing.counts(DrugParsing.withTableParser(spark, path))
      ),
      "(b) Spark CSV reader, column pruning off" -> (() =>
        DrugParsing.withColumnPruning(spark, enabled = false)(
          DrugParsing.csvCounts(DrugParsing.withSparkCsv(spark, path))
        )
      ),
      "(b2) Spark CSV reader, default settings (misses short lines)" -> (() =>
        DrugParsing.withColumnPruning(spark, enabled = true)(
          DrugParsing.csvCounts(DrugParsing.withSparkCsv(spark, path))
        )
      ),
      "(c) textFile.count (floor)" -> (() => (spark.read.textFile(path).count() - 1, 0L)),
      "(d) textFile.rdd.zipWithIndex.count" -> (() =>
        (spark.read.textFile(path).rdd.zipWithIndex().count() - 1, 0L)
      ),
      "(e) TableParser with line numbers" -> (() => {
        val numbered = DrugParsing.withLineNumbers(spark, path)
        DrugParsing.counts(numbered.select($"row", $"error").as[Parsed])
      })
    )

    println("reader | good rows | bad rows | seconds per run | best rows per second")
    readers.foreach { case (name, run) =>
      run() // warm-up
      val timed = (1 to runs).map(_ => time(run()))
      val (good, bad) = timed.head._1
      val seconds = timed.map(_._2)
      val best = (good + bad) / seconds.min
      println(f"$name | $good | $bad | ${seconds.map(s => f"$s%.2f").mkString(", ")} | $best%.0f")
    }

    println("most common failures (digits replaced by N):")
    DrugParsing
      .withTableParser(spark, path)
      .flatMap(_.error)
      .map(message => message.replaceAll("'.*'", "'...'").replaceAll("\\d+", "N").take(100))
      .groupBy($"value")
      .count()
      .orderBy($"count".desc)
      .limit(3)
      .collect()
      .foreach(row => println(s"  ${row.getLong(1)} x ${row.getString(0)}"))

    println("first three bad lines with their line numbers:")
    DrugParsing
      .withLineNumbers(spark, path)
      .filter(_.error.isDefined)
      .orderBy($"line")
      .limit(3)
      .collect()
      .foreach(bad => println(s"  line ${bad.line}: ${bad.error.getOrElse("")} | ${bad.raw.take(120)}"))
  }

  private def time[A](body: => A): (A, Double) = {
    val started = System.nanoTime()
    val result = body
    (result, (System.nanoTime() - started) / 1e9)
  }
}
