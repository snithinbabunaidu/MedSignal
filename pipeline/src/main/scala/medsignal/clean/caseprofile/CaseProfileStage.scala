package medsignal.clean.caseprofile

import medsignal.clean.casedetail.LargeJoins
import medsignal.clean.cases.{Case, CaseStage}
import medsignal.common.{Cadence, Delta, RunContext, Stage, StageResult, Tables}
import medsignal.raw.faers.{FaersDrug, FaersSender, FaersSenderStage}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{coalesce, col, countDistinct, lit, max, trim, upper}
import org.slf4j.LoggerFactory

/** Builds `clean.case_profile` in full from `clean.case` and the raw report lines of the version kept. */
final class CaseProfileStage extends Stage {

  import CaseProfileStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult = LargeJoins(ctx.spark) {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val profiles = build(
      Delta.read[Case](CaseStage.path),
      Delta.read[FaersDrug](Tables.raw("faers_drug")),
      Delta.readOrEmpty[FaersSender](FaersSenderStage.TablePath)
    )
    Delta.overwrite(profiles, Path)
    val written = Delta.read[CaseProfile](Path).count()
    log.info(s"$Name: $written case profiles")
    StageResult(written, written, 0L)
  }
}

object CaseProfileStage {

  val Name: String = "clean.case_profile"

  def Path: String = Tables.clean("case_profile")

  private val log = LoggerFactory.getLogger(classOf[CaseProfileStage])

  /** One row per case. A drug is its active ingredient where the report gives one, else the name written. */
  def build(
      cases: Dataset[Case],
      drugs: Dataset[FaersDrug],
      senders: Dataset[FaersSender]
  ): Dataset[CaseProfile] = {
    import cases.sparkSession.implicits._
    val kept = cases.select(col("caseid"), col("primaryid"))
    val named = drugs.select(
      col("primaryid"),
      upper(trim(coalesce(col("prod_ai"), col("drugname")))).as("drug")
    )
    val counted = named.groupBy(col("primaryid")).agg(countDistinct(col("drug")).as("drugs"))
    // a version listed in two quarterly files has the same sender in both
    val sent = senders.toDF().groupBy(col("primaryid")).agg(max(col("sender")).as("sender"))
    kept
      .join(counted, Seq("primaryid"), "left")
      .join(sent, Seq("primaryid"), "left")
      .select(col("caseid"), col("sender"), coalesce(col("drugs"), lit(0L)).as("drugs"))
      .as[CaseProfile]
  }
}
