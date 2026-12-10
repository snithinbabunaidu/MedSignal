package medsignal.publish.trials

import medsignal.common.{Delta, RunContext, Tables}
import medsignal.publish.Publisher
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{broadcast, col}

/** `trial_evidence`: the trial evidence of the formulary drugs. Published empty when `results.TrialEvidence`
  * has not been built on this machine.
  */
final class TrialEvidencePublisher extends Publisher {

  val table: String = "trial_evidence"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS trial_evidence (
      |  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, trials BIGINT NOT NULL, affected BIGINT NOT NULL,
      |  at_risk BIGINT NOT NULL, serious_trials BIGINT NOT NULL, example_nct_id VARCHAR NOT NULL,
      |  PRIMARY KEY (rxcui, term))""".stripMargin
  )

  val columns: Seq[String] = TrialEvidencePublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("rxcui", "term")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    TrialEvidencePublisher.scoped(
      Publisher.optional[TrialEvidence](TrialEvidenceStage.Path),
      Delta.read[FormularyDrug](Tables.raw("formulary"))
    )
  }
}

object TrialEvidencePublisher {

  val Names: Seq[(String, String)] = Seq(
    "rxcui" -> "rxcui",
    "term" -> "term",
    "trials" -> "trials",
    "affected" -> "affected",
    "atRisk" -> "at_risk",
    "seriousTrials" -> "serious_trials",
    "exampleNctId" -> "example_nct_id"
  )

  /** The rows of formulary drugs only. */
  def scoped(evidence: Dataset[TrialEvidence], formulary: Dataset[FormularyDrug]): DataFrame =
    Publisher.renamed(
      evidence.join(broadcast(formulary.select(col("rxcui"))), Seq("rxcui"), "left_semi"),
      Names
    )
}
