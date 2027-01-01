package medsignal.api.feed

import scala.util.matching.Regex

/** An identifier read from a recall's own text.
  *
  * @param kind
  *   `ndc11` (product and package), `ndc9` (product only), `ndc10` (written without dashes, so which of the
  *   three 10-digit forms it is cannot be told) or `lot`
  * @param value
  *   the normalised form: digits only for an NDC, upper case for a lot
  * @param field
  *   the openFDA field it was read from
  * @param found
  *   the characters as written there
  * @param start
  *   where `found` begins in that field
  */
final case class Identifier(kind: String, value: String, field: String, found: String, start: Int)

/** NDCs and lot numbers in the free text of a recall. Pure. A copy of the pipeline's
  * `clean.recalls.RecallIdentifiers`: the modules cannot share classes, so a change goes into both.
  *
  * The `openfda.*` fields are not used: they list every package of a product, not the ones recalled, and are
  * missing from most recalls.
  */
object RecallIdentifiers {

  val Ndc11 = "ndc11"
  val Ndc9 = "ndc9"
  val Ndc10 = "ndc10"
  val Lot = "lot"

  val ProductField = "product_description"
  val CodeField = "code_info"
  val MoreCodeField = "more_code_info"

  private val Dash = "[ \\t]?[-\u2010\u2013][ \\t]?"

  private val ThreeSegments: Regex = s"(?<!\\w)(?<!\\d-)(\\d{4,5})$Dash(\\d{3,4})$Dash(\\d{1,2})(?![\\w-])".r
  private val TwoSegments: Regex = s"(?<!\\w)(?<!\\d-)(\\d{4,5})$Dash(\\d{3,4})(?![\\w/-]|\\.\\d)".r
  private val ElevenDigits: Regex = "(?<![\\w-])(\\d{11})(?![\\w-])".r
  private val TenDigits: Regex = "(?<![\\w-])(\\d{10})(?![\\w-])".r
  private val Spaced: Regex = "(?<![\\w-])(\\d{4,5}) (\\d{3,4}) (\\d{1,2})(?![\\w-])".r
  private val NdcWord: Regex = "(?i)\\bNDC".r

  /** How far after the word `NDC` a code without all three segments is still taken to be one. */
  private val NdcReach = 40

  /** Segment lengths of the NDC forms: the three 10-digit ones and the 11-digit billing one. */
  private val ThreeForms: Set[(Int, Int, Int)] = Set((4, 4, 2), (5, 3, 2), (5, 4, 1), (5, 4, 2))
  private val TwoForms: Set[(Int, Int)] = Set((4, 4), (5, 3), (5, 4))

  private def pad(s: String, width: Int): String = "0" * (width - s.length) + s

  /** NDCs written in `text`, as 11 digits (5-4-2); without a package segment, 9 (5-4); without any dash, the
    * 10 digits as written.
    */
  def ndcs(text: String, field: String): Seq[Identifier] = {
    val words = NdcWord.findAllMatchIn(text).map(_.start).toVector
    def named(at: Int) = words.exists(w => w < at && at - w <= NdcReach)

    val full = ThreeSegments.findAllMatchIn(text).toSeq.collect {
      case m if ThreeForms((m.group(1).length, m.group(2).length, m.group(3).length)) =>
        val value = pad(m.group(1), 5) + pad(m.group(2), 4) + pad(m.group(3), 2)
        Identifier(Ndc11, value, field, m.matched, m.start)
    }
    val undashed = ElevenDigits.findAllMatchIn(text).toSeq.collect {
      case m if named(m.start) => Identifier(Ndc11, m.group(1), field, m.matched, m.start)
    }
    val spaced = Spaced.findAllMatchIn(text).toSeq.collect {
      case m if named(m.start) && ThreeForms((m.group(1).length, m.group(2).length, m.group(3).length)) =>
        val value = pad(m.group(1), 5) + pad(m.group(2), 4) + pad(m.group(3), 2)
        Identifier(Ndc11, value, field, m.matched, m.start)
    }
    val tenDigits = TenDigits.findAllMatchIn(text).toSeq.collect {
      case m if named(m.start) => Identifier(Ndc10, m.group(1), field, m.matched, m.start)
    }
    val taken = (full ++ spaced).map(i => (i.start, i.start + i.found.length))
    val product = TwoSegments.findAllMatchIn(text).toSeq.collect {
      case m
          if named(m.start) && TwoForms((m.group(1).length, m.group(2).length)) &&
            !taken.exists { case (from, to) => m.start < to && from < m.end } =>
        Identifier(Ndc9, pad(m.group(1), 5) + pad(m.group(2), 4), field, m.matched, m.start)
    }
    (full ++ spaced ++ undashed ++ tenDigits ++ product).sortBy(_.start)
  }

  private val Token: Regex = "[A-Za-z0-9][A-Za-z0-9@_.:/+\\-]*".r

  private val Month = "(?:jan|feb|mar|apr|may|jun|jul|aug|sept?|oct|nov|dec)[a-z]*"

  /** Dates, strengths, sizes and counts, none of which is a lot. */
  private val NotALot: Seq[Regex] = Seq(
    "\\d{1,2}/\\d{1,2}(/\\d{2,4})?".r,
    "\\d{1,2}[/.]\\d{4}|\\d{4}[/.-]\\d{1,2}([/.-]\\d{1,2})?".r,
    "\\d{1,2}-\\d{1,2}-\\d{2,4}".r,
    s"(?i)(\\d{1,2}[- ]?)?$Month[- .]?\\d{2,4}".r,
    "(?i)\\d+(\\.\\d+)?(mg|mcg|g|kg|ml|l|oz|ct|count|units?|meq|iu|%)(/\\d*(\\.\\d+)?(mg|mcg|g|ml|l)?)?".r,
    "\\d{1,2}(st|nd|rd|th)?".r,
    "20[0-3]\\d".r,
    // package sizes: "30s", "1000s", "90-count"
    "[1-9]\\d{0,2}0[sS]".r,
    "(?i)\\d+-(count|ct|pack|pk)".r
  )

