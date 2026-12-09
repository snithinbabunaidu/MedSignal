package medsignal.advanced.classeffect

import com.typesafe.config.Config
import medsignal.stats.TwoByTwo

/** A reaction that is a candidate signal for several drugs of one formulary class, with the 2x2 table pooled
  * over the class. Row of `results.ClassSignal`, unique on (`drugClass`, `term`).
  *
  * The pooled table counts distinct cases that list any drug of the class, so a case with two drugs of the
  * class counts once; it is not the sum of the member drugs' tables.
  *
  * @param drugsInClass
  *   formulary drugs in the class
  * @param drugsFlagged
  *   of those, the drugs that are flagged for this term today
  * @param rxcuis
  *   the flagged drugs, sorted
  * @param a
  *   cases with a drug of the class and the term
  * @param b
  *   cases with a drug of the class and without the term
  * @param c
  *   cases with the term and no drug of the class
  * @param d
  *   every other case
  * @param firstFlaggedQuarter
  *   the first quarter at whose end the class rule held; empty without `results.SignalHistory`
  */
final case class ClassSignal(
    drugClass: String,
    term: String,
    drugsInClass: Int,
    drugsFlagged: Int,
    rxcuis: Seq[String],
    a: Long,
    b: Long,
    c: Long,
    d: Long,
    prr: Double,
    chiSquare: Double,
    ror: Double,
    rorLower: Double,
    rorUpper: Double,
    firstFlaggedQuarter: Option[String]
)

/** The four totals behind one pooled table, all counted up to and including `quarter`.
  *
  * @param classTermCases
  *   cases with a drug of the class and the term
  * @param classCases
  *   cases with a drug of the class
  * @param termCases
  *   cases with the term, whatever the drugs
  * @param allCases
  *   every case
  */
final case class ClassQuarterCount(
    drugClass: String,
    term: String,
    quarter: String,
    classTermCases: Long,
    classCases: Long,
    termCases: Long,
    allCases: Long
) {

  /** The pooled 2x2 table; `None` when the totals contradict each other. */
  def table: Option[TwoByTwo] = TwoByTwo.fromMarginals(allCases, classCases, termCases, classTermCases)
}

/** One class-scope FDA warning and one of its terms against the class history.
  *
  * @param drugClass
  *   the formulary class the warning's target matched, or the target as written when it matched none
  * @param warningQuarter
  *   the quarter that contains the warning date
  * @param firstFlaggedQuarter
  *   the first quarter at whose end the class rule held for this term
  * @param leadQuarters
  *   quarters from that quarter to the warning; negative when the flag came after
  * @param flaggedBefore
  *   the flag came at least one quarter before the warning
  */
final case class ClassWarningResult(
    warningId: String,
    drugClass: String,
    term: String,
    warningQuarter: String,
    firstFlaggedQuarter: Option[String],
    leadQuarters: Option[Int],
    flaggedBefore: Boolean
)

/** The settings of `conf.d/V3.conf`.
  *
  * @param minDrugs
  *   a class signal needs at least this many flagged drugs of the class
  * @param countNoLabel
  *   also count a drug whose signal has no label to compare with (`no_label`). Off by default: the rule is
  *   then the brief's, unlabeled candidates only. On a machine without label tables every signal is
  *   `no_label`, and switching this on gives the statistical screen alone, an upper bound
  * @param excludeClasses
  *   formulary classes that are not pooled, because they are a bucket and not a drug class
  */
final case class ClassEffectSettings(minDrugs: Int, countNoLabel: Boolean, excludeClasses: Seq[String]) {

  /** The labeled statuses with which a candidate counts as flagged. */
  def flaggedStatuses: Set[String] =
    if (countNoLabel) Set(ClassEffectSettings.Unlabeled, ClassEffectSettings.NoLabel)
    else Set(ClassEffectSettings.Unlabeled)

  /** Class names are compared trimmed and in upper case. */
  def excludes(drugClass: String): Boolean =
    excludeClasses.map(ClassEffectSettings.normal).contains(ClassEffectSettings.normal(drugClass))
}

object ClassEffectSettings {

  val Unlabeled: String = "unlabeled"
  val NoLabel: String = "no_label"

  def normal(text: String): String = text.trim.toUpperCase

  def load(config: Config): ClassEffectSettings = {
    import scala.jdk.CollectionConverters._
    ClassEffectSettings(
      config.getInt("medsignal.classeffect.minDrugs"),
      config.getBoolean("medsignal.classeffect.countNoLabel"),
      config.getStringList("medsignal.classeffect.excludeClasses").asScala.toSeq
    )
  }
}
