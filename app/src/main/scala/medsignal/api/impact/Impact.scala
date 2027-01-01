package medsignal.api.impact

import java.util.regex.Pattern

import io.circe.{Codec, Decoder, Encoder}
import medsignal.api.site.{Notice, NoticeCode, Watch}

/** What can be said about one product and one recall. There is no "safe": `NoMatch` means only that nothing
  * was found.
  */
enum Answer(val text: String, val rank: Int):
  case Affected extends Answer("affected", 0)
  case CannotTell extends Answer("cannot_tell", 1)
  case NoMatch extends Answer("no_match", 2)

object Answer:
  given Encoder[Answer] = Encoder.encodeString.contramap(_.text)
  given Decoder[Answer] =
    Decoder.decodeString.emap(s => values.find(_.text == s).toRight(s"'$s' is not an answer"))

  /** The answer over several recalls: the most serious one; `NoMatch` when there are none. */
  def worst(answers: Iterable[Answer]): Answer = answers.minByOption(_.rank).getOrElse(NoMatch)

/** A product in hand or on an invoice. `ndc` is 11 digits. */
final case class Item(
    ndc: Option[String],
    lot: Option[String],
    name: Option[String],
    rxcui: Option[String] = None
) derives Codec.AsObject

/** The words of the recall a finding rests on. */
final case class Evidence(field: String, before: String, found: String, after: String) derives Codec.AsObject

/** What one recall means for one item. */
final case class Finding(
    recallNumber: String,
    answer: Answer,
    why: String,
    evidence: Option[Evidence]
) derives Codec.AsObject

/** One lot as it was typed or uploaded, which may hold more than the lot: a label, an expiry date, a second
  * lot or a suffix. It says how a lot a recall names stands to it. Pure.
  */
final class LotCell(written: String):
  import LotCell.*

  val text: String = written.trim
  val squashed: String = squash(text)
  val folded: String = fold(text)

  /** The parts of the cell that stand on their own, as written. */
  val tokens: List[String] =
    Between.split(text).toList.map(Edges.matcher(_).replaceAll("")).filter(_.nonEmpty)

  private val standing: Set[String] = tokens.map(squash).filter(_.length >= ShortestToken).toSet

  /** The parts between any punctuation, for lots too short to be looked for inside another. */
  private val pieces: Set[String] = Punctuation.split(text).toSet.map(fold).filter(_.nonEmpty)

  /** True when the cell is one lot number and nothing else. */
  val clean: Boolean = Single.matches(text) && text.exists(_.isDigit)

  /** The listed lot is the cell, or stands in it as a token of its own. */
  def names(listed: String): Boolean = namesSquashed(squash(listed))

  /** `names` for a lot already squashed: a recall can list thousands. */
  def namesSquashed(code: String): Boolean = code == squashed || standing(code)

  /** The listed lot is held in the cell, or reads the same with O as 0 and I as 1. */
  def resembles(listed: String): Boolean = resemblesFolded(fold(listed))

  /** `resembles` for a lot already folded. */
  def resemblesFolded(code: String): Boolean =
    code.nonEmpty && (code == folded || pieces(code) ||
      (code.length >= ShortestToken && folded.contains(code)))

object LotCell:

  /** Lots shorter than this are too common to be looked for inside other words. */
  val ShortestToken = 4

  private val Between = java.util.regex.Pattern.compile("[\\s,;:|&=#()\\[\\]{}\"']+")
  private val Edges = java.util.regex.Pattern.compile("^[._*-]+|[._*-]+$")
  private val Punctuation = java.util.regex.Pattern.compile("[^A-Za-z0-9]+")
  private val Single = "[A-Za-z0-9]+([._@-][A-Za-z0-9]+)*".r

  def squash(lot: String): String = lot.toUpperCase.filter(_.isLetterOrDigit)

  /** Without the difference between letters and the digits they are taken for. */
  def fold(lot: String): String = squash(lot).replace('O', '0').replace('I', '1')

/** The one place that decides whether a recall concerns an item. Pure. Every page that says "affected" uses
  * it.
  *
  * It errs towards "cannot tell": the NDCs and lots of a recall are read from free text and can be incomplete
  * (docs/results/R2.md), so the recall's own text is searched too, and nothing missing is taken to mean safe.
  */