  private val Number: Regex = "\\d{1,5}(\\.\\d+)?".r

  /** What follows a number that is a strength, a count or a size: "100 mg", "100's", "1440 bottles". */
  private val Counted: Regex =
    "(?i)^[ \t]?-?[ \t]*(%|(mg|mcg|g|ml|units?|count|ct|million|metered|tablets?|capsules?|bottles?|['’]s)(?![a-z]))".r

  private val LotWord: Regex = "(?i)\\b(lots?|batch(es)?)(\\b|(?=\\d))".r

  /** A word stuck to the token it labels: "Lots15952", "Lot:AB12", "by:8/7/2020". */
  private val Glued: Regex = "(?i)^(lots?|batch(es)?|exp|bud|by)[#:.]*".r

  /** Text that ends in a lot word, so what follows is a lot whatever it looks like. */
  private val Labelled: Regex = "(?i)\\b(lots?|batch(es)?)\\s*(#|no\\.?|number)?\\s*:?\\s*$".r

  private val Date: Regex = "\\d{1,2}/\\d{1,2}(/\\d{2,4})?|\\d{1,2}/\\d{4}".r

  /** A token with a digit that is not a date, a size or part of an NDC. A code with no label is kept: many
    * recalls list their lots with no word before them. Straight after a lot word a short number is kept too.
    */
  def lots(text: String, field: String): Seq[Identifier] = {
    val codes = ndcs(text, field).map(i => (i.start, i.start + i.found.length))
    Token.findAllMatchIn(text).toSeq.flatMap { m =>
      val glued = Glued.findPrefixOf(m.matched).fold(0)(_.length)
      val found = m.matched.substring(glued).reverse.dropWhile(".:/-_+".contains(_)).reverse
      val at = m.start + glued
      def labelled = Labelled.findFirstIn(text.substring(math.max(0, at - 20), at)).isDefined
      def plain = found.length >= 3 && !NotALot.exists(_.pattern.matcher(found).matches)
      def named = found.length >= 2 && !Date.pattern.matcher(found).matches && labelled
      def counted = Number.pattern.matcher(found).matches &&
        Counted.findFirstIn(text.substring(at + found.length)).isDefined
      val isLot = found.exists(_.isDigit) && (plain || named) && !counted &&
        !codes.exists { case (from, to) => at < to && from < at + found.length }
      if (isLot) Some(Identifier(Lot, found.toUpperCase, field, found, at)) else None
    }
  }

  private val AllLots: Regex =
    "(?i)\\ball\\b[^.;]{0,40}?\\b(lots?|batch(es)?|unexpired|codes?|products?)\\b|\\bwithin (the |their )?expir".r

  private val Range: Regex =
    "(?i)(?<![/\\d])[A-Z]*\\d{3,}[A-Z]*\\s*(through|thru|\\bto\\b)\\s*[A-Z]*\\d{3,}|\\bnumbers? from\\b".r

  /** True when the text says every lot is recalled, or every lot still in date. */
  def saysAllLots(text: String): Boolean = AllLots.findFirstIn(text).isDefined

  /** True when lots are given as a range, which lists only its ends. */
  def saysRange(text: String): Boolean = Range.findFirstIn(text).isDefined

  /** Every identifier of one recall, the first mention of each. Lots come from the code text, and from the
    * product description only when it speaks of lots.
    */
  def read(productText: String, codeInfo: String, moreCodeInfo: String): Seq[Identifier] = {
    val product = Option(productText).getOrElse("")
    val coded = Seq(CodeField -> codeInfo, MoreCodeField -> moreCodeInfo).map { case (f, t) =>
      f -> Option(t).getOrElse("")
    }
    val productLots = LotWord.findFirstMatchIn(product).toSeq.flatMap { word =>
      lots(product, ProductField).filter(_.start >= word.end)
    }
    val all = coded.flatMap { case (field, text) => ndcs(text, field) ++ lots(text, field) } ++
      ndcs(product, ProductField) ++ productLots
    val seen = scala.collection.mutable.Set.empty[(String, String)]
    all.filter(i => seen.add((i.kind, i.value)))
  }

  private val OtherCode: Regex = "(?i)\\b(UPC|SKUs?|item (#|no|number|code))".r
  private val Compounded: Regex = "(?i)compound|\\bBUD\\b|beyond use|pharmacy|pedigree".r

  val UnreadableNdc = "NDC named but none readable"
  val OtherCodesOnly = "no NDC, only a UPC, SKU or item number"
  val CompoundedNoNdc = "no NDC, compounded or repackaged"
  val NoCode = "no NDC in the text"

  /** Why no NDC was read. */
  def reasonWithoutNdc(productText: String, codeText: String): String = {
    val text = s"${Option(productText).getOrElse("")}\n${Option(codeText).getOrElse("")}"
    if (NdcWord.findFirstIn(text).isDefined) UnreadableNdc
    else if (OtherCode.findFirstIn(text).isDefined) OtherCodesOnly
    else if (Compounded.findFirstIn(text).isDefined) CompoundedNoNdc
    else NoCode
  }
}
