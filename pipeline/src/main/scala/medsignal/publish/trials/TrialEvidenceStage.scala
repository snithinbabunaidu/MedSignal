package medsignal.publish.trials

import medsignal.common.{Cadence, Delta, RunContext, Stage, StageResult, Tables}
import medsignal.raw.trials.TrialAdverseEvent
import medsignal.signals.signal.Signal
import org.apache.spark.sql.SparkSession
import org.slf4j.LoggerFactory

/** Writes `results.TrialEvidence`, and logs how many trial terms meet a FAERS term. */
final class TrialEvidenceStage extends Stage {

  import TrialEvidenceStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val events = Delta.read[TrialAdverseEvent](Tables.raw("trial_adverse_event"))
    val rowsIn = events.count()
    log.info(
      s"$Name: ${TrialEvidenceBuilder.withoutRxcui(events)} of $rowsIn rows have no rxcui and are left out"
    )
    val signalTable = Tables.results("Signal")
    val known =
      if (Delta.exists(signalTable)) Some(Delta.read[Signal](signalTable).select("term").as[String]) else None
    Delta.overwrite(TrialEvidenceBuilder.build(events, known).coalesce(1), Path)
    val stored = Delta.read[TrialEvidence](Path)
    if (Delta.exists(signalTable)) {
      val m = TrialEvidenceBuilder.matchRate(stored, Delta.read[Signal](Tables.results("Signal")))
      log.info(
        s"$Name: ${m.signalsWithEvidence} of ${m.signals} signals have trial evidence; " +
          s"${m.termsMatched} of ${m.terms} trial terms equal a FAERS term (after British spelling)"
      )
    }
    StageResult(rowsIn, stored.count(), 0L)
  }
}

object TrialEvidenceStage {

  val Name: String = "advanced.trial_evidence"

  def Path: String = Tables.results("TrialEvidence")

  private val log = LoggerFactory.getLogger(classOf[TrialEvidenceStage])
}
