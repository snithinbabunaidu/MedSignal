package medsignal.raw.recalls

import medsignal.common.{Reject, RunContext}
import org.apache.spark.sql.{Column, DataFrame, Dataset}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions._

/** What one pull holds. `read` counts records, including repeated copies. */
final case class RecallPull(read: Long, rows: Dataset[RecallRaw], rejects: Dataset[Reject])

/** Saved openFDA files to rows and rejects. */
object RecallJsonReader {

  val Source = "recalls"

  def read(paths: Seq[String], ctx: RunContext): RecallPull = {
    val spark = ctx.spark
    import spark.implicits._

    val files = spark.read
      .schema(RecallRaw.fileSchema)
      .option("multiLine", "true")
      .json(paths: _*)
      .withColumn("file", input_file_name())

    val records = files.select($"file", explode($"results").as("r"))
    val missing = array_compact(
      array(RecallRaw.required.map(f => when(isMissing(f), lit(s"missing $f"))): _*)
    )
    val checked = records.withColumn("reason", array_join(missing, "; "))

    val badFiles = files
      .filter($"results".isNull)
      .select(reject(lit(""), lit("unparseable file"), ctx): _*)
    // a bad record is in the bulk file and in API pages, so it is rejected once per pull
    val badRecords = checked
      .filter($"reason" =!= "")
      .withColumn("raw", to_json($"r"))
      .groupBy($"raw", $"reason")
      .agg(min($"file").as("file"))
      .select(reject($"raw", $"reason", ctx): _*)

    RecallPull(
      records.count(),
      onePerRecall(checked.filter($"reason" === "")).as[RecallRaw],
      badFiles.unionByName(badRecords).as[Reject]
    )
  }

  /** The key must not be empty either. */
  private def isMissing(field: String): Column = {
    val value = col(s"r.$field")
    if (field == "recall_number") value.isNull || trim(value) === "" else value.isNull
  }

  private def reject(raw: Column, reason: Column, ctx: RunContext): Seq[Column] = Seq(
    lit(Source).as("source"),
    col("file"),
    lit(0L).as("line"),
    raw.as("raw"),
    reason.as("reason"),
    lit(ctx.runId).as("runId")
  )

  /** The API copy rather than the bulk copy, then the latest reported. */
  private def onePerRecall(good: DataFrame): DataFrame = {
    val best = Window
      .partitionBy(col("r.recall_number"))
      .orderBy(
        col("file").contains("/bulk/").asc,
        col("r.report_date").desc,
        col("file"),
        to_json(col("r"))
      )
    good
      .withColumn("rank", row_number().over(best))
      .filter(col("rank") === 1)
      .select(
        ((RecallRaw.required :+ "termination_date").map(f => col(s"r.$f").as(f)) :+
          coalesce(col("r.openfda.rxcui"), array().cast("array<string>")).as("openfda_rxcui")) ++
          RecallRaw.codeText.map(f => col(s"r.$f").as(f)): _*
      )
  }
}
