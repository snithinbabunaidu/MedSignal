package medsignal.api.shortages

import java.time.LocalDate

import io.circe.Codec
import medsignal.api.impact.{Answer, Impact, Item}
import medsignal.api.site.{Notice, NoticeCode}

/** An open recall found for a listed product, with `Impact`'s answer and words. */
final case class RecallMark(recallNumber: String, classification: String, answer: Answer, why: String)
    derives Codec.AsObject

/** The product is on the current shortage list, or listed there as being discontinued. */
final case class ShortageMark(status: String, statusText: String, availability: Option[String])
    derives Codec.AsObject

final case class ProductCard(
    ndc9: String,
    productNdc: String,
    brandName: Option[String],
    genericName: Option[String],
    maker: Option[String],
    strength: Option[String],
    dosageForm: Option[String],
    route: Option[String],
    recalls: List[RecallMark],
    shortage: Option[ShortageMark]
) derives Codec.AsObject

final case class MakerGroup(maker: String, products: List[ProductCard]) derives Codec.AsObject

/** `match` is same_strength, same_amount, other_strength, or any when there is nothing to compare with. */
final case class Tier(`match`: String, title: String, makers: List[MakerGroup]) derives Codec.AsObject

/** One ingredient, form and route: the products looked from, and the others. `leftOut` were not sent. */
final case class AlternativeGroup(
    ingredients: String,
    dosageForm: Option[String],
    route: Option[String],
    recalled: List[ProductCard],
    tiers: List[Tier],
    shown: Int,
    leftOut: Int,
    complete: Boolean,
    listedAsOf: Option[String]
) derives Codec.AsObject

/** The recall looked from, when there is one. */
final case class RecallHead(
    recallNumber: String,
    classification: String,
    status: String,
    firm: Option[String],
    reason: Option[String],
    productText: Option[String],
    sourceUrl: Option[String]
) derives Codec.AsObject

final case class Alternatives(
    note: String,
    recall: Option[RecallHead],
    groups: List[AlternativeGroup],
    openWithoutNdc: List[RecallMark],
    recallsChecked: Boolean,
    shortagesAsOf: Option[String],
    messages: List[String]
) derives Codec.AsObject

