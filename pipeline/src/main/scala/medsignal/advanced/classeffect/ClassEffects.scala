package medsignal.advanced.classeffect

import medsignal.backtest.asof.SignalHistory
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.signal.Signal
import medsignal.stats.{Disproportionality, TwoByTwo}
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.functions.{col, countDistinct, lit, max, min}

/** A drug of a class that is flagged for a term, at the end of `quarter`. */
final case class FlaggedMember(drugClass: String, term: String, quarter: String, rxcui: String)

/** The class rule: a reaction is a class signal when enough drugs of the class are flagged for it and the
  * table pooled over the class passes the statistical screen as well.
  */
object ClassEffects {

  /** The rule for one drug, used for today's signals and for the history alike: its own table passes the
    * screen and its labeled status is one that counts (`unlabeled`, and `no_label` when the settings say so).
    */
  def isFlagged(table: TwoByTwo, labeledStatus: String, settings: ClassEffectSettings): Boolean =
    Disproportionality.isCandidate(table) && settings.flaggedStatuses.contains(labeledStatus)

  /** The pooled table passes the screen. Totals that contradict each other give `false`. */
  def pooledPasses(count: ClassQuarterCount): Boolean = count.table.exists(Disproportionality.isCandidate)

  /** `rxcui` to class, for the classes that are pooled. */
  def classOf(formulary: Seq[FormularyDrug], settings: ClassEffectSettings): Map[String, String] =
    formulary.filterNot(f => settings.excludes(f.drugClass)).map(f => f.rxcui -> f.drugClass).toMap

  /** The class signal of one class and term from its flagged drugs and its pooled counts; `None` when the
    * pooled table does not pass the screen. A table that passes has every statistic defined, so a missing one
    * is a fault in the counts and fails loudly.
    */
  def classSignal(
      drugsInClass: Int,
      rxcuis: Seq[String],
      count: ClassQuarterCount
  ): Option[ClassSignal] =
    count.table.filter(Disproportionality.isCandidate).map { t =>
      val statistics = for {
        prr <- Disproportionality.prr(t)
        chiSquare <- Disproportionality.chiSquare(t)
        ror <- Disproportionality.ror(t)
        interval <- Disproportionality.rorInterval(t)
      } yield (prr, chiSquare, ror, interval)
      statistics match {
        case Some((prr, chiSquare, ror, (lower, upper))) =>
          ClassSignal(
            count.drugClass,
            count.term,
            drugsInClass,
            rxcuis.distinct.length,
            rxcuis.distinct.sorted,
            t.a,
            t.b,
            t.c,
            t.d,
            prr,
            chiSquare,
            ror,
            lower,
            upper,
            firstFlaggedQuarter = None
          )
        case None =>
          throw new IllegalStateException(
            s"class ${count.drugClass}, term ${count.term}: the pooled table $t passes the screen but a " +
              "statistic is not defined"
          )
      }
    }

  /** Today's class signals: the flagged signals grouped by class and term, groups with at least `minDrugs`
    * drugs, joined to the pooled counts of the latest quarter. `firstFlaggedQuarter` is left empty.
    */
  def current(
      signals: Dataset[Signal],
      formulary: Dataset[FormularyDrug],
      counts: Dataset[ClassQuarterCount],
      settings: ClassEffectSettings
  ): Dataset[ClassSignal] = {
    import signals.sparkSession.implicits._
    val drugs = formulary.collect().toSeq
    val classes = classOf(drugs, settings)
    val sizes =
      classes.values.groupBy(identity).map { case (drugClass, members) => drugClass -> members.size }
    val groups = signals
      .flatMap { s =>
        if (isFlagged(TwoByTwo(s.a, s.b, s.c, s.d), s.labeledStatus, settings))
          classes.get(s.rxcui).map(drugClass => (drugClass, s.term, s.rxcui))
        else None
      }
      .groupByKey(m => (m._1, m._2))
      .mapGroups { (pair: (String, String), members: Iterator[(String, String, String)]) =>
        (pair._1, pair._2, members.map(_._3).toSeq.distinct.sorted)
      }
      .filter(_._3.length >= settings.minDrugs)
    val latest = counts.agg(max(col("quarter"))).as[Option[String]].head()
    val pooled = counts.filter(col("quarter") === lit(latest.getOrElse("")))
    groups
      .joinWith(pooled, groups("_1") === pooled("drugClass") && groups("_2") === pooled("term"))
      .flatMap { case ((_, _, rxcuis), count) =>
        classSignal(sizes.getOrElse(count.drugClass, 0), rxcuis, count)
      }
  }

  /** The drugs flagged at the end of each quarter of the history, with their class. */
  def flaggedMembers(
      history: Dataset[SignalHistory],
      formulary: Dataset[FormularyDrug],
      settings: ClassEffectSettings
  ): Dataset[FlaggedMember] = {
    import history.sparkSession.implicits._
    val classes = classOf(formulary.collect().toSeq, settings)
    history.flatMap { h =>
      if (isFlagged(TwoByTwo(h.a, h.b, h.c, h.d), h.labeledStatus, settings))
        classes.get(h.rxcui).map(drugClass => FlaggedMember(drugClass, h.term, h.asOfQuarter, h.rxcui))
      else None
    }
  }

  /** For every class and term, the first quarter at whose end the class rule held: at least `minDrugs` drugs
    * flagged in the history as of that quarter, and the counts pooled up to that quarter pass the screen.
    * Rows are (class, term, quarter).
    */
  def firstFlagged(
      history: Dataset[SignalHistory],
      formulary: Dataset[FormularyDrug],
      counts: Dataset[ClassQuarterCount],
      settings: ClassEffectSettings
  ): Dataset[(String, String, String)] = {
    import history.sparkSession.implicits._
    val held = flaggedMembers(history, formulary, settings)
      .groupBy(col("drugClass"), col("term"), col("quarter"))
      .agg(countDistinct(col("rxcui")).as("drugs"))
      .filter(col("drugs") >= settings.minDrugs)
      .select(col("drugClass"), col("term"), col("quarter"))
    counts
      .join(held, Seq("drugClass", "term", "quarter"), "left_semi")
      .as[ClassQuarterCount]
      .filter(c => pooledPasses(c))
      .groupBy(col("drugClass"), col("term"))
      .agg(min(col("quarter")).as("quarter"))
      .as[(String, String, String)]
  }

  /** Fills `firstFlaggedQuarter` from (class, term, quarter) rows; a signal with no such row keeps it empty.
    */
  def withFirstFlagged(signals: Seq[ClassSignal], first: Seq[(String, String, String)]): Seq[ClassSignal] = {
    val quarters = first.map { case (drugClass, term, quarter) => (drugClass, term) -> quarter }.toMap
    signals.map(s => s.copy(firstFlaggedQuarter = quarters.get((s.drugClass, s.term))))
  }
}
