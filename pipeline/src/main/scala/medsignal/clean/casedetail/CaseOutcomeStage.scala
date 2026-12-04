package medsignal.clean.casedetail

import medsignal.clean.cases.Case
import medsignal.common.{Cadence, Delta, Rejects, RunContext, Stage, StageResult, Tables}
import medsignal.raw.faers.FaersOutc
import org.apache.spark.sql.SparkSession

/** Builds `clean.case_outcome`: one row per case and outcome code. */
final class CaseOutcomeStage extends Stage {

  val name: String = "clean.case_outcome"

  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  def run(ctx: RunContext): StageResult = LargeJoins(ctx.spark)(load(ctx))

  private def load(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    val outc = Delta.read[FaersOutc](Tables.raw("faers_outc"))
    val cases = Delta.read[Case](Tables.clean("case"))
    val path = Tables.clean("case_outcome")
    val (rows, rejects) = CaseDetailTransforms.caseOutcome(outc, cases, ctx.runId)
    Delta.overwrite(rows, path)

    val counts = CaseDetailTransforms.outcomeRowCounts(outc, cases)
    if (counts.rejected > 0L) Rejects.write(rejects)
    StageResult(counts.currentRows, Delta.read[CaseOutcome](path).count(), counts.rejected)
  }
}
