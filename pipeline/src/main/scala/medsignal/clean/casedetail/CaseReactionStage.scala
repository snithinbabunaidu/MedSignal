package medsignal.clean.casedetail

import medsignal.clean.cases.Case
import medsignal.common.{Cadence, Delta, Rejects, RunContext, Stage, StageResult, Tables}
import medsignal.raw.faers.FaersReac
import org.apache.spark.sql.SparkSession

/** Builds `clean.case_reaction`: one row per case and reaction term. */
final class CaseReactionStage extends Stage {

  val name: String = "clean.case_reaction"

  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  def run(ctx: RunContext): StageResult = LargeJoins(ctx.spark)(load(ctx))

  private def load(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    val reac = Delta.read[FaersReac](Tables.raw("faers_reac"))
    val cases = Delta.read[Case](Tables.clean("case"))
    val path = Tables.clean("case_reaction")
    val (rows, rejects) = CaseDetailTransforms.caseReaction(reac, cases, ctx.runId)
    Delta.overwrite(rows, path)

    val counts = CaseDetailTransforms.reactionRowCounts(reac, cases)
    if (counts.rejected > 0L) Rejects.write(rejects)
    StageResult(counts.currentRows, Delta.read[CaseReaction](path).count(), counts.rejected)
  }
}
