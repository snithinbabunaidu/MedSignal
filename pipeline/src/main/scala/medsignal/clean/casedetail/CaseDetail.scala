package medsignal.clean.casedetail

/** A suspect drug of a case, by ingredient. Row of `clean.case_drug`, unique on (`caseid`, `rxcui`).
  *
  * @param role
  *   `PS` when any report line for this ingredient named it primary suspect, otherwise `SS`
  */
final case class CaseDrug(caseid: Long, rxcui: String, role: String)

/** A reaction of a case. Row of `clean.case_reaction`, unique on (`caseid`, `term`). `term` is the reported
  * term, upper-cased and trimmed.
  */
final case class CaseReaction(caseid: Long, term: String)

/** An outcome of a case. Row of `clean.case_outcome`, unique on (`caseid`, `outcome`). `outcome` is one of
  * `DE, LT, HO, DS, CA, RI, OT`.
  */
final case class CaseOutcome(caseid: Long, outcome: String)

/** Why a drug of a case was taken. Row of `clean.case_indication`, unique on (`caseid`, `rxcui`, `term`).
  * Every role is kept, not only suspect drugs.
  */
final case class CaseIndication(caseid: Long, rxcui: String, term: String)
