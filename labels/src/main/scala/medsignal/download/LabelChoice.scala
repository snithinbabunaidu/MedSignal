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

  /** Brand candidates (NDA or BLA) with the longest history first, then the newest generics. Labels that name
    * the ingredient, and only it, come before combinations and partial name matches. 0 means no limit.
    */
  def choose(ingredient: String, brandIds: Set[String], refs: Seq[SplRef], limit: Int): Seq[SplRef] =
    if limit <= 0 || refs.size <= limit then refs
    else
      val (brands, generics) = refs.partition(r => brandIds(r.setId))
      val rank = mismatch(ingredient)
      val rankedBrands = brands.sortBy(r => (rank(r), -r.currentVersion, -day(r), r.setId))
      val rankedGenerics = generics.sortBy(r => (rank(r), -day(r), r.setId))
      val genericCount = math.min(rankedGenerics.size, math.max(genericPlaces(limit), limit - brands.size))
      rankedBrands.take(limit - genericCount) ++ rankedGenerics.take(genericCount)

  /** 0: names the ingredient alone; 1: a combination; 2: does not name the ingredient as a whole word. */
  private def mismatch(ingredient: String): SplRef => Int =
    val word = Pattern.compile(s"\\b${Pattern.quote(ingredient)}\\b", Pattern.CASE_INSENSITIVE)
    ref =>
      val title = ref.title.replaceAll("\\[[^\\]]*\\]\\s*$", "") // the company
      if !word.matcher(title).find() then 2
      else if isCombination(title) then 1
      else 0

  private def isCombination(title: String): Boolean =
    val generics = "\\(([^)]*)\\)".r.findAllMatchIn(title).map(_.group(1)).toSeq
    val names = if generics.nonEmpty then generics else Seq(title.takeWhile(_ != ','))
    names.exists(n => " AND |, |/|;".r.findFirstIn(n.toUpperCase(Locale.ROOT)).nonEmpty)

  private val format = DateTimeFormatter.ofPattern("MMM dd, yyyy", Locale.ENGLISH)
  private def day(r: SplRef): Long =
    Try(LocalDate.parse(r.publishedDate, format).toEpochDay).getOrElse(0L)
