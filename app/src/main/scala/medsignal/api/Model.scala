package medsignal.api

import java.time.LocalDate

import io.circe.Codec

final case class Drug(rxcui: String, name: String, drugClass: Option[String], onFormulary: Boolean)
    derives Codec.AsObject

final case class Signal(
    rxcui: String,
    term: String,
    a: Long,
    b: Long,
    c: Long,
    d: Long,
    prr: Option[Double],
    chiSquare: Option[Double],
    ror: Option[Double],
    rorLower: Option[Double],
    rorUpper: Option[Double],
    seriousShare: Option[Double],
    growth4q: Option[Double],
    score: Option[Double],
    firstFlaggedQuarter: Option[String],
    indicationFlag: Boolean,
    spikeFlag: Boolean,
    labeledStatus: String,
    decidingSetId: Option[String],
    decidingVersion: Option[Int],
    passage: Option[String],
    sectionsSearched: List[String],
    triageStatus: String,
    category: Option[String] = None,
    setAsideCases: Long = 0L,
    singleSender: Option[String] = None,
    copyShare: Option[Double] = None,
    groupedTerms: Option[String] = None,
    tier: Option[Int] = None,
    closeOnLabel: List[String] = Nil // close reactions the label does state, as a sentence writes them
) derives Codec.AsObject

final case class AdverseEventStat(
    rxcui: String,
    term: String,
    quarter: String,
    cases: Long,
    seriousCases: Long,
    deathCases: Long,
    cumulativeCases: Long
) derives Codec.AsObject

final case class LabeledReaction(
    rxcui: String,
    setId: String,
    version: Int,
    term: String,
    extractorVersion: String,
    loinc: String,
    passage: String,
    startOffset: Int,
    endOffset: Int,
    negated: Boolean
) derives Codec.AsObject

final case class Recall(
    recallNumber: String,
    rxcui: Option[String],
    classification: String,
    status: String,
    reason: Option[String],
    productText: Option[String],
    firm: Option[String],
    initiationDate: Option[LocalDate],
    reportDate: LocalDate,
    terminationDate: Option[LocalDate],
    sourceUrl: Option[String],
    onFormulary: Boolean,
    drugName: Option[String]
) derives Codec.AsObject

final case class ChangeEvent(
    runDate: LocalDate,
    kind: String,
    objectKey: String,
    rxcui: Option[String],
    before: Option[String],
    after: Option[String]
) derives Codec.AsObject

final case class TriageDecision(
    eventId: String,
    rxcui: String,
    term: String,
    decision: String,
    note: Option[String],
    user: String,
    decidedAt: String,
    reason: Option[String] = None,
    cases: Option[Long] = None
) derives Codec.AsObject

/** What the counts leave out. */
final case class CountScope(setAsideManyDrugs: Long) derives Codec.AsObject

final case class SignalRow(signal: Signal, drugName: String, drugClass: Option[String]) derives Codec.AsObject

final case class DrugDetail(
    drug: Drug,
    signals: List[Signal],
    countsByQuarter: List[AdverseEventStat],
    labeledReactions: List[LabeledReaction]
) derives Codec.AsObject

final case class RunMetric(
    runId: Option[String],
    stage: String,
    rowsIn: Option[Long],
    rowsOut: Option[Long],
    rowsRejected: Option[Long],
    durationMs: Option[Long],
    newestSourceDate: Option[String],
    recordedAt: Option[String]
) derives Codec.AsObject

/** One row of C5's `check_result`, from the newest run that checked anything. */
final case class CheckResult(
    check: String,
    target: String,
    status: String,
    observed: Option[Double],
    threshold: Option[Double],
    message: Option[String],
    checkedAt: Option[String]
) derives Codec.AsObject

final case class ExtractionScore(
    extractorVersion: String,
    precision: Option[Double],
    recall: Option[Double],
    negationAccuracy: Option[Double],
    scoredAt: Option[String]
) derives Codec.AsObject

final case class Health(
    metrics: List[RunMetric],
    checks: List[CheckResult],
    extractionScores: List[ExtractionScore]
) derives Codec.AsObject

final case class TriageRequest(
    rxcui: String,
    term: String,
    decision: String,
    note: Option[String],
    user: String,
    reason: Option[String] = None
) derives Codec.AsObject

final case class ApiError(error: String) derives Codec.AsObject

object Signal:
  /** `sections_searched` is stored as LOINC codes joined by commas. */
  def splitSections(joined: String): List[String] =
    Option(joined).toList.flatMap(_.split(',').toList).map(_.trim).filter(_.nonEmpty)
