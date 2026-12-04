package medsignal.clean.casedetail

import medsignal.clean.cases.Case
import medsignal.common.{Cadence, Delta, RunContext, Stage, StageResult, Tables}
import medsignal.identity.{DrugIdentity, DrugXref}
import medsignal.raw.faers.FaersDrug
import org.apache.spark.sql.SparkSession
import org.slf4j.LoggerFactory

/** Builds `clean.case_drug`: one row per case and suspect ingredient.
  *
  * `rowsIn` is the number of current drug rows of every role. `rowsRejected` is the number of suspect rows
  * left out because their name did not resolve; they are counted, not written as rejects.
  */
final class CaseDrugStage extends Stage {

  val name: String = "clean.case_drug"

  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  def run(ctx: RunContext): StageResult = LargeJoins(ctx.spark)(load(ctx))

  private def load(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    val drug = Delta.read[FaersDrug](Tables.raw("faers_drug"))
    val cases = Delta.read[Case](Tables.clean("case"))
    val xref = Delta.read[DrugXref](DrugIdentity.path)
    val path = Tables.clean("case_drug")
    Delta.overwrite(CaseDetailTransforms.caseDrug(drug, cases, xref), path)

    val counts = CaseDetailTransforms.drugRowCounts(drug, cases, xref)
    val rowsOut = Delta.read[CaseDrug](path).count()
    LoggerFactory
      .getLogger(classOf[CaseDrugStage])
      .info(
        s"$name: ${counts.currentRows} current drug rows, $rowsOut rows written, " +
          s"${counts.unresolvedSuspectRows} suspect rows with an unresolved name left out"
      )
    StageResult(counts.currentRows, rowsOut, counts.unresolvedSuspectRows)
  }
}