/** Marks and order of the other products. Pure. */
object Alternatives:

  val Note: String =
    "Same ingredient, form and route in the FDA's NDC directory. A pharmacist decides whether a product is " +
      "a suitable substitute. Listing does not mean it can be bought."

  /** The most products one answer lists. */
  val Limit = 100

  /** Open recalls, and the codes that may concern the products looked at. */
  final case class Recalls(notices: List[Notice], codes: Map[String, Seq[NoticeCode]])

  private val Salts = Set(
    "HYDROCHLORIDE",
    "SODIUM",
    "POTASSIUM",
    "SULFATE",
    "ACETATE",
    "SUCCINATE",
    "TARTRATE",
    "MALEATE",
    "CITRATE",
    "PHOSPHATE",
    "MESYLATE",
    "BESYLATE",
    "FUMARATE",
    "BITARTRATE",
    "CALCIUM",
    "MAGNESIUM",
    "ANHYDROUS",
    "MONOHYDRATE",
    "DIHYDRATE"
  )

  /** "vancomycin hydrochloride" is written "vancomycin" in many recalls. */
  def plainName(ingredient: String): String =
    val words = ingredient.trim.split("\\s+").toList
    val cut = words.reverse.dropWhile(w => Salts(w.toUpperCase)).reverse
    (if cut.isEmpty then words else cut).mkString(" ")

  private def serious(mark: RecallMark) = (mark.answer.rank, mark.classification.length, mark.recallNumber)

  /** What `Impact` says of each package of the product, with no lot: one mark for each recall. */
  def recallMarks(listing: Listing, recalls: Recalls): List[RecallMark] =
    val ndcs = if listing.packages.nonEmpty then listing.packages else List(listing.ndc9 + "00")
    val items = ndcs.map(n => Item(Some(n), None, None))
    recalls.notices
      .flatMap { notice =>
        val codes = recalls.codes.getOrElse(notice.recallNumber, Nil)
        items
          .flatMap(Impact.assess(_, notice, codes))
          .map(f => RecallMark(notice.recallNumber, notice.classification, f.answer, f.why))
          .minByOption(serious)
      }
      .sortBy(serious)

  /** Open recalls that give no readable NDC and name one of the ingredients. */
  def namedWithoutNdc(ingredients: List[String], recalls: Recalls): List[RecallMark] =
    val items = ingredients.map(plainName).distinct.map(n => Item(None, None, Some(n)))
    recalls.notices
      .filter(_.ndcs == 0)
      .flatMap { notice =>
        items
          .flatMap(Impact.assess(_, notice, recalls.codes.getOrElse(notice.recallNumber, Nil)))
          .map(f => RecallMark(notice.recallNumber, notice.classification, f.answer, f.why))
          .headOption
      }
      .sortBy(serious)

  def card(listing: Listing, recalls: Recalls, shortages: Map[String, ShortageMark]): ProductCard =
    val view = listing.view
    ProductCard(
      listing.ndc9,
      listing.productNdc,
      view.brandName,
      view.genericName,
      view.labeler,
      view.strength,
      view.dosageForm,
      view.route,
      recallMarks(listing, recalls),
      shortages.get(listing.ndc9)
    )

  private val Titles = Map(
    Match.SameStrength -> "Same strength",
    Match.SameAmount -> "Same amount, written differently: check the label",
    Match.OtherStrength -> "Other strengths"
  )

  private def amount(l: Listing): BigDecimal =
    l.ingredients.headOption.flatMap(_.strength).flatMap(Strength.parse).fold(BigDecimal(0))(_.amount)

  private def byMaker(listings: List[(Listing, ProductCard)]): List[MakerGroup] =
    listings
      .sortBy((l, _) => (l.labeler.getOrElse("~").toUpperCase, amount(l), l.ndc9))
      .map(_._2)
      .foldRight(List.empty[MakerGroup]) { (card, groups) =>
        val maker = card.maker.getOrElse("Maker not given")
        groups match
          case first :: rest if first.maker == maker =>
            first.copy(products = card :: first.products) :: rest
          case _ => MakerGroup(maker, List(card)) :: groups
      }

  /** The products of the same ingredients, form and route as `sources`, without `excluded`. */
  def candidates(
      sources: List[Listing],
      family: List[Listing],
      excluded: Set[String],
      today: LocalDate
  ): List[Listing] =
    family.filter { l =>
      !excluded(l.ndc9) && l.onSale(today) && sources.headOption.forall { s =>
        l.ingredientKey == s.ingredientKey && l.dosageForm == s.dosageForm &&
        s.routes.forall(l.routes.contains)
      }
    }

  /** The tiers, best first, cut to `room` products; with no `sources` there is one tier and no strength is
    * compared. Gives the tiers, how many are shown and how many are left out.
    */
  def tiers(
      sources: List[Listing],
      others: List[Listing],
      recalls: Recalls,
      shortages: Map[String, ShortageMark],
      room: Int
  ): (List[Tier], Int, Int) =
    def matchOf(l: Listing): Option[Match] =
      sources.map(s => Strength.compare(s.ingredients, l.ingredients)).minByOption(_.ordinal)
    val ordered = others
      .sortBy(l => (matchOf(l).fold(0)(_.ordinal), l.labeler.getOrElse("~").toUpperCase, amount(l), l.ndc9))
    val shown = ordered.take(math.max(0, room))
    val tiers = shown
      .groupBy(matchOf)
      .toList
      .sortBy(_._1.fold(0)(_.ordinal))
      .map { (found, listed) =>
        Tier(
          found.fold("any")(_.text),
          found.fold("Products listed")(Titles),
          byMaker(listed.map(l => l -> card(l, recalls, shortages)))
        )
      }
    (tiers, shown.size, ordered.size - shown.size)
