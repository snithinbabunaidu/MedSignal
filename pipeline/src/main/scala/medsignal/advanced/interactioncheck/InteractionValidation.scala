package medsignal.advanced.interactioncheck

import medsignal.clean.labels.LabelVersion
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.functions.col

/** A rate with its 95% Wilson interval. */
final case class RateInterval(successes: Int, trials: Int, rate: Double, low: Double, high: Double)

/** Joins pairs to the interactions sections of their drugs' reference labels and decides each pair. */
object InteractionValidation {

  /** LOINC code of the drug interactions section. */
  val InteractionsLoinc: String = "34073-7"

  /** The interactions text of each drug's current reference label: per `rxcui` the reference version with the
    * latest `effectiveDate`, ties broken by the highest `version`; its interactions sections joined by a
    * blank line. A drug without such a section has no entry.
    */
  def textByRxcui(sections: Dataset[LabelSection], versions: Dataset[LabelVersion]): Map[String, String] = {
    import sections.sparkSession.implicits._
    val current = versions
      .filter(_.isReference)
      .collect()
      .groupBy(_.rxcui)
      .values
      .map(_.maxBy(v => (v.effectiveDate.getTime, v.version)))
      .map(v => (v.setId, v.version, v.rxcui))
      .toSeq
    val chosen = current.toDF("setId", "version", "rxcui")
    sections
      .filter(col("loinc") === InteractionsLoinc)
      .join(chosen, Seq("setId", "version"))
      .select(col("rxcui"), col("text"))
      .as[(String, String)]
      .collect()
      .groupBy(_._1)
      .map { case (rxcui, rows) => rxcui -> rows.map(_._2).sorted.mkString("\n\n") }
  }

  /** Decides each pair of one sample. */
  def check(
      sample: String,
      pairs: Seq[(String, String)],
      textByRxcui: Map[String, String],
      formulary: Seq[FormularyDrug]
  ): Seq[InteractionCheck] = {
    val drugs = formulary.map(d => d.rxcui -> d).toMap
    pairs.map { case (a, b) =>
      val (drugA, drugB) = (drugs.get(a), drugs.get(b))
      val nameA = drugA.map(_.ingredient).getOrElse("")
      val nameB = drugB.map(_.ingredient).getOrElse("")
      val (textA, textB) = (textByRxcui.get(a), textByRxcui.get(b))
      val hitAB = textA.flatMap(Mention.find(_, nameB))
      val hitBA = textB.flatMap(Mention.find(_, nameA))
      val classMention =
        textA.exists(t => drugB.exists(d => Mention.mentions(t, d.drugClass))) ||
          textB.exists(t => drugA.exists(d => Mention.mentions(t, d.drugClass)))
      InteractionCheck(
        sample,
        a,
        b,
        nameA,
        nameB,
        checkable = textA.isDefined || textB.isDefined,
        aMentionsB = hitAB.isDefined,
        bMentionsA = hitBA.isDefined,
        confirmed = hitAB.isDefined || hitBA.isDefined,
        classMention = classMention,
        evidence = hitAB.orElse(hitBA)
      )
    }
  }

  def summary(sample: String, rows: Seq[InteractionCheck]): CheckSummary = {
    val checkable = rows.filter(_.checkable)
    val confirmed = checkable.count(_.confirmed)
    val either = checkable.count(r => r.confirmed || r.classMention)
    def share(k: Int): Option[Double] = if (checkable.isEmpty) None else Some(k.toDouble / checkable.size)
    CheckSummary(sample, rows.size, checkable.size, confirmed, share(confirmed), share(either))
  }

  /** `rate(top) / rate(random)`, or the reason it is not defined. */
  def ratio(top: CheckSummary, random: CheckSummary): Either[String, Double] =
    (top.rate, random.rate) match {
      case (Some(t), Some(r)) if r > 0.0 => Right(t / r)
      case (_, Some(_))                  =>
        Left(s"undefined (0 of ${random.checkable} ${random.sample} pairs confirmed)")
      case (_, None) => Left(s"undefined (no ${random.sample} pair is checkable)")
    }

  /** The 95% Wilson score interval of `successes` out of `trials`. `None` when `trials` is 0. */
  def wilson(successes: Int, trials: Int, z: Double = 1.959964): Option[RateInterval] =
    if (trials <= 0) None
    else {
      val n = trials.toDouble
      val p = successes / n
      val z2 = z * z
      val centre = (p + z2 / (2 * n)) / (1 + z2 / n)
      val half = z / (1 + z2 / n) * math.sqrt(p * (1 - p) / n + z2 / (4 * n * n))
      Some(RateInterval(successes, trials, p, math.max(0.0, centre - half), math.min(1.0, centre + half)))
    }
}
