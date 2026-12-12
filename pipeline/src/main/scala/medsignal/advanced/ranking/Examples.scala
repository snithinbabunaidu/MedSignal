package medsignal.advanced.ranking

import medsignal.advanced.classeffect.{ClassEffectSettings, ClassEffects}
import medsignal.backtest.asof.{Quarters, SignalHistory}
import medsignal.backtest.scoring.WarningMatcher
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.reference.warnings.FdaWarning
import medsignal.stats.TwoByTwo
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.functions.{broadcast, col, collect_set, countDistinct, lit, struct}

/** Builds one example per drug and reaction: its history row at the first quarter it was a flagged candidate,
  * with a label that says whether it was labeled or warned about within the horizon after that quarter.
  *
  * One row per pair, not one per quarter: the later rows of a signal are near copies of the first.
  */
object Examples {

  val Labeled: String = "labeled"

  private val CandidateColumns: Seq[String] = Seq(
    "rxcui",
    "term",
    "quarter",
    "a",
    "prr",
    "chiSquare",
    "rorLower",
    "seriousShare",
    "growth4q",
    "indicationFlag",
    "spikeFlag",
    "score"
  )

  /** `q` is after `from` and at most `horizon` quarters after it. The quarter `from` itself is outside: an
    * outcome in the quarter of the flag was not predicted. A name that is not a quarter gives `false`.
    */
  def inWindow(from: String, horizon: Int, q: String): Boolean =
    (for {
      start <- Quarters.index(from)
      at <- Quarters.index(q)
    } yield at > start && at <= start + horizon).getOrElse(false)

  /** For every drug and reaction a warning is about, the quarters of those warnings, ascending. */
  def warningQuarters(
      warnings: Seq[FdaWarning],
      formulary: Seq[FormularyDrug]
  ): Map[(String, String), Seq[String]] = {
    val warnedIn = warnings.map(w => w.warningId -> Quarters.of(w.warningDate)).toMap
    WarningMatcher
      .pairsOf(warnings, formulary)
      .flatMap(p => warnedIn.get(p.warningId).map(q => (p.rxcui, p.term) -> q))
      .groupBy(_._1)
      .map { case (pair, rows) => pair -> rows.map(_._2).distinct.sorted }
  }

  private def flag(b: Boolean): Double = if (b) 1.0 else 0.0

  /** The example of one pair from its first flagged row. The features come from that row alone.
    *
    * @param classPeers
    *   other drugs of the class flagged for the term in the same quarter
    * @param labeledQuarters
    *   the quarters in which the pair has a history row with status `labeled`
    * @param warnedQuarters
    *   the quarters of the FDA warnings about the pair
    */
  def exampleOf(
      c: Candidate,
      classPeers: Long,
      labeledQuarters: Seq[String],
      warnedQuarters: Seq[String],
      horizon: Int
  ): SourcedExample = {
    val becameLabeled = labeledQuarters.exists(inWindow(c.quarter, horizon, _))
    val warned = warnedQuarters.exists(inWindow(c.quarter, horizon, _))
    SourcedExample(
      RankingExample(
        c.rxcui,
        c.term,
        c.quarter,
        logCases = math.log1p(c.a.toDouble),
        prr = math.log1p(c.prr),
        chiSquare = math.log1p(c.chiSquare),
        rorLower = c.rorLower,
        seriousShare = c.seriousShare,
        growth4q = c.growth4q,
        indicationFlag = flag(c.indicationFlag),
        spikeFlag = flag(c.spikeFlag),
        classPeers = math.max(classPeers, 0L).toDouble,
        score = c.score,
        label = flag(becameLabeled || warned)
      ),
      becameLabeled,
      warned,
      warnedBefore = warnedQuarters.exists(_ <= c.quarter)
    )
  }

  /** One example per pair that was ever a flagged candidate.
    *
    * @param classRule
    *   the member rule of the class-effect task, which also says which labeled statuses count as flagged
    */
  def build(
      history: Dataset[SignalHistory],
      warnings: Seq[FdaWarning],
      formulary: Seq[FormularyDrug],
      horizon: Int,
      classRule: ClassEffectSettings
  ): Dataset[SourcedExample] = {
    val spark = history.sparkSession
    import spark.implicits._
    val first = history
      .flatMap { h =>
        if (ClassEffects.isFlagged(TwoByTwo(h.a, h.b, h.c, h.d), h.labeledStatus, classRule))
          Some(Candidate.of(h))
        else None
      }
      .groupByKey(c => (c.rxcui, c.term))
      .reduceGroups((x, y) => if (x.quarter <= y.quarter) x else y)
      .map(_._2)
    val flaggedDrugs = ClassEffects
      .flaggedMembers(history, formulary.toDS(), classRule)
      .groupBy(col("drugClass"), col("term"), col("quarter"))
      .agg(countDistinct(col("rxcui")).as("drugs"))
    val classOfDrug = ClassEffects.classOf(formulary, classRule).toSeq.toDF("rxcui", "drugClass")
    val labeled = history
      .filter(col("labeledStatus") === lit(Labeled))
      .groupBy(col("rxcui"), col("term"))
      .agg(collect_set(col("asOfQuarter")).as("labeledQuarters"))
    val warned = spark.sparkContext.broadcast(warningQuarters(warnings, formulary))
    first
      .toDF()
      .join(broadcast(classOfDrug), Seq("rxcui"), "left")
      .join(flaggedDrugs, Seq("drugClass", "term", "quarter"), "left")
      .join(labeled, Seq("rxcui", "term"), "left")
      .select(
        struct(CandidateColumns.map(col): _*).as("_1"),
        (col("drugs") - lit(1L)).as("_2"),
        col("labeledQuarters").as("_3")
      )
      .as[(Candidate, Option[Long], Option[Seq[String]])]
      .map { case (c, peers, quarters) =>
        exampleOf(
          c,
          peers.getOrElse(0L),
          quarters.getOrElse(Seq.empty),
          warned.value.getOrElse((c.rxcui, c.term), Seq.empty),
          horizon
        )
      }
  }
}
