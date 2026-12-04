package medsignal.clean.recalls

import medsignal.common.{Cadence, Delta, Rejects, RunContext, SparkSessions, Stage, StageResult, Tables}
import medsignal.raw.recalls.RecallRaw
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.{col, count, size}

/** Builds `clean.recall` in full from `raw.recall_raw`. */
final class RecallStage extends Stage {

  val name: String = "clean.recall"

  val cadences: Set[Cadence] = Set(Cadence.Weekly, Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val raw = Delta.read[RecallRaw](Tables.raw("recall_raw"))
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))
    val (rows, rejects) = RecallTransforms.clean(raw, formulary, ctx.runId)
    val path = RecallStage.path
    Delta.overwrite(rows, path)
    val rejected = rejects.count()
    if (rejected > 0L) Rejects.write(rejects)
    StageResult(raw.count(), Delta.read[RecallClean](path).count(), rejected)
  }
}

/** `sbt "pipeline/runMain medsignal.clean.recalls.RecallStage"` prints the numbers of `docs/results/S5.md`
  * from the stored tables.
  */
object RecallStage {

  def path: String = Tables.clean("recall")

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("recall-report")
    import spark.implicits._
    val raw = Delta.read[RecallRaw](Tables.raw("recall_raw"))
    val clean = Delta.read[RecallClean](path)
    val total = clean.count()
    val resolved = clean.filter(col("rxcui").isNotNull).count()
    val unresolved = clean.filter(col("rxcui").isNull)
    val unresolvedWithOpenFda = unresolved
      .join(
        raw.filter(size(col("openfda_rxcui")) > 0).select(col("recall_number").as("recallNumber")),
        "recallNumber"
      )
      .count()
    println(s"raw rows                       ${raw.count()}")
    println(s"distinct recall numbers        ${raw.select("recall_number").distinct().count()}")
    println(s"clean rows                     $total")
    println(s"distinct recallNumber in clean ${clean.select("recallNumber").distinct().count()}")
    println(
      f"resolved                       $resolved of $total (${100.0 * resolved / math.max(total, 1L)}%.1f%%)"
    )
    println(s"unresolved                     ${total - resolved}")
    println(s"unresolved with openfda_rxcui  $unresolvedWithOpenFda")
    println("status values (raw):")
    raw
      .groupBy("status")
      .agg(count("*").as("n"))
      .orderBy(col("n").desc)
      .collect()
      .foreach(r => println(s"  $r"))
    println("rejects by reason (latest run):")
    Delta
      .readOrEmpty[medsignal.common.Reject](Tables.ops("rejects"))
      .filter(col("source") === RecallTransforms.Source)
      .groupBy("runId", "reason")
      .agg(count("*").as("n"))
      .orderBy(col("runId").desc)
      .collect()
      .foreach(r => println(s"  $r"))
    println("sample of 20 unresolved (by recallNumber):")
    unresolved
      .orderBy("recallNumber")
      .select("recallNumber", "productText")
      .as[(String, String)]
      .take(20)
      .foreach { case (n, t) => println(s"  $n | ${t.take(110)}") }
    println("resolved by formulary ingredient:")
    clean
      .join(Delta.read[FormularyDrug](Tables.raw("formulary")), "rxcui")
      .groupBy("ingredient")
      .agg(count("*").as("n"))
      .orderBy(col("n").desc)
      .collect()
      .take(15)
      .foreach(r => println(s"  $r"))
    spark.stop()
  }
}
