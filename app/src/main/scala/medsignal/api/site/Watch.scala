package medsignal.api.site

import java.time.LocalDate
import java.util.Locale
import java.util.regex.Pattern

import io.circe.Codec
import medsignal.api.impact.LotCell
import medsignal.api.purchases.SiteImpact

/** A published recall with its texts. */
final case class Notice(
    recallNumber: String,
    rxcui: Option[String],
    classification: String,
    status: String,
    reason: Option[String],
    productText: Option[String],
    codeText: Option[String],
    firm: Option[String],
    reportDate: LocalDate,
    sourceUrl: Option[String],
    ndcs: Int,
    lots: Int,
    allLots: Boolean,
    lotRange: Boolean
):
  private lazy val texts: List[String] = List(codeText, productText).flatten
  private lazy val upper: List[String] = texts.map(_.toUpperCase(Locale.ROOT))

  /** The texts as `LotCell.fold` writes them, kept because every purchase of the product asks for them. */
  lazy val folded: List[String] = texts.map(LotCell.fold)

  /** True when the words stand in a text in either case: cheap, and false for most, before a real search. */
  def holds(words: String): Boolean =
    val wanted = words.toUpperCase(Locale.ROOT)
    upper.exists(_.contains(wanted))

/** An NDC read from a recall. */
final case class NoticeCode(
    recallNumber: String,
    kind: String,
    code: String,
    field: String,
    found: String,
    foundAt: Int
)

/** The words of the recall that show why it is listed: `found` with what stands before and after it. */
final case class Quote(field: String, before: String, found: String, after: String) derives Codec.AsObject

/** An open recall of a drug on the site's formulary.
  *
  * @param drugs
  *   the formulary's names, or NDCs, that it was listed for
  * @param why
  *   how it was found, in words
  */
final case class WatchedRecall(
    drugs: List[String],
    why: String,
    recallNumber: String,
    classification: String,
    status: String,
    reason: Option[String],
    firm: Option[String],
    reportDate: LocalDate,
    sourceUrl: Option[String],
    quote: Option[Quote],
    productText: Option[String],
    codeText: Option[String]
) derives Codec.AsObject

/** Which recalls concern the drugs a site watches. Pure. It says nothing about what is on a shelf: the site
  * holds its stock, this does not.
  */
object Watch:

  val ByNdc = "the recall names an NDC of a product on your formulary"
  val ByName = "the drug's name is in the recall's product text"
  val ByRxcui = "the recall was matched to this drug"

  /** The 10-digit forms an 11-digit NDC may have been written in: one padding zero taken out of a segment. */
  def tenDigitForms(ndc: String): Set[String] =
    Set(0, 5, 9).filter(at => ndc.length == 11 && ndc.charAt(at) == '0').map(at => ndc.patch(at, "", 1))

  /** A code of the same product (the first nine digits), or the same 10 digits. */
  private def meets(ndc: String, code: NoticeCode): Boolean = code.kind match
    case "ndc11" | "ndc9" => code.code.take(9) == ndc.take(9)
    case "ndc10"          => tenDigitForms(ndc).contains(code.code)
    case _                => false

  private val Around = 80

  private def quote(field: String, text: String, start: Int, end: Int): Quote =
    val from = math.max(0, start - Around)
    val to = math.min(text.length, end + Around)
    Quote(
      field,
      (if from > 0 then "…" else "") + text.substring(from, start),
      text.substring(start, end),
      text.substring(end, to) + (if to < text.length then "…" else "")
    )

  /** The NDC in its field. The second code field is appended to the first in `codeText`, so a position that
    * no longer fits is looked up again.
    */
  private def ndcQuote(notice: Notice, code: NoticeCode): Quote =
    val text =
      (if code.field == "product_description" then notice.productText else notice.codeText).getOrElse("")
    val at =
      if text.startsWith(code.found, code.foundAt) then code.foundAt
      else text.indexOf(code.found)
    if at < 0 then Quote(code.field, "", code.found, "")
    else quote(code.field, text, at, at + code.found.length)

  /** The names a drug is looked for under: as written, and without its salt and dosage form, which recalls
    * write their own way (`HCl` for `Hydrochloride`).
    */
  def searched(name: String): List[String] =
    (name.trim :: SiteImpact.drugNames(name)).filter(_.length >= 3).distinctBy(_.toLowerCase)

  def word(name: String): Pattern =
    Pattern.compile(s"(?i)(?<![A-Z])(?:${searched(name).map(Pattern.quote).mkString("|")})(?![A-Z])")

  /** One drug of the formulary: its lines' name, rxcui and NDCs. */
  private final case class Drug(
      label: String,
      pattern: Option[Pattern],
      rxcui: Option[String],
      ndcs: List[String]
  )

  private def drugs(formulary: Seq[FormularyRow]): Seq[Drug] =
    formulary
      .groupBy(f => f.name.map(_.trim.toLowerCase).orElse(f.rxcui).orElse(f.ndc).getOrElse(""))
      .toSeq
      .sortBy(_._1)
      .map { (label, lines) =>
        val name = lines.flatMap(_.name).headOption.map(_.trim).filter(_.length >= 3)
        Drug(label, name.map(word), lines.flatMap(_.rxcui).headOption, lines.flatMap(_.ndc).distinct.toList)
      }

  /** The open recalls of the formulary's drugs, by class, then the newest.
    *
    * @param open
    *   the open recalls
    * @param codes
    *   the recall NDCs that may meet an NDC of the formulary
    */
  def recalls(
      formulary: Seq[FormularyRow],
      open: Seq[Notice],
      codes: Seq[NoticeCode]
  ): List[WatchedRecall] =
    val watched = drugs(formulary)
    val byRecall = codes.groupBy(_.recallNumber)
    open
      .flatMap { notice =>
        val product = notice.productText.getOrElse("")
        val hits: Seq[(String, String, Option[Quote])] = watched.flatMap { drug =>
          val ndc = byRecall
            .getOrElse(notice.recallNumber, Nil)
            .filter(c => drug.ndcs.exists(meets(_, c)))
            .minByOption(_.foundAt)
          lazy val named = drug.pattern.flatMap { p =>
            val m = p.matcher(product)
            Option.when(m.find())(quote("product_description", product, m.start, m.end))
          }
          ndc
            .map(c => (drug.label, ByNdc, Some(ndcQuote(notice, c))))
            .orElse(named.map(q => (drug.label, ByName, Some(q))))
            .orElse(Option.when(drug.rxcui.exists(notice.rxcui.contains))((drug.label, ByRxcui, None)))
        }
        // the strongest reason is shown, with every drug the recall was found for
        hits.minByOption(h => List(ByNdc, ByName, ByRxcui).indexOf(h._2)).map { (_, why, shown) =>
          WatchedRecall(
            hits.map(_._1).distinct.toList,
            why,
            notice.recallNumber,
            notice.classification,
            notice.status,
            notice.reason,
            notice.firm,
            notice.reportDate,
            notice.sourceUrl,
            shown,
            notice.productText,
            notice.codeText
          )
        }
      }
      .sortBy(r => (r.classification.length, -r.reportDate.toEpochDay, r.recallNumber))
      .toList
