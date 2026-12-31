package medsignal.clean.caseprofile

/** What is known about a case as a report. Row of `clean.case_profile`, unique on `caseid`.
  *
  * @param sender
  *   who sent the version of the case that is kept
  * @param drugs
  *   the distinct drugs the report lists, in any role; a drug listed for several periods counts once
  */
final case class CaseProfile(caseid: Long, sender: Option[String], drugs: Long)
