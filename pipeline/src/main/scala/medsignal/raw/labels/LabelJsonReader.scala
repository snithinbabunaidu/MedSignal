package medsignal.raw.labels

import medsignal.common.{Reject, RunContext}
import org.apache.spark.sql.{DataFrame, Dataset, Encoders}
import org.apache.spark.sql.functions._
import org.apache.spark.sql.types.{StringType, StructField, StructType}

/** One file: its good rows, its rejects and the number of lines read. */
final case class Loaded(rows: Dataset[LabelSection], rejects: Dataset[Reject], linesIn: Long)

/** Files of the labels module to rows and rejects. */
object LabelJsonReader {

  val Source = "labels"

  private val maxRaw = 2000

  private val rejectSchema =
    StructType(Seq("file", "reason", "raw").map(StructField(_, StringType)))

  /** The schema in the DDL text, if its field names and types are those of `LabelSection`. */
  def schema(ddl: String): Either[String, StructType] = {
    def fields(s: StructType) = s.fields.toSeq.map(f => (f.name, f.dataType.simpleString))
    val found = StructType.fromDDL(ddl)
    val expected = Encoders.product[LabelSection].schema
    Either.cond(
      fields(found) == fields(expected),
      found,
      s"label_section.ddl does not match LabelSection: found ${found.simpleString}, expected ${expected.simpleString}"
    )
  }

  def read(path: String, fileName: String, schema: StructType, ctx: RunContext): Loaded = {
    val spark = ctx.spark
    import spark.implicits._

    val parsed = lines(path, ctx).withColumn("s", from_json($"raw", schema))
    val bad = LabelSection.required.map(f => col(s"s.$f").isNull).reduce(_ || _) || $"s".isNull

    val rows = parsed
      .filter(!bad)
      .select($"s.*")
      .withColumn("activeIngredients", coalesce($"activeIngredients", array().cast("array<string>")))
      .as[LabelSection]
    val rejects = parsed
      .filter(bad)
      .select(
        lit(Source).as("source"),
        lit(fileName).as("file"),
        $"line",
        substring($"raw", 1, maxRaw).as("raw"),
        lit("bad json line").as("reason"),
        lit(ctx.runId).as("runId")
      )
      .as[Reject]
    Loaded(rows, rejects, parsed.count())
  }

  /** The label rejects of the labels module after the first `skip` lines. */
  def readRejects(path: String, skip: Long, ctx: RunContext): Dataset[Reject] = {
    val spark = ctx.spark
    import spark.implicits._
    lines(path, ctx)
      .filter($"line" > skip)
      .withColumn("r", from_json($"raw", rejectSchema))
      .withColumn("good", $"r.file".isNotNull && $"r.reason".isNotNull)
      .select(
        lit(Source).as("source"),
        when($"good", $"r.file").otherwise(lit("rejects.jsonl")).as("file"),
        when($"good", lit(0L)).otherwise($"line").as("line"),
        when($"good", coalesce($"r.raw", lit(""))).otherwise(substring($"raw", 1, maxRaw)).as("raw"),
        when($"good", $"r.reason").otherwise(lit("bad json line")).as("reason"),
        lit(ctx.runId).as("runId")
      )
      .as[Reject]
  }

  /** Columns `raw` and `line`, counted from 1. */
  private def lines(path: String, ctx: RunContext): DataFrame = {
    val spark = ctx.spark
    import spark.implicits._
    spark.read
      .textFile(path)
      .rdd
      .zipWithIndex()
      .map { case (raw, index) => (raw, index + 1) }
      .toDF("raw", "line")
  }
}
