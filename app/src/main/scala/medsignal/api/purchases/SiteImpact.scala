package medsignal.api.purchases

import java.time.{LocalDate, ZoneOffset}

import cats.data.NonEmptyList
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import io.circe.Codec
import medsignal.api.Database
import medsignal.api.impact.{Answer, Evidence, Finding, Impact, Item, LotCell}
import medsignal.api.site.{FormularyRow, Notice, NoticeCode, Quote, Watch, WatchedRecall}

/** One thing of the site that a recall was found for: a purchase, or a line of the formulary. */
final case class SiteItem(
    source: String, // purchase, formulary
    label: String,
    ndc: Option[String],
    lot: Option[String],
    purchasedOn: Option[LocalDate],
    supplier: Option[String],
    answer: Answer,
    why: String
) derives Codec.AsObject

/** An open recall that may concern the site. `answer` is the most serious of its items' answers. */
final case class SiteRecall(
    recallNumber: String,
    classification: String,
    status: String,
    firm: Option[String],
    reason: Option[String],
    productText: Option[String],
    reportDate: LocalDate,
    sourceUrl: Option[String],
    answer: Answer,
    why: String,
    evidence: Option[Evidence],
    items: List[SiteItem]
) derives Codec.AsObject

/** A recall of the list. `notBought`: it is on the formulary only, its NDCs can be compared, and no recent
  * purchase matches one. Such a recall ranks below the others with the same answer.
  */
final case class Concern(recall: SiteRecall, notBought: Boolean)

/** Purchases that are alike for a recall: the same NDC, name, lot and supplier. */
final case class Bought(
    ndc: Option[String],
    name: Option[String],
    lot: Option[String],
    supplier: Option[String],
    latest: Option[LocalDate],
    lines: Int,
    quantity: Option[BigDecimal]
)

/** What the site is known to have. `loaded` is true once any purchase is stored; `old` counts the lines dated
  * before the cutoff by the first nine digits of their NDC. `directory` holds, by the same nine digits, the
  * names the NDC directory gives for purchases that have no description.
  */
final case class Site(
    bought: Vector[Bought],
    formulary: Vector[FormularyRow],
    loaded: Boolean,
    old: Map[String, Int],
    cutoff: LocalDate,
    directory: Map[String, List[String]]
)

/** Which recalls a recall-by-recall look has to be taken at. */
enum Narrow:
  case Yes, No

/** The open recalls that concern this site: its purchases (by `Impact`) and its formulary (by `Watch`). Every
  * page, alert and report that needs them asks here.
  */
