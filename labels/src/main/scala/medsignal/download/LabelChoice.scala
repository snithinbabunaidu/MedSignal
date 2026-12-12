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
    * group a label of the ingredient alone comes before a combination, and then a product that is swallowed
    * or injected before one used on the eye, ear or skin. 0 means no limit.
    *
    * The trade-named labels lead because the reference label is the newest brand label that has a name of its
    * own: a generic-named NDA label or a repackager's copy must not take its place. The local products go
    * behind because the reports are mostly of the oral and injected forms: eye drops (Vigamox for
    * moxifloxacin) or a lotion (Cleocin T for clindamycin) list other reactions than the tablets do.
    *
    * @param sameIngredient
    *   the labels were found by the ingredient's RxNorm id, so a title that does not name the ingredient is
    *   still a label of it (Depakote names divalproex sodium, not valproate). Found by name, such a title is
    *   another drug (esomeprazole for omeprazole) and goes last.
    * @param held
    *   set ids of this ingredient already downloaded. Within each group, among labels that are equal on the
    *   ingredient and on the route, they come before labels not yet held, so the choice does not move from
    *   day to day as new copies are published: a daily run then fetches only new versions of the labels it
    *   has. Being held never outranks the ingredient or the route: a data folder that holds only ear drops of
    *   ofloxacin still fetches the tablets. The first trade-named label also keeps its place, so a new brand
    *   label still reaches the reference choice.
    */
  def choose(
      ingredient: String,
      brandIds: Set[String],
      refs: Seq[SplRef],
      limit: Int,
      sameIngredient: Boolean = false,
      held: Set[String] = Set.empty
  ): Seq[SplRef] =
    if limit <= 0 || refs.size <= limit then refs
    else
      val (brands, generics) = refs.partition(r => brandIds(r.setId))
      val (trade, plain) = brands.partition(r => tradeNamed(ingredient, r.title))
      val rank = mismatch(ingredient, sameIngredient)
      val later = laterBiologic(ingredient)
      // among trade names only the local products go behind: an inhaler or a kit must not lose its place to a
      // tablet. Among labels under the ingredient's name, a tablet also comes before a bare SOLUTION.
      val local = (r: SplRef) => if localUse(r.title) then 1 else 0
      val use = (r: SplRef) => form(r.title)
      // held comes after the ingredient and the route, and before the date
      val notHeld = (r: SplRef) => if held(r.setId) then 0 else 1
      val rankedTrade = trade.sortBy(r => (rank(r), local(r), later(r), -day(r), r.setId))
      val otherTrade =
        rankedTrade.drop(1).sortBy(r => (rank(r), local(r), notHeld(r), later(r), -day(r), r.setId))
      val rankedPlain =
        plain.sortBy(r => (rank(r), use(r), notHeld(r), -r.currentVersion, -day(r), r.setId))
      val rankedBrands = rankedTrade.take(1) ++ otherTrade ++ rankedPlain
      val rankedGenerics = generics.sortBy(r => (rank(r), use(r), notHeld(r), -day(r), r.setId))
      val genericCount = math.min(rankedGenerics.size, math.max(genericPlaces(limit), limit - brands.size))
      rankedBrands.take(limit - genericCount) ++ rankedGenerics.take(genericCount)

  /** The title names a product before the generic name in round brackets, and that product name begins with a
    * word that is not in the generic name or the ingredient: LASIX (FUROSEMIDE) TABLET and CLEOCIN
    * HYDROCHLORIDE (CLINDAMYCIN HYDROCHLORIDE) CAPSULE, but not FUROSEMIDE TABLET, not VALPROIC (VALPROIC
    * ACID) CAPSULE and not SERTRALINE HCL (SERTRALINE HYDROCHLORIDE) CAPSULE. Only the first word is
    * compared, because a trade name may end with the salt.
    */
  def tradeNamed(ingredient: String, title: String): Boolean =
    val text = withoutCompany(title)
    val open = text.indexOf('(')
    val close = text.indexOf(')', open)
    open > 0 && close > open && {
      val generic = words(text.substring(open + 1, close)) ++ words(ingredient)
      wordList(text.substring(0, open)).headOption.exists(first => !generic(first))
    }

  /** The words of a local route: eye, ear, skin, vagina. They are the words of `Route.isLocal` in the
    * pipeline's reference choice (`medsignal.clean.labels`), which this module cannot import: a change to one
    * list belongs in the other too. As there, a suppository, a rectal form, an inhaler and a nasal spray are
    * not local. DROPS stands for its "eye drops" and "ear drops": the dosage form here is "SOLUTION/ DROPS".
    */
  private val localForms = Set(
    "OPHTHALMIC",
    "OTIC",
    "TOPICAL",
    "VAGINAL",
    "INTRAVAGINAL",
    "CREAM",
    "OINTMENT",
    "LOTION",
    "GEL",
    "FOAM",
    "SHAMPOO",
    "DROPS"
  )
  private val systemicForms =
    Set("TABLET", "CAPSULE", "INJECTION", "INJECTABLE", "SYRUP", "ELIXIR", "GRANULE", "ORAL")

  /** 0: a product of the title is swallowed or injected (TABLET, CAPSULE, INJECTION). 2: local use, a form
    * for the eye, ear or skin is named and none of the first kind: CLEOCIN T ... SOLUTION ... LOTION ... GEL,
    * VIGAMOX ... SOLUTION/ DROPS, OFLOXACIN (OFLOXACIN OTIC) SOLUTION. 1: the title does not settle it
    * (SOLUTION, SUSPENSION, AEROSOL, SPRAY, SUPPOSITORY, KIT). A title gives the dosage form and not the
    * route.
    */
  private def form(title: String): Int =
    val forms = words(withoutCompany(title))
    if forms.exists(systemicForms) then 0 else if forms.exists(localForms) then 2 else 1

  /** Every product of the title is for the eye, ear, skin or another local use. */
  def localUse(title: String): Boolean = form(title) == 2

  private def wordList(s: String): Seq[String] =
    s.toUpperCase(Locale.ROOT).split("[^A-Z0-9]+").filter(_.nonEmpty).toSeq

  private def words(s: String): Set[String] = wordList(s).toSet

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
