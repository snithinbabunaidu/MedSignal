package medsignal.signals.signal

import medsignal.clean.casedetail.CaseIndication
import medsignal.signals.counts.{AdverseEventStat, DrugQuarterTotal, QuarterTotal, ReactionQuarterTotal}
import medsignal.stats.{Disproportionality, TwoByTwo}
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.functions.{broadcast, coalesce, col, collect_list, countDistinct, lit, struct}

/** Cases in one quarter, as an element of a series. */
final case class QuarterCases(quarter: String, cases: Long)

/** A pair that passed the screen, with what the trend and the flags need.
  *
  * @param indicationCases
  *   cases in which the reaction is given as the reason for taking the drug
  */
final case class Candidate(
    rxcui: String,
    term: String,
    a: Long,
    b: Long,
    c: Long,
    d: Long,
    seriousCases: Long,
    pairSeries: Seq[QuarterCases],
    reactionSeries: Seq[QuarterCases],
    indicationCases: Long
)

/** What every candidate is measured against. The quarters before `firstQuarter` are already folded into it.
  *
  * @param quarters
  *   every quarter counted, sorted
  * @param total
  *   all cases per quarter
  * @param drugs
  *   cases per quarter of each drug, by `rxcui`
  */
final case class Background(
    firstQuarter: String,
    quarters: Seq[String],
    total: Map[String, Long],
    drugs: Map[String, Map[String, Long]]
)

object Background {

  /** Folds every quarter before `firstQuarter` into it; see `Trend.foldEarlier`. */
  def of(firstQuarter: String, total: Seq[QuarterTotal], drugs: Seq[DrugQuarterTotal]): Background = {
    val totals = Trend.foldEarlier(firstQuarter, total.map(t => t.quarter -> t.cases).toMap)
    val perDrug = drugs
      .groupBy(_.rxcui)
      .map { case (rxcui, rows) =>
        rxcui -> Trend.foldEarlier(firstQuarter, rows.map(r => r.quarter -> r.cases).toMap)
      }
    Background(firstQuarter, totals.keys.toSeq.sorted, totals, perDrug)
  }
}

/** Turns pair tables into signals: the screen, the statistics, the score, the trend and the flags. */
object SignalBuilder {

  private def table(p: PairTable): TwoByTwo = TwoByTwo(p.a, p.b, p.c, p.d)

  /** A pair becomes a signal when it passes the screen and its odds ratio and interval are defined. */
  def screened(p: PairTable, settings: SignalSettings): Boolean = {
    val t = table(p)
    settings.passes(t) && Disproportionality.ror(t).isDefined && Disproportionality.rorInterval(t).isDefined
  }

  /** A pair with enough cases whose odds ratio is not defined because no case has the drug without the
    * reaction (`b == 0`) or the reaction without the drug (`c == 0`). Extreme, not weak; counted and listed,
    * not written.
    */
  def isExtreme(p: PairTable, settings: SignalSettings): Boolean =
    p.a >= settings.minCases && (p.b == 0L || p.c == 0L)

  /** The signal of one candidate; nothing if a statistic is not defined. Pure. */
  def signalOf(c: Candidate, background: Background, settings: SignalSettings): Option[Signal] = {
    val t = TwoByTwo(c.a, c.b, c.c, c.d)
    def series(points: Seq[QuarterCases]): Map[String, Long] =
      Trend.foldEarlier(background.firstQuarter, points.map(p => p.quarter -> p.cases).toMap)
    for {
      prr <- Disproportionality.prr(t)
      chiSquare <- Disproportionality.chiSquare(t)
      ror <- Disproportionality.ror(t)
      interval <- Disproportionality.rorInterval(t)
    } yield {
      val pair = series(c.pairSeries)
      val seriousShare = Score.seriousShare(c.seriousCases, c.a)
      val growth = Trend.growth4q(background.quarters, pair)
      Signal(
        rxcui = c.rxcui,
        term = c.term,
        a = c.a,
        b = c.b,
        c = c.c,
        d = c.d,
        prr = prr,
        chiSquare = chiSquare,
        ror = ror,
        rorLower = interval._1,
        rorUpper = interval._2,
        seriousShare = seriousShare,
        growth4q = growth,
        score = Score.score(Disproportionality.ic025(t), seriousShare, growth, settings.weights),
        firstFlaggedQuarter = Trend.firstFlagged(
          background.quarters,
          pair,
          background.drugs.getOrElse(c.rxcui, Map.empty),
          series(c.reactionSeries),
          background.total,
          settings.passes
        ),
        indicationFlag = c.indicationCases >= settings.indicationMinCases,
        spikeFlag = Trend.spike(background.quarters, pair, settings.spikeMinCases, settings.spikeRatio),
        labeledStatus = Signal.NoLabel,
        decidingSetId = None,
        decidingVersion = None,
        passage = None,
        sectionsSearched = Seq.empty,
        triageStatus = Signal.Open
      )
    }
  }

  /** The signals of the pairs that pass the screen. The per-quarter series are gathered for those pairs only,
    * so there is no cross join; the drug and quarter totals are small and are broadcast.
    *
    * @param firstQuarter
    *   the first quarter of the loaded FAERS files; earlier quarters are folded into it
    */
  def build(
      pairs: Dataset[PairTable],
      stat: Dataset[AdverseEventStat],
      drugQ: Dataset[DrugQuarterTotal],
      reacQ: Dataset[ReactionQuarterTotal],
      totalQ: Dataset[QuarterTotal],
      indications: Dataset[CaseIndication],
      settings: SignalSettings,
      firstQuarter: String
  ): Dataset[Signal] = {
    val spark = pairs.sparkSession
    import spark.implicits._

    val kept = pairs.filter(p => screened(p, settings))
    val keys = broadcast(kept.select(col("rxcui"), col("term")))
    val drugsKept = broadcast(kept.select(col("rxcui")).distinct())
    val termsKept = broadcast(kept.select(col("term")).distinct())

    val point = struct(col("quarter"), col("cases"))
    val pairSeries = stat
      .join(keys, Seq("rxcui", "term"))
      .groupBy(col("rxcui"), col("term"))
      .agg(collect_list(point).as("pairSeries"))
    val reactionSeries = reacQ
      .join(termsKept, "term")
      .groupBy(col("term"))
      .agg(collect_list(point).as("reactionSeries"))
    val indicated = indications
      .join(keys, Seq("rxcui", "term"))
      .groupBy(col("rxcui"), col("term"))
      .agg(countDistinct(col("caseid")).as("indicationCases"))

    val background = spark.sparkContext.broadcast(
      Background.of(
        firstQuarter,
        totalQ.collect().toSeq,
        drugQ.join(drugsKept, "rxcui").as[DrugQuarterTotal].collect().toSeq
      )
    )

    kept
      .join(pairSeries, Seq("rxcui", "term"))
      .join(reactionSeries, "term")
      .join(indicated, Seq("rxcui", "term"), "left")
      .withColumn("indicationCases", coalesce(col("indicationCases"), lit(0L)))
      .as[Candidate]
      .flatMap(c => signalOf(c, background.value, settings))
  }
}
