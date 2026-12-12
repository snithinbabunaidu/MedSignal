package medsignal.labeltext.negation

/** The phrase lists of the negation rules, in the manner of NegEx (Chapman and others, 2001). Each phrase is
  * a sequence of lower-case tokens. Any change here bumps `Negation.Version`.
  */
object NegationRules {

  private def phrases(texts: String*): Seq[Seq[String]] = texts.map(_.split(' ').toSeq)

  /** Negate the mention that follows. */
  val preTriggers: Seq[Seq[String]] = phrases(
    "no",
    "no cases of",
    "no reports of",
    "no evidence of",
    "no occurrence of",
    "not associated with",
    "was not associated with",
    "were not associated with",
    "has not been associated with",
    "have not been associated with",
    "without",
    "absence of",
    "free of",
    "did not cause",
    "does not cause",
    "did not result in",
    "did not develop",
    "did not experience",
    "nor",
    "neither",
    "never",
    "did not show",
    "did not produce",
    "not known to cause",
    "not been shown to cause",
    "not expected to cause",
    "did not demonstrate",
    "did not reveal",
    "failed to demonstrate",
    "failed to reveal"
  )

  /** Negate the mention that precedes. */
  val postTriggers: Seq[Seq[String]] = phrases(
    "was not observed",
    "were not observed",
    "was not reported",
    "were not reported",
    "was not seen",
    "were not seen",
    "did not occur",
    "has not been observed",
    "have not been observed",
    "has not been reported",
    "have not been reported",
    "has not occurred",
    "have not occurred",
    "was not detected",
    "were not detected",
    "not observed",
    "not been observed",
    "not been seen",
    "was absent",
    "were absent",
    "was not demonstrated",
    "were not demonstrated",
    "was not found",
    "were not found",
    "were not identified",
    "was not identified"
  )

  /** Look like negation but are not; they consume their tokens so that no trigger is found inside them. */
  val pseudoTriggers: Seq[Seq[String]] = phrases(
    "no increase",
    "no decrease",
    "no change",
    "no difference",
    "no longer",
    "not only",
    "no dose adjustment",
    "with or without",
    "with and without",
    "no correlation",
    "no apparent correlation",
    "or without",
    "whether or not",
    "without regard to",
    "not necessarily",
    "cannot be ruled out",
    "cannot be excluded",
    "can not be ruled out",
    "no alternative"
  )

  /** A trigger reaches further than the window along a list ("no cases of A, B, C or D"); any of these words
    * between the trigger and the mention shows that the sentence has left the list.
    */
  val listBreakers: Set[String] =
    Set(
      "is",
      "are",
      "was",
      "were",
      "has",
      "have",
      "had",
      "with",
      "who",
      "which",
      "that",
      "when",
      "may",
      "can"
    )

  /** End the scope of a trigger. */
  val terminators: Set[String] = Set("but", "however", "although", "though", "except", ";")

  val Pre: String = "pre"
  val Post: String = "post"
  val Pseudo: String = "pseudo"

  /** Every phrase with its kind, pseudo-triggers first so that they win a tie in length. */
  val all: Seq[(Seq[String], String)] =
    pseudoTriggers.map(_ -> Pseudo) ++ preTriggers.map(_ -> Pre) ++ postTriggers.map(_ -> Post)
}
