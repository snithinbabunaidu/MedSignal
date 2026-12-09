package medsignal.advanced.interactioncheck

/** One drug pair of a sample, checked against the drug interactions sections of the two drugs' reference
  * labels. Row of `results.InteractionCheck`, unique on (`sample`, `rxcuiA`, `rxcuiB`), with `rxcuiA <
  * rxcuiB`.
  *
  * @param sample
  *   `top`, `random_formulary` or `random_coreported`
  * @param checkable
  *   at least one of the two drugs has an interactions section
  * @param aMentionsB
  *   B's ingredient name is in A's section
  * @param confirmed
  *   `aMentionsB || bMentionsA`; a class name alone does not confirm
  * @param classMention
  *   either section names the other drug's class
  * @param evidence
  *   the sentence around the first name match, at most 300 characters
  */
final case class InteractionCheck(
    sample: String,
    rxcuiA: String,
    rxcuiB: String,
    nameA: String,
    nameB: String,
    checkable: Boolean,
    aMentionsB: Boolean,
    bMentionsA: Boolean,
    confirmed: Boolean,
    classMention: Boolean,
    evidence: Option[String]
)

/** The counts of one sample. `rate` is `confirmed / checkable`; `classOrNameRate` counts a pair when it is
  * confirmed or has a class mention. Both are `None` when no pair is checkable.
  */
final case class CheckSummary(
    sample: String,
    pairs: Int,
    checkable: Int,
    confirmed: Int,
    rate: Option[Double],
    classOrNameRate: Option[Double]
)

object InteractionCheck {
  val Top: String = "top"
  val RandomFormulary: String = "random_formulary"
  val RandomCoReported: String = "random_coreported"
  val Samples: Seq[String] = Seq(Top, RandomFormulary, RandomCoReported)
}
