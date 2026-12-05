package medsignal.results.recall

import java.sql.Date

import medsignal.clean.recalls.RecallClean
import medsignal.common.{Cadence, Delta, RunContext, Stage, StageResult, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{Dataset, SparkSession}

/** One recall as the app shows it. Row of `results.Recall`, unique on `recallNumber`: the columns of
  * `clean.recall` plus `onFormulary`, true when `rxcui` is a formulary ingredient.
  */
final case class Recall(
    recallNumber: String,
    rxcui: Option[String],
    classification: String,
    status: String,
    reason: String,
    productText: String,
    firm: String,
    initiationDate: Option[Date],
    reportDate: Date,
    terminationDate: Option[Date],
    sourceUrl: String,
    onFormulary: Boolean
)

object RecallResults {

  def path: String = Tables.results("Recall")

  /** Every clean recall, flagged. A recall with no `rxcui` is kept and not flagged. */
  def build(clean: Dataset[RecallClean], formulary: Dataset[FormularyDrug])(implicit
      spark: SparkSession
  ): Dataset[Recall] = {
    import spark.implicits._
    val listed = spark.sparkContext.broadcast(formulary.map(_.rxcui).collect().toSet)
    clean.map(r =>
      Recall(
        r.recallNumber,
        r.rxcui,
        r.classification,
        r.status,
        r.reason,
        r.productText,
        r.firm,
        r.initiationDate,
        r.reportDate,
        r.terminationDate,
        r.sourceUrl,
        onFormulary = r.rxcui.exists(listed.value.contains)
      )
    )
  }
}

/** Writes `results.Recall` with a merge on `recallNumber`. */
final class RecallResultsStage extends Stage {

  val name: String = "results.recall"

  val cadences: Set[Cadence] = Set(Cadence.Weekly, Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val clean = Delta.read[RecallClean](Tables.clean("recall"))
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))
    val rows = RecallResults.build(clean, formulary)
    Delta.merge(rows, RecallResults.path, Seq("recallNumber"))
    StageResult(clean.count(), Delta.read[Recall](RecallResults.path).count(), 0L)
  }
}
