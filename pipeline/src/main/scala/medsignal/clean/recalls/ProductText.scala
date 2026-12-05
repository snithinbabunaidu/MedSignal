package medsignal.clean.recalls

/** Drug name candidates in the free text of an openFDA `product_description`.
  *
  * Dose and form words are left in: `DrugIdentity` strips them when it resolves a name.
  */
object ProductText {

  /** Longer candidates are not names. */
  val MaxLength: Int = 80

  /** In this order and without repeats: the text before the first comma, before the first digit, and before
    * the first opening parenthesis. When the character does not occur, the whole text is the candidate. Each
    * is trimmed; empty ones and ones longer than `MaxLength` are dropped.
    */
  def candidates(productDescription: String): Seq[String] = {
    val text = Option(productDescription).getOrElse("")
    Seq(before(text, _ == ','), before(text, _.isDigit), before(text, _ == '('))
      .map(_.trim)
      .filter(c => c.nonEmpty && c.length <= MaxLength)
      .distinct
  }

  private def before(text: String, stop: Char => Boolean): String = text.takeWhile(c => !stop(c))
}
