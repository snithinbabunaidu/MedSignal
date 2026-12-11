package medsignal.publish.trials

import java.util.regex.Pattern

/** American spellings of trial terms, written the British way of MedDRA, which FAERS uses.
  *
  * ClinicalTrials.gov results are mostly in American English (DIARRHEA, ANEMIA, DYSPNEA), FAERS terms are
  * MedDRA preferred terms in British English (DIARRHOEA, ANAEMIA, DYSPNOEA), so an exact match misses the
  * most common trial terms. The rules change spelling only: FEVER is not PYREXIA and ANOREXIA is not
  * DECREASED APPETITE. A rewritten term is used only when it is a known FAERS term (see
  * [[TrialEvidenceBuilder.build]]).
  */
object Spelling {

  // (pattern, replacement), applied in order to an upper-case term; a look-behind keeps a rule from firing
  // on a word that already has the British spelling
  private val rules: Seq[(Pattern, String)] = Seq(
    "(?<![AO])EMIA\\b" -> "AEMIA", // ANEMIA, HYPERGLYCEMIA, LEUKEMIA, ISCHEMIA
    "(?<![AO])EMIC\\b" -> "AEMIC",
    "RRHEA\\b" -> "RRHOEA", // DIARRHEA, AMENORRHEA
    "PNEA\\b" -> "PNOEA", // DYSPNEA, APNEA
    "PNEIC\\b" -> "PNOEIC",
    "(?<![O])EDEMA" -> "OEDEMA", // EDEMA, LYMPHEDEMA
    "(?<!\\bO)(?<!OO)ESOPHAG" -> "OESOPHAG", // ESOPHAGITIS, GASTROESOPHAGEAL; not OESOPHAGITIS
    "(?<![O])ESTROGEN" -> "OESTROGEN",
    "(?<=\\b|PRE|POLY|HYPO|HYPER|ANTI|NON)HEM(?=[AO])" -> "HAEM", // HEMATURIA, HEMORRHAGE; not CHEMOTHERAPY
    "(?<![AO])ESTHE(?=S|T)" -> "AESTHE", // PARESTHESIA, HYPOESTHESIA
    "ISCHEM" -> "ISCHAEM",
    "\\bETIOLOG" -> "AETIOLOG",
    "\\bFET(?=AL|US)" -> "FOET",
    "\\bFEC(?=AL|ES)" -> "FAEC",
    "\\bCECUM" -> "CAECUM",
    "PEDIATRIC" -> "PAEDIATRIC",
    "ORTHOPEDIC" -> "ORTHOPAEDIC",
    "GYNECOLOG" -> "GYNAECOLOG",
    "\\bTUMOR" -> "TUMOUR",
    "\\bBEHAVIOR" -> "BEHAVIOUR",
    "\\bCOLOR" -> "COLOUR",
    "\\bLABOR\\b" -> "LABOUR",
    "\\bSULFA" -> "SULPHA"
  ).map { case (p, r) => (Pattern.compile(p), r) }

  /** The term with every rule applied; unchanged where none fits. */
  def british(term: String): String =
    Option(term).map(t => rules.foldLeft(t) { case (s, (p, r)) => p.matcher(s).replaceAll(r) }).orNull
}
