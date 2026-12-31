package medsignal.api

import java.sql.{Date, Timestamp}

import doobie.*
import doobie.implicits.*

/** Column lists and row readers shared by the route groups. */
object Columns:

  val signal: Fragment = fr"""s.rxcui, s.term, s.a, s.b, s.c, s.d, s.prr, s.chi_square, s.ror, s.ror_lower,
    s.ror_upper, s.serious_share, s.growth4q, s.score, s.first_flagged_quarter, s.indication_flag,
    s.spike_flag, s.labeled_status, s.deciding_set_id, s.deciding_version, s.passage, s.sections_searched"""

  /** The triage status a decision made since the last publish shows: the newest event, else the column. A
    * dismissed signal is `reopened` once its cases reach one and a half times what they were when it was
    * dismissed, and at least five more. The numbers are written into the text, because the expression is also
    * grouped by.
    */
  val currentStatus: Fragment = fr"""CASE WHEN t.decision = 'dismiss' AND t.cases IS NOT NULL
      AND s.a >= t.cases + 5 AND s.a * 2 >= t.cases * 3 THEN 'reopened'
    ELSE COALESCE(t.decision, s.triage_status) END"""

  /** A filter on the current status. A reopened signal is open work, so `open` includes it. */
  def statusIs(status: String): Fragment =
    if status == "open" then currentStatus ++ fr"IN ('open', 'reopened')" else currentStatus ++ fr"= $status"

  val latestTriage: Fragment = fr"""LEFT JOIN (
      SELECT e.rxcui, e.term, e.decision, e.cases FROM triage_event e
      JOIN (SELECT rxcui, term, MAX(decided_at) AS m FROM triage_event GROUP BY rxcui, term) x
        ON x.rxcui = e.rxcui AND x.term = e.term AND x.m = e.decided_at
    ) t ON t.rxcui = s.rxcui AND t.term = s.term"""

  /** The category of a term that is not a clinical reaction; no row for a clinical one. */
  val termCategory: Fragment = fr"LEFT JOIN term_category tc ON tc.term = s.term"

  /** Everything said about a signal outside its own table: the term's category, the cases set aside and
    * whether the cases look like one source.
    */
  val notes: Fragment =
    termCategory ++ fr"LEFT JOIN set_aside sa ON sa.rxcui = s.rxcui AND sa.term = s.term" ++
      fr"LEFT JOIN pair_flag f ON f.rxcui = s.rxcui AND f.term = s.term" ++
      fr"LEFT JOIN term_group tg ON tg.term = s.term" ++
      fr"LEFT JOIN signal_priority p ON p.rxcui = s.rxcui AND p.term = s.term"

  /** The columns of `notes`, after the signal's columns and its current status. */
  val noteColumns: Fragment =
    fr"tc.category, COALESCE(sa.cases, 0), f.single_sender, f.copy_share, tg.members, p.tier"

  /** A signal row as stored, plus the current triage status and the term's category. */
  final case class SignalColumns(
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
      sectionsSearched: String,
      currentStatus: String,
      category: Option[String],
      setAsideCases: Long,
      singleSender: Option[String],
      copyShare: Option[Double],
      groupedTerms: Option[String],
      tier: Option[Int]
  ) derives Read

  def toSignal(r: SignalColumns): Signal =
    Signal(
      r.rxcui,
      r.term,
      r.a,
      r.b,
      r.c,
      r.d,
      r.prr,
      r.chiSquare,
      r.ror,
      r.rorLower,
      r.rorUpper,
      r.seriousShare,
      r.growth4q,
      r.score,
      r.firstFlaggedQuarter,
      r.indicationFlag,
      r.spikeFlag,
      r.labeledStatus,
      r.decidingSetId,
      r.decidingVersion,
      r.passage,
      Signal.splitSections(r.sectionsSearched),
      r.currentStatus,
      r.category,
      r.setAsideCases,
      r.singleSender,
      r.copyShare,
      r.groupedTerms,
      r.tier
    )

  final case class RecallColumns(
      recallNumber: String,
      rxcui: Option[String],
      classification: String,
      status: String,
      reason: Option[String],
      productText: Option[String],
      firm: Option[String],
      initiationDate: Option[Date],
      reportDate: Date,
      terminationDate: Option[Date],
      sourceUrl: Option[String],
      onFormulary: Boolean,
      drugName: Option[String]
  ) derives Read

  /** Recall columns of `recall r LEFT JOIN drug d`, with the drug's name last. */
  val recall: Fragment = fr"""r.recall_number, r.rxcui, r.classification, r.status, r.reason, r.product_text,
    r.firm, r.initiation_date, r.report_date, r.termination_date, r.source_url, r.on_formulary, d.name"""

  def toRecall(r: RecallColumns): Recall =
    Recall(
      r.recallNumber,
      r.rxcui,
      r.classification,
      r.status,
      r.reason,
      r.productText,
      r.firm,
      r.initiationDate.map(_.toLocalDate),
      r.reportDate.toLocalDate,
      r.terminationDate.map(_.toLocalDate),
      r.sourceUrl,
      r.onFormulary,
      r.drugName
    )

  def text(t: Timestamp): String = t.toLocalDateTime.toString
