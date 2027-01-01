package medsignal.api.shortages

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.regex.Pattern

import scala.util.Try

import io.circe.{Codec, Decoder, Json}

/** One active ingredient as the directory writes it. */
final case class Ingredient(name: String, strength: Option[String]) derives Codec.AsObject

/** One product of the FDA's NDC directory. `ndc9` is the labeler and product; `packages` are 11 digits. */
final case class Listing(
    ndc9: String,
    productNdc: String,
    brandName: Option[String],
    genericName: Option[String],
    labeler: Option[String],
    ingredients: List[Ingredient],
    dosageForm: Option[String],
    routes: List[String],
    packages: List[String],
    finished: Boolean,
    endsOn: Option[LocalDate]
):
  /** The same for two products with the same active ingredients, whatever their strengths. */
  def ingredientKey: String = Ndc.key(ingredients.map(_.name))

  def strength: Option[String] =
    ingredients match
      case List(one) => one.strength
      case many      =>
        Some(many.map(i => s"${i.name} ${i.strength.getOrElse("?")}").mkString(" + ")).filter(_.nonEmpty)

  /** False for bulk powder, and for a listing that has ended. */
  def onSale(today: LocalDate): Boolean = finished && endsOn.forall(!_.isBefore(today))

  def view: NdcProduct =
    NdcProduct(
      ndc9,
      brandName,
      genericName,
      labeler,
      strength,
      dosageForm,
      Option(routes.mkString(", ")).filter(_.nonEmpty)
    )

/** How NDCs are written, and how the directory's answers are read. Pure. */
object Ndc:

  def key(names: List[String]): String = names.map(_.trim.toUpperCase).distinct.sorted.mkString(" + ")

  private val Dashed3 = "(\\d{4,5})-(\\d{3,4})-(\\d{1,2})".r
  private val Dashed2 = "(\\d{4,5})-(\\d{3,4})".r

  private def pad(text: String, width: Int): String = "0" * (width - text.length) + text

  /** The nine digits of labeler and product: from `12345-678`, `1234-5678-90`, or 11 or 9 plain digits. Ten
    * plain digits can be read three ways, so they are refused.
    */
  def nine(text: String): Option[String] = text.trim match
    case Dashed3(a, b, _)                                              => Some(pad(a, 5) + pad(b, 4))
    case Dashed2(a, b)                                                 => Some(pad(a, 5) + pad(b, 4))
    case s if (s.length == 11 || s.length == 9) && s.forall(_.isDigit) => Some(s.take(9))
    case _                                                             => None

  def eleven(text: String): Option[String] = text.trim match
    case Dashed3(a, b, c)                           => Some(pad(a, 5) + pad(b, 4) + pad(c, 2))
    case s if s.length == 11 && s.forall(_.isDigit) => Some(s)
    case _                                          => None

  /** The ways the directory may write this product: a padding zero is left out of one segment. */
  def writtenForms(ndc9: String): List[String] =
    val (labeler, product) = ndc9.splitAt(5)
    List(
      Some(s"$labeler-$product"),
      Option.when(labeler.startsWith("0"))(s"${labeler.drop(1)}-$product"),
      Option.when(product.startsWith("0"))(s"$labeler-${product.drop(1)}")
    ).flatten

  def dashed(ndc9: String): String = s"${ndc9.take(5)}-${ndc9.drop(5)}"

  private val Compact = DateTimeFormatter.BASIC_ISO_DATE

  private val ingredientDecoder: Decoder[Ingredient] =
    Decoder.forProduct2("name", "strength")(Ingredient.apply)

  /** One record of `/drug/ndc.json`; nothing when it has no usable NDC. */
  def listing(record: Json): Option[Listing] =
    val c = record.hcursor
    def text(field: String) = c.get[String](field).toOption.map(_.trim).filter(_.nonEmpty)
    val packages = c.downField("packaging").values.getOrElse(Nil).toList
    for
      productNdc <- text("product_ndc")
      ndc9 <- nine(productNdc)
    yield Listing(
      ndc9,
      productNdc,
      text("brand_name"),
      text("generic_name"),
      text("labeler_name"),
      c.get[List[Ingredient]]("active_ingredients")(using Decoder.decodeList(using ingredientDecoder))
        .getOrElse(Nil),
      text("dosage_form"),
      c.get[List[String]]("route").getOrElse(Nil),
      packages.flatMap(_.hcursor.get[String]("package_ndc").toOption).flatMap(eleven),
      c.get[Boolean]("finished").getOrElse(true),
      text("marketing_end_date").flatMap(d => Try(LocalDate.parse(d, Compact)).toOption)
    )

  /** Whole words, without regard to case: "vancomycin" is in "Vancomycin Hydrochloride Injection". */
  def words(name: String): Pattern =
    Pattern.compile(s"(?i)(?<![A-Z])${Pattern.quote(name.trim)}(?![A-Z])")

/** A strength such as `1.25 g/25mL`, with masses in milligrams. */
final case class Strength(amount: BigDecimal, unit: String, per: BigDecimal, perUnit: String)

/** How the strength of one product stands to another's. */
enum Match(val text: String):
  case SameStrength extends Match("same_strength")
  case SameAmount extends Match("same_amount")
  case OtherStrength extends Match("other_strength")

object Strength:

  private val Written = "\\s*([0-9]*\\.?[0-9]+)\\s*([^/\\s]+)\\s*/\\s*([0-9]*\\.?[0-9]*)\\s*(\\S*)\\s*".r

  private val Milligrams =
    Map(
      "kg" -> BigDecimal(1000000),
      "g" -> BigDecimal(1000),
      "mg" -> BigDecimal(1),
      "ug" -> BigDecimal("0.001"),
      "mcg" -> BigDecimal("0.001"),
      "ng" -> BigDecimal("0.000001")
    )

  def parse(text: String): Option[Strength] = text match
    case Written(amount, unit, per, perUnit) =>
      val factor = Milligrams.get(unit.toLowerCase)
      Some(
        Strength(
          BigDecimal(amount) * factor.getOrElse(BigDecimal(1)),
          factor.fold(unit.toLowerCase)(_ => "mg"),
          if per.isEmpty then BigDecimal(1) else BigDecimal(per),
          perUnit.toLowerCase
        )
      )
    case _ => None

  private def one(a: Option[String], b: Option[String]): Match =
    (a.flatMap(parse), b.flatMap(parse)) match
      case (Some(x), Some(y)) if x == y => Match.SameStrength
      // "1.25 g/1" (per vial) and "1.25 g/25mL" hold the same amount, written differently
      case (Some(x), Some(y))
          if x.amount == y.amount && x.unit == y.unit && (x.perUnit.isEmpty || y.perUnit.isEmpty) &&
            (x.perUnit.nonEmpty || x.per == 1) && (y.perUnit.nonEmpty || y.per == 1) =>
        Match.SameAmount
      case (None, None) if a.isDefined && a.map(_.toLowerCase) == b.map(_.toLowerCase) => Match.SameStrength
      case _                                                                           => Match.OtherStrength

  /** Over every ingredient: the weakest of the single matches. The ingredients must be the same. */
  def compare(a: List[Ingredient], b: List[Ingredient]): Match =
    def byName(list: List[Ingredient]) = list.sortBy(i => (i.name.toUpperCase, i.strength))
    if a.size != b.size then Match.OtherStrength
    else
      byName(a)
        .zip(byName(b))
        .map((x, y) => one(x.strength, y.strength))
        .maxByOption(_.ordinal)
        .getOrElse(Match.OtherStrength)
