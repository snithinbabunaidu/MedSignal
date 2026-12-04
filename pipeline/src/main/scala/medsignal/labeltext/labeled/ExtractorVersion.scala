package medsignal.labeltext.labeled

import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.labeltext.matcher.Matcher
import medsignal.labeltext.negation.Negation
import medsignal.labeltext.sentences.SentenceSplitter

/** The version of the whole extractor. It changes when a rule or the synonym file changes, not when FAERS
  * adds terms.
  */
object ExtractorVersion {

  def current(): String =
    s"s${SentenceSplitter.Version}.${DictionaryLoader.rulesVersion()}.m${Matcher.Version}.n${Negation.Version}"
}
