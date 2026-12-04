package medsignal.clean.casedetail

import medsignal.clean.cases.Case
import medsignal.common.{Cadence, Delta, RunContext, Stage, StageResult, Tables}
import medsignal.identity.{DrugIdentity, DrugXref}
import medsignal.raw.faers.{FaersDrug, FaersIndi}
import org.apache.spark.sql.SparkSession

/** Builds `clean.case_indication`: one row per case, ingredient and indication term.
  *
  * `rowsIn` is the number of current indication rows. An indication whose drug did not resolve gives no row;
  * it is not a reject, for the same reason as in `clean.case_drug`.
  */
final class CaseIndicationStage extends Stage {

  val name: String = "clean.case_indication"

  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  def run(ctx: RunContext): StageResult = LargeJoins(ctx.spark)(load(ctx))

  private def load(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    val indi = Delta.read[FaersIndi](Tables.raw("faers_indi"))
    val drug = Delta.read[FaersDrug](Tables.raw("faers_drug"))
    val cases = Delta.read[Case](Tables.clean("case"))
    val xref = Delta.read[DrugXref](DrugIdentity.path)
    val path = Tables.clean("case_indication")
    Delta.overwrite(CaseDetailTransforms.caseIndication(indi, drug, cases, xref), path)

    val rowsIn = CaseDetailTransforms.currentRows(indi, cases).count()
    StageResult(rowsIn, Delta.read[CaseIndication](path).count(), 0L)
  }
}
