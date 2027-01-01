package medsignal.labeltext.second

import medsignal.labeltext.eval.{Counts, Item, Scorer}

/** The rules, the model and both together against one checked set.
  *
  * @param rulesMissed
  *   checked reactions the rules did not find
  * @param recovered
  *   how many of those the model found
  * @param additions
  *   reactions only the model found
  * @param additionsCorrect
  *   how many of those are in the checked set
  */
final case class Comparison(
    rules: Counts,
    model: Counts,
    combined: Counts,
    rulesMissed: Long,
    recovered: Long,
    additions: Long,
    additionsCorrect: Long
) {
  def recoveredShare: Double = Scorer.ratio(recovered, rulesMissed)
  def additionPrecision: Double = Scorer.ratio(additionsCorrect, additions)
}

object Comparison {

  /** The rules stay the default: in `combined`, the model only adds reactions the rules do not have. */
  def of(checked: Set[Item], rules: Set[Item], model: Set[Item]): Comparison = {
    val ruleKeys = rules.map(_.key)
    val checkedKeys = checked.map(_.key)
    val added = model.filterNot(i => ruleKeys(i.key))
    val missed = checkedKeys -- ruleKeys
    Comparison(
      Scorer.score(checked, rules),
      Scorer.score(checked, model),
      Scorer.score(checked, rules ++ added),
      missed.size.toLong,
      added.count(i => missed(i.key)).toLong,
      added.size.toLong,
      added.count(i => checkedKeys(i.key)).toLong
    )
  }
}