object SiteImpact:

  val open: ConnectionIO[List[SiteRecall]] =
    doobie.FC.delay(LocalDate.now(ZoneOffset.UTC)).flatMap(concerns(_)).map(_.map(_.recall))

  /** `Narrow.No` looks at every open recall and every code: it is there so that tests and measurements can
    * show that narrowing loses nothing.
    */
  def concerns(
      today: LocalDate,
      months: Int = PurchaseStore.months,
      narrow: Narrow = Narrow.Yes
  ): ConnectionIO[List[Concern]] =
    Database.tablesExist("recall_notice", "recall_code").flatMap {
      case false => List.empty[Concern].pure[ConnectionIO]
      case true  =>
        for
          site <- load(today.minusMonths(months))
          result <-
            if site.bought.isEmpty && site.formulary.isEmpty then List.empty[Concern].pure[ConnectionIO]
            else look(site, narrow)
        yield result
    }

  private def load(cutoff: LocalDate): ConnectionIO[Site] =
    Database.tablesExist("purchase").flatMap { purchases =>
      Database.tablesExist("site_formulary").flatMap { listed =>
        val bought =
          if !purchases then Vector.empty[Bought].pure[ConnectionIO]
          else
            sql"""SELECT ndc, name, lot, supplier, MAX(purchased_on), COUNT(*), SUM(quantity) FROM purchase
                  WHERE purchased_on IS NULL OR purchased_on >= $cutoff
                  GROUP BY ndc, name, lot, supplier ORDER BY ndc, name, lot, supplier"""
              .query[Bought]
              .to[Vector]
        val old =
          if !purchases then Map.empty[String, Int].pure[ConnectionIO]
          else
            sql"""SELECT SUBSTRING(ndc, 1, 9), COUNT(*) FROM purchase
                  WHERE purchased_on < $cutoff AND ndc IS NOT NULL GROUP BY SUBSTRING(ndc, 1, 9)"""
              .query[(String, Int)]
              .to[List]
              .map(_.toMap)
        val loaded =
          if !purchases then false.pure[ConnectionIO]
          else sql"SELECT COUNT(*) FROM purchase".query[Long].unique.map(_ > 0)
        val formulary =
          if !listed then Vector.empty[FormularyRow].pure[ConnectionIO]
          else
            sql"SELECT line_no, name, ndc, rxcui FROM site_formulary ORDER BY line_no"
              .query[FormularyRow]
              .to[Vector]
        for
          lines <- bought
          drugs <- formulary
          any <- loaded
          older <- old
          names <- directory(lines.filter(_.name.isEmpty).flatMap(_.ndc).map(_.take(9)).distinct.toList)
        yield Site(lines, drugs, any, older, cutoff, names)
      }
    }

  /** The brand and generic names the NDC directory holds here for these products. Nothing is asked of
    * openFDA.
    */
  private def directory(products: List[String]): ConnectionIO[Map[String, List[String]]] =
    Database.tablesExist("ndc_product").flatMap {
      case false => Map.empty[String, List[String]].pure[ConnectionIO]
      case true  =>
        products
          .grouped(1000)
          .toList
          .flatTraverse(
            NonEmptyList
              .fromList(_)
              .fold(List.empty[(String, Option[String], Option[String])].pure[ConnectionIO]) { some =>
                (fr"SELECT ndc9, brand_name, generic_name FROM ndc_product WHERE found AND" ++
                  Fragments.in(fr"ndc9", some)).query[(String, Option[String], Option[String])].to[List]
              }
          )
          .map(_.map((ndc, brand, generic) => ndc -> (brand.toList ++ generic).flatMap(Watch.searched)).toMap)
    }

  private val Notices =
    fr"""SELECT recall_number, rxcui, classification, status, reason, product_text, code_text, firm,
         report_date, source_url, ndcs, lots, all_lots, lot_range FROM recall_notice
         WHERE LOWER(status) NOT IN ('completed', 'terminated')"""

  private val Codes = fr"SELECT recall_number, kind, code, field, found, found_at FROM recall_code"

  private def inBatches(values: Iterable[String])(
      where: NonEmptyList[String] => Fragment
  ): ConnectionIO[List[NoticeCode]] =
    values.toList.distinct
      .grouped(1000)
      .toList
      .flatTraverse(NonEmptyList.fromList(_).fold(List.empty[NoticeCode].pure[ConnectionIO]) { some =>
        (Codes ++ where(some)).query[NoticeCode].to[List]
      })

  /** The recall NDCs that can meet one of these 11-digit NDCs. */
  private def ndcCodes(ndcs: List[String]): ConnectionIO[List[NoticeCode]] =
    (
      inBatches(ndcs.map(_.take(9)))(p => fr"WHERE" ++ Fragments.in(fr"product", p)),
      inBatches(ndcs.flatMap(Watch.tenDigitForms))(t =>
        fr"WHERE kind = 'ndc10' AND" ++ Fragments.in(fr"code", t)
      )
    ).mapN(_ ++ _)

  private def recallCodes(numbers: Iterable[String]): ConnectionIO[List[NoticeCode]] =
    inBatches(numbers)(n => fr"WHERE" ++ Fragments.in(fr"recall_number", n))

  private def words(text: String): Set[String] = text.split("\\s+").toSet

  /** Dosage forms and salts: what may be left off the end of a drug's name. */
  private val Trailing = words(
    "tab tabs tablet tablets cap caps capsule capsules inj injection injectable sol soln solution susp " +
      "suspension emulsion cream crm oint ointment gel lotion patch spray drops syrup elixir liquid powder " +
      "vial vials syringe pen kit bag ampule ampul prefilled film coated chewable oral ophthalmic topical " +
      "nasal otic inhalation extended delayed release er dr xr sr ec odt ud iv im pf sdv mdv for " +
      "hcl hydrochloride hbr hydrobromide sodium sod disodium potassium calcium sulfate sulf bisulfate " +
      "phosphate phos acetate tartrate bitartrate succinate mesylate maleate citrate besylate fumarate " +
      "gluconate carbonate nitrate lactate propionate dipropionate valerate pamoate benzoate tromethamine " +
      "monohydrate dihydrate trihydrate anhydrous usp"
  )

  /** Words that name no drug by themselves: a name made only of these and salts is left as it is. */
  private val Bare = words(
    "sodium potassium calcium magnesium zinc ammonium lithium aluminum ferrous ferric iron water sterile " +
      "bacteriostatic lactated normal"
  )

  /** Brackets that hold no drug's name. */
  private val NotAName =
    words("preservative free latex sterile pack single multi multiple dose use human only as with without")

  private def letters(word: String): String = word.toLowerCase.filter(_.isLetter)

  /** The words before the first figure, without the salts and dosage forms at their end. */
  private def base(text: String): String =
    def names(left: List[String]) = left.exists { w =>
      val l = letters(w)
      l.nonEmpty && !Bare(l)
    }
    // from the end; `Sodium chloride` and `Magnesium sulfate` stop before they become a bare cation
    @annotation.tailrec
    def shorten(reversed: List[String]): List[String] = reversed match
      case last :: rest if letters(last).isEmpty || (Trailing(letters(last)) && names(rest)) => shorten(rest)
      case _                                                                                 => reversed
    val before = text.trim.split("\\s+").toList.takeWhile(w => !w.exists(_.isDigit))
    shorten(before.reverse).reverse.mkString(" ").replaceAll("[^A-Za-z)]+$", "")

  private val Bracketed = "([^(\\d]*)\\(([^()\\d]*)\\).*".r

  /** The names under which a recall may write what an invoice describes as `ATORVASTATIN CALCIUM TAB 10MG
    * 90`: recall texts write salts and forms their own way. A description such as `PROTONIX (pantoprazole
    * sodium)` gives the brand and the generic. The description is kept whole when too little would be left.
    */
  def drugNames(description: String): List[String] =
    val found = description.trim match
      case Bracketed(brand, generic) =>
        val inside = Option.when(!generic.split("[^A-Za-z]+").exists(w => NotAName(w.toLowerCase)))(generic)
        brand :: inside.toList
      case whole => List(whole)
    val names = found.map(base).filter(_.length >= 5).distinct
    if names.isEmpty then List(description.trim) else names

  private val LetterRun = "[a-z]+".r

  /** Finds which of many names stand in a text, without trying each. A name can only stand there as a whole
    * word when its first run of letters is one of the text's runs.
    */
  private final class Names(names: Iterable[String]):
    private val wanted = names.map(_.toLowerCase).filter(_.length >= 3).toSet
    private val (byWord, rest) = wanted.partition(n => n.head >= 'a' && n.head <= 'z')
    private val index = byWord.groupBy(n => LetterRun.findPrefixOf(n).getOrElse(""))

    def in(text: String): Set[String] =
      val lower = text.toLowerCase
      val words = LetterRun.findAllIn(lower).toSet
      (words.iterator.flatMap(w => index.getOrElse(w, Set.empty[String])) ++ rest.iterator)
        .filter(lower.contains)
        .toSet

  private def look(site: Site, narrow: Narrow): ConnectionIO[List[Concern]] =
    // one item for each name the description may be known by; without a description, one with no name
    val items = site.bought.map { b =>
      // without a description the directory's names are tried, and the line with no name at all
      val names = b.name.fold(
        Option
          .empty[String] :: b.ndc.toList.flatMap(n => site.directory.getOrElse(n.take(9), Nil)).map(Some(_))
      )(drugNames(_).map(Some(_)))
      b -> names.map(Item(b.ndc, b.lot, _))
    }
    val ndcs = (items.flatMap(_._1.ndc) ++ site.formulary.flatMap(_.ndc)).distinct.toList
    for
      open <- Notices.query[Notice].to[List]
      hits <- ndcCodes(ndcs)
      // recalls without an NDC, whose lots are all that a line without a description can be compared with
      alone <-
        if items.exists((b, _) => b.name.isEmpty && b.lot.isDefined) then
          recallCodes(open.filter(_.ndcs == 0).map(_.recallNumber))
        else List.empty[NoticeCode].pure[ConnectionIO]
      byLot = lotHits(items, alone)
      candidates = narrow match
        case Narrow.No  => open
        case Narrow.Yes =>
          val byNdc = hits.map(_.recallNumber).toSet
          val names = new Names(
            items.flatMap(_._2.flatMap(_.name)) ++ site.formulary.flatMap(
              _.name.toList.flatMap(Watch.searched)
            )
          )
          val rxcuis = site.formulary.flatMap(_.rxcui).toSet
          open.filter(n =>
            byNdc(n.recallNumber) || byLot.contains(n.recallNumber) || n.rxcui.exists(rxcuis) ||
              n.productText.exists(names.in(_).nonEmpty)
          )
      codes <- recallCodes(candidates.map(_.recallNumber))
    yield judge(site, items, candidates, codes, byLot, narrow)

  /** Which lines without a description hold a lot that these recalls name, by recall. Every lot `Impact`
    * could take a cell for is a part of the folded cell, so the parts are looked up.
    */
  private def lotHits(
      items: Vector[(Bought, List[Item])],
      codes: List[NoticeCode]
  ): Map[String, Vector[Int]] =
    val recalls = codes
      .filter(_.kind == "lot")
      .groupMap(c => LotCell.fold(c.code))(_.recallNumber)
    items.zipWithIndex
      .flatMap { case ((b, _), i) =>
        val cell = b.lot.filter(_ => b.name.isEmpty).map(LotCell(_))
        val parts = cell.fold(Set.empty[String]) { c =>
          val text = c.folded
          (for
            from <- 0 to text.length - LotCell.ShortestToken
            to <- from + LotCell.ShortestToken to text.length
          yield text.substring(from, to)).toSet
        }
        parts.toList.flatMap(recalls.getOrElse(_, Nil)).distinct.map(_ -> i)
      }
      .groupMap(_._1)(_._2)

  private def judge(
      site: Site,
      items: Vector[(Bought, List[Item])],
      notices: List[Notice],
      codes: List[NoticeCode],
      byLot: Map[String, Vector[Int]],
      narrow: Narrow
  ): List[Concern] =
    val byRecall = codes.groupBy(_.recallNumber)
    val indexed = items.zipWithIndex
    val byProduct =
      indexed.flatMap((p, i) => p._1.ndc.map(_.take(9) -> i)).groupMap(_._1)(_._2)
    val byTen =
      indexed.flatMap((p, i) => p._1.ndc.toList.flatMap(Watch.tenDigitForms).map(_ -> i)).groupMap(_._1)(_._2)
    val byName =
      indexed.flatMap((p, i) => p._2.flatMap(_.name).map(_.toLowerCase -> i)).groupMap(_._1)(_._2)
    val names = new Names(byName.keys)
    val lines = site.formulary.groupBy(label)
    val watched = watch(site, lines, notices, byRecall, narrow)

    notices
      .flatMap { notice =>
        val own = byRecall.getOrElse(notice.recallNumber, Nil)
        val near: Iterable[Int] =
          val ndcHit = own.flatMap(c =>
            c.kind match
              case "ndc11" | "ndc9" => byProduct.getOrElse(c.code.take(9), Vector.empty)
              case "ndc10"          => byTen.getOrElse(c.code, Vector.empty)
              case _                => Vector.empty
          )
          val nameHit =
            notice.productText.toList.flatMap(names.in).flatMap(n => byName.getOrElse(n, Vector.empty))
          (ndcHit ++ nameHit ++ byLot.getOrElse(notice.recallNumber, Vector.empty)).distinct.sorted
        val codesFor: Option[String] => List[NoticeCode] = narrow match
          case Narrow.No  => _ => own
          case Narrow.Yes => lotsThatCount(own)
        val found = near.toList.flatMap { i =>
          val (bought, variants) = items(i)
          variants
            .flatMap(item => Impact.assess(item, notice, codesFor(item.lot)))
            .minByOption(_.answer.rank)
            .map(bought -> _)
        }
        concern(site, lines, notice, own, found, watched.get(notice.recallNumber))
      }
      .sortBy(c =>
        (
          c.recall.answer.rank,
          c.notBought,
          c.recall.classification.length,
          -c.recall.reportDate.toEpochDay,
          c.recall.recallNumber
        )
      )

  /** What `Watch` groups the formulary's lines by. */
  private def label(f: FormularyRow): Option[String] =
    f.name.map(_.trim.toLowerCase).orElse(f.rxcui).orElse(f.ndc)

  /** What `Watch` says of each recall. Asked for all recalls at once it tries every drug on every one, so
    * each recall is asked about with the lines of the drugs that can be found in it: whole drugs, so that the
    * answer is the same. `Watch` reads no lots.
    */
  private def watch(
      site: Site,
      lines: Map[Option[String], Vector[FormularyRow]],
      notices: List[Notice],
      codes: Map[String, List[NoticeCode]],
      narrow: Narrow
  ): Map[String, WatchedRecall] =
    val found = narrow match
      case Narrow.No  => Watch.recalls(site.formulary, notices, codes.values.flatten.toSeq)
      case Narrow.Yes =>
        def index(keys: FormularyRow => Iterable[String]) =
          site.formulary.flatMap(f => keys(f).map(_ -> label(f))).groupMap(_._1)(_._2)
        val byProduct = index(_.ndc.map(_.take(9)))
        val byTen = index(_.ndc.toList.flatMap(Watch.tenDigitForms))
        val byName = index(_.name.toList.flatMap(Watch.searched).map(_.toLowerCase))
        val byRxcui = index(_.rxcui)
        val names = new Names(byName.keys)
        notices.flatMap { notice =>
          val own = codes.getOrElse(notice.recallNumber, Nil).filter(_.kind != "lot")
          val drugs = (own.flatMap(c =>
            c.kind match
              case "ndc11" | "ndc9" => byProduct.getOrElse(c.code.take(9), Vector.empty)
              case "ndc10"          => byTen.getOrElse(c.code, Vector.empty)
              case _                => Vector.empty
          ) ++ notice.productText.toList.flatMap(names.in).flatMap(byName.getOrElse(_, Vector.empty)) ++
            notice.rxcui.toList.flatMap(byRxcui.getOrElse(_, Vector.empty))).distinct
          if drugs.isEmpty then Nil
          else Watch.recalls(drugs.flatMap(lines.getOrElse(_, Vector.empty)), Seq(notice), own)
        }
    found.map(w => w.recallNumber -> w).toMap

  /** A recall can name thousands of lots, and `Impact` reads them all for each item. Of the lots it only asks
    * whether there are any, and which ones the item's cell holds or resembles: those, or else any other, are
    * enough.
    */
  private def lotsThatCount(codes: List[NoticeCode]): Option[String] => List[NoticeCode] =
    val (lots, others) = codes.partition(_.kind == "lot")
    lazy val keyed = lots.map(c => (LotCell.squash(c.code), c))
    lazy val byLot = keyed.reverse.toMap
    lazy val forms = keyed.map((squashed, c) => (squashed, LotCell.fold(c.code), c))
    lot =>
      val own = lot.map(LotCell(_)).toList.flatMap { cell =>
        // a clean lot that is listed as it stands needs no other
        byLot.get(cell.squashed).filter(_ => cell.clean).map(List(_)).getOrElse {
          forms.collect {
            case (squashed, folded, c) if cell.namesSquashed(squashed) || cell.resemblesFolded(folded) => c
          }
        }
      }
      others ++ (if own.nonEmpty then own else lots.headOption.toList)

  private def dashed(ndc: String): String = s"${ndc.take(5)}-${ndc.slice(5, 9)}-${ndc.drop(9)}"

  private def purchaseItem(b: Bought, f: Finding): SiteItem =
    val what = b.name.orElse(b.ndc.map(n => s"NDC ${dashed(n)}")).getOrElse("Unnamed item")
    val count = s"${b.lines} purchase line${if b.lines == 1 then "" else "s"}"
    val units = b.quantity.fold("")(q => s", quantity ${q.bigDecimal.stripTrailingZeros.toPlainString}")
    SiteItem("purchase", s"$what ($count$units)", b.ndc, b.lot, b.latest, b.supplier, f.answer, f.why)

  /** The words around what was found, when `Impact` gave only the words themselves. */
  private def widened(e: Evidence, notice: Notice): Evidence =
    val text =
      if e.field == "product_description" then notice.productText else notice.codeText
    text.filter(_ => e.before.isEmpty && e.after.isEmpty).fold(e) { t =>
      val at = t.indexOf(e.found)
      if at < 0 then e
      else
        val from = math.max(0, at - 80)
        val to = math.min(t.length, at + e.found.length + 80)
        Evidence(
          e.field,
          (if from > 0 then "…" else "") + t.substring(from, at),
          e.found,
          t.substring(at + e.found.length, to) + (if to < t.length then "…" else "")
        )
    }

  private def sentence(text: String): String = text.take(1).toUpperCase + text.drop(1) + "."

  /** True when a description, or the directory's name, of one of these purchases holds one of the names. */
  private def boughtByName(site: Site, names: Iterable[String], bought: List[Bought]): Boolean =
    val wanted = names.flatMap(Watch.searched).map(Watch.word)
    bought.exists { b =>
      val said = b.name.toList ++ b.ndc.toList.flatMap(n => site.directory.getOrElse(n.take(9), Nil))
      wanted.exists(p => said.exists(p.matcher(_).find()))
    }

  private def concern(
      site: Site,
      lines: Map[Option[String], Vector[FormularyRow]],
      notice: Notice,
      codes: List[NoticeCode],
      found: List[(Bought, Finding)],
      watched: Option[WatchedRecall]
  ): Option[Concern] =
    val purchases = found.sortBy((b, f) => (f.answer.rank, -b.latest.fold(Long.MaxValue / 2)(_.toEpochDay)))
    val bought = purchases.map((b, f) => purchaseItem(b, f))
    val fromPurchases = Option.when(found.nonEmpty)(Answer.worst(found.map(_._2.answer)))
    val comparable = codes.exists(_.kind.startsWith("ndc"))
    val notBought = found.isEmpty && watched.isDefined && site.loaded && comparable

    val unbought = watched.map { w =>
      val old = codes
        .filter(c => c.kind == "ndc11" || c.kind == "ndc9")
        .map(_.code.take(9))
        .distinct
        .flatMap(site.old.get)
        .sum
      val rest =
        if !site.loaded then "No purchase history is loaded, so it cannot be told whether you have it."
        else if !comparable then
          "The recall gives no NDC to compare, and no recent purchase names it. Read its text."
        else
          s"No matching purchase was found in your purchase files since ${site.cutoff}." +
            (if old == 0 then ""
             else
               s" $old older purchase line${
                   if old == 1 then "" else "s"
                 } of it are on file: check for old stock.")
      s"On your formulary: ${sentence(w.why)} $rest"
    }

    val listed = watched.toList.flatMap { w =>
      w.drugs.map { drug =>
        val own = lines.getOrElse(Some(drug), Vector.empty)
        val recalled = own.flatMap(_.ndc).filter(n => codes.exists(Impact.sameProduct(n, _)))
        // the purchases speak for this line only when they are of its product
        val covered =
          if recalled.nonEmpty then
            recalled.forall(n => found.exists((b, _) => b.ndc.exists(_.take(9) == n.take(9))))
          else boughtByName(site, own.flatMap(_.name), found.map(_._1))
        val decided = fromPurchases.filter(_ => covered)
        SiteItem(
          "formulary",
          own.flatMap(_.name).headOption.getOrElse(drug),
          recalled.headOption.orElse(own.flatMap(_.ndc).headOption),
          None,
          None,
          None,
          decided.getOrElse(Answer.CannotTell),
          decided.fold(unbought.getOrElse(""))(_ =>
            "On your formulary. The purchases listed decide the answer."
          )
        )
      }
    }
    // the most serious of the purchases' answers and of the formulary's lines that no purchase speaks for
    val answer = Answer.worst(found.map(_._2.answer) ++ listed.map(_.answer))

    Option.when(bought.nonEmpty || listed.nonEmpty) {
      val top = purchases.headOption.map(_._2)
      val why = top
        .filter(_.answer == answer)
        .map(_.why)
        .orElse(listed.find(_.answer == answer).map(_.why))
        .getOrElse("")
      val evidence = top
        .flatMap(_.evidence)
        .orElse(watched.flatMap(_.quote).map(q => Evidence(q.field, q.before, q.found, q.after)))
        .map(widened(_, notice))
      Concern(
        SiteRecall(
          notice.recallNumber,
          notice.classification,
          notice.status,
          notice.firm,
          notice.reason,
          notice.productText,
          notice.reportDate,
          notice.sourceUrl,
          answer,
          why,
          evidence,
          bought ++ listed
        ),
        notBought
      )
    }