object Impact:

  val AllLots = "This product is recalled, all lots."
  val LotListed = "This product is recalled and the recall names this lot."
  val LotNotListed = "This product is recalled, but this lot is not among the lots the recall names."
  val LotRange = "This product is recalled for a range of lots. Check this lot against the recall text."
  val NoLotGiven = "This product is recalled. Enter the lot to see whether yours is included."
  val LotNotOne =
    "This product is recalled. The lot as entered is not a single lot number, so it could not be ruled out. Check the package."
  val NoNameLot =
    "A recall that gives no NDC names this lot. The product's name is not known here: check whether it is this product."
  def lotLike(listed: String): String =
    s"This product is recalled. The lot as entered may be lot $listed, which the recall names. Check the package."
  val NoLotsRead =
    "This product is recalled, but no lot numbers could be read from the recall. Read its text."
  val LotUnsure =
    "This product is recalled and this lot could not be ruled out from the recall's text. Read its text."
  val NameAndLot = "The recall names this drug and this lot. It gives no NDC that can be compared."
  val NameOnly = "The recall names this drug but gives no readable NDC. Read its text."
  val NameLotOtherNdc = "The recall names this drug and this lot, but under a different NDC. Read its text."

  /** Lots shorter than this are too common in text to be looked for outside the list of lots read. */
  private val ShortestInText = LotCell.ShortestToken

  /** A lot that says nothing else about its product must be at least this long to be worth a look. */
  private val ShortestAlone = 5

  private def squash(lot: String): String = LotCell.squash(lot)

  private val Around = 80

  private def evidence(field: String, text: String, start: Int, end: Int): Evidence =
    val from = math.max(0, start - Around)
    val to = math.min(text.length, end + Around)
    Evidence(
      field,
      (if from > 0 then "…" else "") + text.substring(from, start),
      text.substring(start, end),
      text.substring(end, to) + (if to < text.length then "…" else "")
    )

  private val PatternsKept = 20000

  /** The patterns last used: building one takes longer than most searches with it. */
  private val patterns = new java.util.LinkedHashMap[String, Pattern](256, 0.75f, true):
    override def removeEldestEntry(eldest: java.util.Map.Entry[String, Pattern]): Boolean =
      size > PatternsKept

  private def pattern(expression: String): Pattern =
    patterns.synchronized(patterns.computeIfAbsent(expression, Pattern.compile(_)))

  private def find(field: String, text: Option[String], pattern: Pattern): Option[Evidence] =
    text.flatMap { t =>
      val m = pattern.matcher(t)
      Option.when(m.find())(evidence(field, t, m.start, m.end))
    }

  /** The lot as a whole word of the recall's texts. */
  private def lotInText(lot: String, notice: Notice): Option[Evidence] =
    Option
      .when(squash(lot).length >= ShortestInText && notice.holds(lot.trim))(
        pattern(s"(?i)(?<![A-Z0-9])${Pattern.quote(lot.trim)}(?![A-Z0-9])")
      )
      .flatMap(p =>
        find("code_info", notice.codeText, p).orElse(find("product_description", notice.productText, p))
      )

  /** True when a lot that was not found cannot be ruled out: it is so short that the reader may have missed
    * it (R2), or its letters and digits stand in the text written in another way.
    */
  private def unsure(lot: String, notice: Notice): Boolean =
    val wanted = LotCell.fold(lot)
    wanted.length < ShortestInText ||
    notice.folded.exists(_.contains(wanted))

  private def nameInText(name: String, notice: Notice): Option[Evidence] =
    Option
      .when(name.trim.length >= 3 && notice.holds(name.trim))(
        pattern(s"(?i)(?<![A-Z])${Pattern.quote(name.trim)}(?![A-Z])")
      )
      .flatMap(find("product_description", notice.productText, _))

  private def isNdc(code: NoticeCode): Boolean = code.kind.startsWith("ndc")

  /** The same product: the first nine digits, or the same ten digits written without dashes. */
  def sameProduct(ndc: String, code: NoticeCode): Boolean = code.kind match
    case "ndc11" | "ndc9" => code.code.take(9) == ndc.take(9)
    case "ndc10"          => Watch.tenDigitForms(ndc).contains(code.code)
    case _                => false

  /** A part of a cell that holds more than a lot, found as a word of the recall's texts. */
  private def partInText(cell: LotCell, notice: Notice): Option[String] =
    if cell.clean then None
    else
      cell.tokens.find(t =>
        t.length >= ShortestAlone && t.exists(_.isDigit) && !t.contains('/') && lotInText(t, notice).isDefined
      )

  /** What `notice` means for `item`; nothing when the two are unrelated. `codes` are this recall's codes. */
  def assess(item: Item, notice: Notice, codes: Seq[NoticeCode]): Option[Finding] =
    val lot = item.lot.map(_.trim).filter(_.nonEmpty)
    val cell = lot.map(LotCell(_))
    val lots = codes.filter(_.kind == "lot")
    // the whole cell first, then a lot that stands in it
    val listed =
      cell.flatMap(c => lots.find(l => squash(l.code) == c.squashed).orElse(lots.find(l => c.names(l.code))))
    val inText = lot.flatMap(lotInText(_, notice))
    val named = listed.isDefined || inText.isDefined
    lazy val like = cell
      .filterNot(_ => named)
      .flatMap(c => lots.find(l => c.resembles(l.code)).map(_.code).orElse(partInText(c, notice)))
    val byNdc = item.ndc.flatMap(n => codes.find(c => isNdc(c) && sameProduct(n, c)))
    def finding(answer: Answer, why: String, shown: Option[Evidence]) =
      Some(Finding(notice.recallNumber, answer, why, shown))

    byNdc match
      case Some(code) =>
        val ndcShown = Some(Evidence(code.field, "", code.found, ""))
        val lotShown = inText.orElse(listed.map(c => Evidence(c.field, "", c.found, ""))).orElse(ndcShown)
        if notice.allLots then finding(Answer.Affected, AllLots, ndcShown)
        else if named then finding(Answer.Affected, LotListed, lotShown)
        else if notice.lotRange then finding(Answer.CannotTell, LotRange, ndcShown)
        else if lots.isEmpty then finding(Answer.CannotTell, NoLotsRead, ndcShown)
        else if lot.isEmpty then finding(Answer.CannotTell, NoLotGiven, ndcShown)
        else if like.isDefined then finding(Answer.CannotTell, lotLike(like.get), ndcShown)
        else if lot.exists(unsure(_, notice)) then finding(Answer.CannotTell, LotUnsure, ndcShown)
        else if !cell.exists(_.clean) then finding(Answer.CannotTell, LotNotOne, ndcShown)
        else finding(Answer.NoMatch, LotNotListed, ndcShown)
      case None =>
        val byName = item.name.flatMap(nameInText(_, notice))
        val related = byName.isDefined || item.rxcui.exists(notice.rxcui.contains)
        val comparable = item.ndc.isDefined && codes.exists(isNdc)
        if !related then
          // with no name at all, the lot is the only thing left to compare with a recall that gives no NDC
          cell
            .filter(_ => item.name.isEmpty && codes.forall(!isNdc(_)))
            .flatMap(c =>
              lots
                .find(l => squash(l.code).length >= ShortestAlone && (c.names(l.code) || c.resembles(l.code)))
            )
            .flatMap(l => finding(Answer.CannotTell, NoNameLot, Some(Evidence(l.field, "", l.found, ""))))
        else if comparable then
          if named || like.isDefined then finding(Answer.CannotTell, NameLotOtherNdc, inText.orElse(byName))
          else None
        else if named && codes.forall(!isNdc(_)) then
          finding(Answer.Affected, NameAndLot, inText.orElse(byName))
        else finding(Answer.CannotTell, NameOnly, byName)

  /** Every finding for an item, the most serious first. */
  def all(item: Item, open: Seq[Notice], codes: Map[String, Seq[NoticeCode]]): List[Finding] =
    val classOf = open.map(n => n.recallNumber -> n.classification.length).toMap
    open
      .flatMap(n => assess(item, n, codes.getOrElse(n.recallNumber, Nil)))
      .sortBy(f => (f.answer.rank, classOf(f.recallNumber), f.recallNumber))
      .toList
