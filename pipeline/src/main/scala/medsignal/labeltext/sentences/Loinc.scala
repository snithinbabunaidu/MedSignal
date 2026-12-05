package medsignal.labeltext.sentences

/** The label sections searched for reactions, in priority order (used by L5 to pick one mention).
  *
  * Old-format labels have no 43685-7; they carry warnings under 34071-1 and precautions under 42232-9
  * (confirmed by F5, `docs/decisions/F5-xmldoc-on-spl.md`). Both keep their own code and rank right after
  * 43685-7 (contracts.md decisions 14 and 31).
  */
object Loinc {
  val BoxedWarning: String = "34066-1"
  val WarningsAndPrecautions: String = "43685-7"
  val Warnings: String = "34071-1"
  val Precautions: String = "42232-9"
  val AdverseReactions: String = "34084-4"
  val DrugInteractions: String = "34073-7"

  val searched: Seq[String] =
    Seq(BoxedWarning, WarningsAndPrecautions, Warnings, Precautions, AdverseReactions, DrugInteractions)

  /** 0 for the highest priority; codes outside `searched` come last. */
  def priority(loinc: String): Int = {
    val i = searched.indexOf(loinc)
    if (i < 0) searched.length else i
  }
}
