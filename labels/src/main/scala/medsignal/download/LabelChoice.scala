package medsignal.download

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.regex.Pattern
import scala.util.Try

/** Which labels of an ingredient to download, when there is a limit. Most labels are repackager copies. */
object LabelChoice:

  /** Places kept for generics, so that brand labels do not take them all. */
  private def genericPlaces(limit: Int): Int = limit * 3 / 10

  /** Brand candidates (NDA or BLA) first: those sold under a trade name, newest first, then those sold under
    * the ingredient's name, longest history first. The newest generics take the remaining places. Within each
    * group a label of the ingredient alone comes before a combination. 0 means no limit.
    *
    * The trade-named labels lead because the reference label is the newest brand label that has a name of its
    * own: a generic-named NDA label or a repackager's copy must not take its place.
    *
    * @param sameIngredient
    *   the labels were found by the ingredient's RxNorm id, so a title that does not name the ingredient is
    *   still a label of it (Depakote names divalproex sodium, not valproate). Found by name, such a title is
    *   another drug (esomeprazole for omeprazole) and goes last.
    */
  def choose(
      ingredient: String,
      brandIds: Set[String],
      refs: Seq[SplRef],
      limit: Int,
      sameIngredient: Boolean = false
  ): Seq[SplRef] =
    if limit <= 0 || refs.size <= limit then refs
    else
      val (brands, generics) = refs.partition(r => brandIds(r.setId))
      val (trade, plain) = brands.partition(r => tradeNamed(ingredient, r.title))
      val rank = mismatch(ingredient, sameIngredient)
      val later = laterBiologic(ingredient)
      val rankedBrands =
        trade.sortBy(r => (rank(r), later(r), -day(r), r.setId)) ++
          plain.sortBy(r => (rank(r), -r.currentVersion, -day(r), r.setId))
      val rankedGenerics = generics.sortBy(r => (rank(r), -day(r), r.setId))
      val genericCount = math.min(rankedGenerics.size, math.max(genericPlaces(limit), limit - brands.size))
      rankedBrands.take(limit - genericCount) ++ rankedGenerics.take(genericCount)

  /** The title names a product before the generic name in round brackets, and that product name shares no
    * word with the generic name or the ingredient: LASIX (FUROSEMIDE) TABLET, but not FUROSEMIDE TABLET and
    * not VALPROIC (VALPROIC ACID) CAPSULE.
    */
  def tradeNamed(ingredient: String, title: String): Boolean =
    val text = withoutCompany(title)
    val open = text.indexOf('(')
    val close = text.indexOf(')', open)
    open > 0 && close > open && {
      val product = words(text.substring(0, open))
      val generic = words(text.substring(open + 1, close)) ++ words(ingredient)
      product.nonEmpty && product.intersect(generic).isEmpty
    }

  private def words(s: String): Set[String] =
    s.toUpperCase(Locale.ROOT).split("[^A-Z0-9]+").filter(_.nonEmpty).toSet

  private def withoutCompany(title: String): String = title.replaceAll("\\[[^\\]]*\\]\\s*$", "")

  private def generics(title: String): Seq[String] =
    "\\(([^)]*)\\)".r.findAllMatchIn(title).map(_.group(1)).toSeq

  /** 0: the ingredient alone; 1: a combination; 2: does not name the ingredient as a whole word. */
  private def mismatch(ingredient: String, sameIngredient: Boolean): SplRef => Int =
    val word = Pattern.compile(s"\\b${Pattern.quote(ingredient)}\\b", Pattern.CASE_INSENSITIVE)
    ref =>
      val title = withoutCompany(ref.title)
      if !sameIngredient && !word.matcher(title).find() then 2
      else if isCombination(title) then 1
      else 0

  /** 1 when the generic name carries the four-letter suffix of a later biological product (ADALIMUMAB-ATTO),
    * so that the first product (HUMIRA (ADALIMUMAB)) keeps a place among many biosimilars.
    */
  private def laterBiologic(ingredient: String): SplRef => Int =
    val suffixed = Pattern.compile(s"\\b${Pattern.quote(ingredient)}-[A-Z]{4}\\b", Pattern.CASE_INSENSITIVE)
    ref => if generics(withoutCompany(ref.title)).exists(g => suffixed.matcher(g).find()) then 1 else 0

  // a stroke between two words; "80 MG/ 10 ML" is a strength, not a second ingredient
  private val joined = " AND |, |;|[A-Z]/[A-Z]".r

  private def isCombination(title: String): Boolean =
    val named = generics(title)
    val names = if named.nonEmpty then named else Seq(title.takeWhile(_ != ','))
    names.exists(n => joined.findFirstIn(n.toUpperCase(Locale.ROOT)).nonEmpty)

  private val format = DateTimeFormatter.ofPattern("MMM dd, yyyy", Locale.ENGLISH)
  private def day(r: SplRef): Long =
    Try(LocalDate.parse(r.publishedDate, format).toEpochDay).getOrElse(0L)
