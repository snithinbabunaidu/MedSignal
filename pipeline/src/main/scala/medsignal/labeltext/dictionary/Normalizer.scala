package medsignal.labeltext.dictionary

import java.util.Locale

/** A word of a text: offsets into the text it came from, and its normalized form. */
final case class Token(start: Int, end: Int, norm: String)

/** The one tokenizer and stemmer for both sides of matching: FAERS terms and synonyms (L2) and label text
  * (L3). Rule-based; the stem only has to map the forms of a word to one string, it is not a real word.
  */
object Normalizer {

  /** Bump on any rule change; part of the dictionary's `rulesVersion`. */
  val Version: Int = 1

  private val Word = """[\p{L}\p{N}]+(?:['’][\p{L}]+)*""".r

  /** Every word of `text`. Anything that is not a letter or digit separates words, except an apostrophe
    * followed by letters inside a word (`Fournier's`).
    */
  def tokenize(text: String): Seq[Token] =
    Word
      .findAllMatchIn(Option(text).getOrElse(""))
      .map(m => Token(m.start, m.end, normalizeWord(m.matched)))
      .toVector

  /** Apostrophes removed, upper case, stemmed. */
  def normalizeWord(word: String): String =
    stem(word.replace("'", "").replace("’", "").toUpperCase(Locale.ROOT))

  /** In this order: `AE` and `OE` become `E`; under four letters, stop; `IES` becomes `Y` and stop; a final
    * `S` is dropped unless the word ends in `SS`, `US` or `IS`; then a final `E` is dropped from a word of at
    * least four letters.
    */
  def stem(upperToken: String): String = {
    val folded = upperToken.replace("AE", "E").replace("OE", "E")
    if (folded.length < 4) folded
    else if (folded.endsWith("IES")) folded.dropRight(3) + "Y"
    else {
      val noS =
        if (folded.endsWith("S") && !Seq("SS", "US", "IS").exists(folded.endsWith)) folded.dropRight(1)
        else folded
      if (noS.endsWith("E") && noS.length >= 4) noS.dropRight(1) else noS
    }
  }

  def key(text: String): Seq[String] = tokenize(text).map(_.norm)
}
