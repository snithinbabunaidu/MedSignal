package medsignal.api.scan

import java.time.{LocalDate, YearMonth}

import scala.util.Try

/** What a scanned or typed code says. `ndcs` are the 11-digit NDCs the code can stand for: a barcode holds
  * ten digits without the segment breaks, so there can be three, and all of them are to be checked.
  *
  * @param lots
  *   the lot read, or every lot the code may hold when `lotCertain` is false
  */
final case class Scan(
    ndcs: List[String],
    gtin: Option[String],
    lots: List[String],
    lotCertain: Boolean,
    expiry: Option[LocalDate],
    serial: Option[String],
    notes: List[String]
)

/** Why a code could not be used, and what to try. `lot` and `expiry` are what could still be read. */
final case class Unreadable(
    error: String,
    hint: String,
    lot: Option[String] = None,
    expiry: Option[LocalDate] = None
)

/** Reads GS1 element strings (DataMatrix, GS1-128), UPC-A, EAN-13, GTIN-14 and typed NDCs. Pure. */
object Barcode:

  val Separator: Char = 29.toChar

  val TypeNdc =
    "Scan again, or type the NDC printed on the label (for example 0409-1234-01). You can also enter the drug name and the lot."

  private val NotReadable = "This is not a barcode or NDC that can be read."
  private val BadCheckDigit =
    "The check digit does not match: the code was misread or mistyped."
  private val NotUsDrug = "This barcode is not a US drug code, so it holds no NDC."

  val PartUnread =
    "Part of the barcode could not be read. Compare the lot and expiry with the package and type the lot."

  private val Gs1Prefixes = List("]d2", "]C1", "]Q3", "]e0")
  private val PlainPrefixes = List("]d1", "]C0", "]E0", "]E4", "]Q1")

  /** How scanners that cannot type the separator often write it. None of these can be part of a value. */
  private val SeparatorTokens =
    List("<GS>", "<gs>", "{GS}", "^]", "␝", "␞", "\u001e", "\t", "|", "~")

  // ---------- GS1 application identifiers ----------

  private enum Size:
    case Fixed(length: Int)
    case UpTo(max: Int)
  import Size.*

  /** The application identifier at the start of `s`, with the size of its value. */
  private def identifier(s: String): Option[(String, Size)] =
    val two = s.take(2)
    def ai(length: Int, size: Size) =
      Option.when(s.length >= length && s.take(length).forall(_.isDigit))((s.take(length), size))
    two match
      case "00"                                                                => ai(2, Fixed(18))
      case "01" | "02" | "03"                                                  => ai(2, Fixed(14))
      case "04"                                                                => ai(2, Fixed(16))
      case "11" | "12" | "13" | "15" | "16" | "17" | "18" | "19"               => ai(2, Fixed(6))
      case "20"                                                                => ai(2, Fixed(2))
      case "10" | "21" | "22"                                                  => ai(2, UpTo(20))
      case "23" | "24" | "25"                                                  => ai(3, UpTo(30))
      case "30" | "37"                                                         => ai(2, UpTo(8))
      case "31" | "32" | "33" | "34" | "35" | "36"                             => ai(4, Fixed(6))
      case "39" | "43"                                                         => ai(4, UpTo(35))
      case "40" | "42"                                                         => ai(3, UpTo(30))
      case "41"                                                                => ai(3, Fixed(13))
      case "70" | "72" | "80" | "81" | "82"                                    => ai(4, UpTo(90))
      case "71"                                                                => ai(3, UpTo(20))
      case "90" | "91" | "92" | "93" | "94" | "95" | "96" | "97" | "98" | "99" => ai(2, UpTo(90))
      case _                                                                   => None

  /** YYMMDD; day 00 means the end of the month. */
  def date(yymmdd: String): Option[LocalDate] =
    Option
      .when(yymmdd.length == 6 && yymmdd.forall(_.isDigit))(yymmdd)
      .flatMap { text =>
        val year = 2000 + text.take(2).toInt
        val month = text.slice(2, 4).toInt
        val day = text.drop(4).toInt
        Try {
          if day == 0 then YearMonth.of(year, month).atEndOfMonth()
          else LocalDate.of(year, month, day)
        }.toOption
      }

  private type Elements = Map[String, String]

  /** The elements read, and whether the whole string was understood. */
  private final case class Reading(elements: List[Elements], complete: Boolean)

  private def fixedValueFits(ai: String, value: String): Boolean = ai match
    case "01"        => value.forall(_.isDigit)
    case "11" | "17" => date(value).isDefined
    case _           => true

  /** With separators: one reading. */
  private def separated(s: String): Reading =
    def go(rest: String, read: Elements): (Elements, Boolean) =
      val text = rest.dropWhile(_ == Separator)
      if text.isEmpty then (read, true)
      else
        identifier(text) match
          case None             => (read, false)
          case Some((ai, size)) =>
            val after = text.drop(ai.length)
            size match
              case Fixed(n) =>
                val value = after.take(n)
                if value.length < n || !fixedValueFits(ai, value) then (read, false)
                else go(after.drop(n), read.updated(ai, value))
              case UpTo(max) =>
                val value = after.takeWhile(_ != Separator)
                if value.isEmpty || value.length > max then (read, false)
                else go(after.drop(value.length), read.updated(ai, value))
    val (read, complete) = go(s, Map.empty)
    Reading(List(read), complete)

  /** Where a dropped separator may have stood: before a date, a lot or a serial number. */
  private def startsElement(s: String, read: Set[String]): Boolean =
    val ai = s.take(2)
    !read(ai) && (ai match
      case "11" | "17" => date(s.slice(2, 8)).isDefined
      case "10" | "21" => s.length > 2
      case _           => false)

  /** Without separators a value of variable length has no end, so every way of splitting is tried. */
  private def unseparated(s: String): Reading =
    def go(text: String, used: Set[String]): List[Elements] =
      if text.isEmpty then List(Map.empty)
      else
        identifier(text).filterNot((ai, _) => used(ai)) match
          case None             => Nil
          case Some((ai, size)) =>
            val after = text.drop(ai.length)
            size match
              case Fixed(n) =>
                val value = after.take(n)
                if value.length < n || !fixedValueFits(ai, value) then Nil
                else go(after.drop(n), used + ai).map(_.updated(ai, value))
              case UpTo(max) =>
                val whole =
                  Option.when(after.nonEmpty && after.length <= max)(Map(ai -> after)).toList
                val splits = (1 to math.min(max, after.length - 1)).toList
                  .filter(i => startsElement(after.drop(i), used + ai))
                  .flatMap(i => go(after.drop(i), used + ai).map(_.updated(ai, after.take(i))))
                whole ++ splits
    val readings = go(s, Set.empty)
    if readings.nonEmpty then Reading(readings, true)
    else separated(s)

  // ---------- NDC and GTIN ----------

  private def checkDigitHolds(digits: String): Boolean =
    val sum = digits.init.reverse.zipWithIndex
      .map((c, i) => c.asDigit * (if i % 2 == 0 then 3 else 1))
      .sum
    (10 - sum % 10) % 10 == digits.last.asDigit

  /** The 11-digit NDCs ten digits can stand for: 4-4-2, 5-3-2 and 5-4-1. */
  def elevenDigitForms(ten: String): List[String] =
    List(0, 5, 9).map(at => ten.patch(at, "0", 0)).distinct

  /** The NDC forms inside a 12, 13 or 14 digit barcode number. */
  private def fromGtin(digits: String): Either[String, List[String]] =
    if !checkDigitHolds(digits) then Left(BadCheckDigit)
    else
      val gtin14 = "0" * (14 - digits.length) + digits
      if gtin14.slice(1, 3) != "03" then Left(NotUsDrug)
      else Right(elevenDigitForms(gtin14.slice(3, 13)))

  private val Dashed = "(\\d{4,5})-(\\d{3,4})-(\\d{1,2})".r

  private def dashed(text: String): Option[String] = text match
    case Dashed(a, b, c) =>
      (a.length, b.length, c.length) match
        case (4, 4, 2) => Some("0" + a + b + c)
        case (5, 3, 2) => Some(a + "0" + b + c)
        case (5, 4, 1) => Some(a + b + "0" + c)
        case (5, 4, 2) => Some(a + b + c)
        case _         => None
    case _ => None

  /** An 11-digit NDC written 5-4-2. */
  def hyphenated(ndc11: String): String =
    s"${ndc11.take(5)}-${ndc11.slice(5, 9)}-${ndc11.drop(9)}"

  private def unreadable(error: String): Unreadable = Unreadable(error, TypeNdc)

  private def plain(ndcs: List[String], gtin: Option[String]): Scan =
    Scan(ndcs, gtin, Nil, true, None, None, Nil)

  private def number(text: String): Either[Unreadable, Scan] =
    val compact = text.replaceFirst("(?i)^NDC\\s*:?\\s*", "")
    dashed(compact.replace(" ", "")) match
      case Some(ndc) => Right(plain(List(ndc), None))
      case None      =>
        val digits = compact.replace(" ", "")
        if digits.isEmpty || !digits.forall(c => c >= '0' && c <= '9') then Left(unreadable(NotReadable))
        else
          digits.length match
            case 10           => Right(plain(elevenDigitForms(digits), None))
            case 11           => Right(plain(List(digits), None))
            case 12 | 13 | 14 => fromGtin(digits).map(plain(_, Some(digits))).left.map(unreadable)
            case n            =>
              Left(unreadable(s"A code of $n digits is not an NDC or a drug barcode."))

  // ---------- GS1 element strings ----------

  private val Bracket = "\\((\\d{2,4})\\)".r

  /** The printed form, "(01)...(17)...(10)...". */
  private def bracketed(text: String): Reading =
    val marks = Bracket.findAllMatchIn(text).toList
    val elements = marks.zip(marks.drop(1).map(_.start) :+ text.length).map { (mark, end) =>
      mark.group(1) -> text.substring(mark.end, end).filter(_ != Separator).trim
    }
    val fits = elements.forall { (ai, value) =>
      identifier(ai + "0000").exists { (known, size) =>
        known == ai && (size match
          case Fixed(n)  => value.length == n && fixedValueFits(ai, value)
          case UpTo(max) => value.nonEmpty && value.length <= max)
      }
    }
    val good = elements.filter((ai, value) => value.nonEmpty && (ai != "17" || date(value).isDefined))
    Reading(List(good.toMap), fits && marks.headOption.exists(_.start == 0))

  private def gs1(reading: Reading): Either[Unreadable, Scan] =
    val all = reading.elements
    def agreed(ai: String): Option[String] =
      all.map(_.get(ai)).distinct match
        case List(one) => one
        case _         => None
    val lotOptions = all.map(_.get("10")).distinct
    val lotCertain = lotOptions.sizeIs <= 1 && (reading.complete || lotOptions.flatten.nonEmpty)
    val lots = lotOptions.flatten
    val lot = Option.when(lotCertain)(lots.headOption).flatten
    val expiry = agreed("17").flatMap(date)
    val notes = if reading.complete then Nil else List(PartUnread)
    agreed("01") match
      case Some(gtin) if gtin.length == 14 && gtin.forall(_.isDigit) =>
        fromGtin(gtin)
          .map(ndcs => Scan(ndcs, Some(gtin), lots, lotCertain, expiry, agreed("21"), notes))
          .left
          .map(error => Unreadable(error, TypeNdc, lot, expiry))
      case _ =>
        Left(
          if lot.isDefined || expiry.isDefined then
            Unreadable(
              "This barcode holds no product code, only the lot or expiry.",
              "Scan the product barcode too, or type the NDC printed on the label.",
              lot,
              expiry
            )
          else unreadable(NotReadable)
        )

  /** Reads what a scanner typed, a camera decoded or a person typed. */
  def read(raw: String): Either[Unreadable, Scan] =
    val tokens = SeparatorTokens.foldLeft(raw)((text, token) => text.replace(token, Separator.toString))
    val trimmed = tokens
      .dropWhile(c => c == ' ' || c == '\r' || c == '\n')
      .reverse
      .dropWhile(c => c == ' ' || c == '\r' || c == '\n')
      .reverse
    val gs1Prefix = Gs1Prefixes.find(trimmed.startsWith)
    val body = gs1Prefix
      .orElse(PlainPrefixes.find(trimmed.startsWith))
      .fold(trimmed)(p => trimmed.drop(p.length))
    val text = body.dropWhile(_ == Separator).reverse.dropWhile(_ == Separator).reverse.trim
    val marked = gs1Prefix.isDefined || body.startsWith(Separator.toString) || text.contains(Separator)
    val digitsOnly = text.nonEmpty && text.forall(_.isDigit)
    if text.isEmpty then Left(Unreadable("Nothing was entered.", "Scan a package or type its NDC."))
    else if text.startsWith("(") then gs1(bracketed(text))
    else if digitsOnly && text.length <= 14 then number(text)
    else if text.contains(Separator) then gs1(separated(text))
    else if marked || text.matches("01\\d{14}.*") || text.matches("17\\d{6}10.+") then gs1(unseparated(text))
    else number(text)
