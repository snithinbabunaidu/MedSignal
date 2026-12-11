package medsignal.clean.labels

import java.sql.Date
import java.util.regex.Pattern

import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{broadcast, col, lit}

/** A label `setId` as the reference rule sees it: the facts of its latest version.
  *
  * @param isSingleIngredient
  *   of the latest version; only such sets are candidates
  * @param isLocal
  *   the title of the latest version names a local route (eye, ear, skin, vagina); see [[Route]]
  * @param isGenericNamed
  *   the product name of the latest version begins with the ingredient's name (SERTRALINE HYDROCHLORIDE
  *   capsules, ADALIMUMAB-RYVK); see [[Title.product]]
  * @param isLaterBiologic
  *   the generic name carries the four-letter suffix of a later biological product; see [[Title]]
  * @param isModifiedRelease
  *   the product is an extended-release form; see [[Title]]
  * @param versionCount
  *   versions of the set on disk: the length of its history
  */
final case class SetSummary(
    setId: String,
    rxcui: String,
    isBrand: Boolean,
    isSingleIngredient: Boolean,
    latestVersion: Int,
    latestEffectiveDate: Date,
    isLocal: Boolean = false,
    isGenericNamed: Boolean = false,
    isLaterBiologic: Boolean = false,
    isModifiedRelease: Boolean = false,
    versionCount: Int = 1
)

/** The chosen reference `setId` of an ingredient. */
final case class ReferenceChoice(rxcui: String, setId: String)

/** What the title of one label version tells the reference rule. */
final case class VersionRoute(
    setId: String,
    version: Int,
    isLocal: Boolean,
    product: String = "",
    isLaterBiologic: Boolean = false,
    isModifiedRelease: Boolean = false
)

/** The route of a label, as far as its title tells it.
  *
  * FAERS reports of a drug sold both ways are mostly of its systemic forms, so a label for local use (eye
  * drops, ear drops, a cream or a vaginal gel) lists other reactions than the ones reported. A title that
  * names no route, as many older labels do ("AVELOX"), counts as systemic. Rectal forms and suppositories are
  * not local here: rectal acetaminophen or diazepam is taken up by the body. Inhaled and nasal forms are not
  * local either, because for the inhaled drugs of the formulary they are the main form.
  */
object Route {

  private val local = Pattern.compile(
    "\\b(ophthalmic|otic|topical|vaginal|intravaginal|cream|ointment|lotion|gel|foam|shampoo|" +
      "eye drops?|ear drops?)\\b",
    Pattern.CASE_INSENSITIVE
  )

  /** Highlights titles go on into the boxed warning after this phrase, and that text may name other drugs. */
  private val approval = "initial u.s. approval"

  def isLocal(title: String): Boolean =
    Option(title).exists { t =>
      val end = t.toLowerCase.indexOf(approval)
      local.matcher(if (end >= 0) t.substring(0, end) else t).find()
    }
}

/** The product name and the generic name of a title, as far as they can be read.
  *
  * A highlights title reads "AMBIEN ®(zolpidem tartrate) tablets": a product name, then the generic name in
  * round brackets. A label of the generic product reads "SERTRALINE HYDROCHLORIDE capsules", with no
  * brackets. Only the text before "Initial U.S. Approval" is read, as in [[Route]].
  */
object Title {

  private val approval = "initial u.s. approval"
  private val named = Pattern.compile("([A-Za-z][A-Za-z0-9 \\-]*?)\\s*[®™]?\\s*\\(([^)]*)\\)")
  private val suffixed = Pattern.compile("^\\s*[a-z]+-[a-z]{4}\\s*$", Pattern.CASE_INSENSITIVE)
  private val useName = Pattern.compile("needed to use (.+?) safely", Pattern.CASE_INSENSITIVE)
  private val modified = Pattern.compile(
    "\\b(extended|controlled|sustained)-release\\b|\\b(CR|ER|XR|XL|SR)\\b"
  )

  private def head(title: String): String = {
    val end = title.toLowerCase.indexOf(approval)
    if (end >= 0) title.substring(0, end) else title
  }

  private def words(s: String): Seq[String] = s.toUpperCase.split("[^A-Z0-9]+").filter(_.nonEmpty).toSeq

  /** The first word of the product name: from "needed to use ZOLOFT safely" in a highlights title, else the
    * first word of the title (an older label reads "Tegretol" or "ZOLOFT®\\n(sertraline hydrochloride)").
    * Upper case; empty when the title is empty.
    */
  def product(title: String): String =
    Option(title)
      .map { t =>
        val u = useName.matcher(t)
        words(if (u.find()) u.group(1) else t).headOption.getOrElse("")
      }
      .getOrElse("")

  /** The product is named after the ingredient: its first word is the ingredient's first word. A brand name
    * made from the generic one (RISPERDAL for risperidone) is a name of its own, and so are ZOLOFT and
    * DIVALPROEX.
    */
  def isGenericNamed(product: String, ingredient: String): Boolean =
    words(ingredient).headOption.contains(product) && product.nonEmpty

  /** The generic name in brackets, or the product name of a highlights title, has the four-letter suffix of a
    * later biological product (adalimumab-atto, ADALIMUMAB-RYVK), so that the first product keeps its place.
    */
  def isLaterBiologic(title: String): Boolean =
    Option(title).exists { t =>
      val text = head(t)
      val m = named.matcher(text)
      val generics = Iterator.continually(m).takeWhile(_.find()).map(_.group(2)).toSeq
      val u = useName.matcher(text)
      val product = if (u.find()) Seq(u.group(1)) else Seq.empty
      (generics ++ product).exists(n => suffixed.matcher(n).matches())
    }

  /** An extended-release product: AMBIEN CR, "extended-release tablets". A delayed-release form is not. */
  def isModifiedRelease(title: String): Boolean =
    Option(title).exists(t => modified.matcher(head(t)).find())
}

/** The reference label of an ingredient: among its single-ingredient labels, those for systemic use where one
  * exists; then the brand-name labels where one exists; among those the ones with a product name of their own
  * (an NDA label sold under the generic name is not the brand's label) if one was updated in the last
  * [[tradeYears]] years before the newest brand label, so that a discontinued brand's old label does not win;
  * then the first biological product before a later one. Then the most recent; on the same date an
  * immediate-release form before an extended-release one, then the longer history. Ties go to the lowest
  * `setId`, only to make the result repeatable.
  */
object ReferenceLabel {

  /** How old a trade-named brand label may be, against the newest brand label, and still be preferred. */
  val tradeYears: Long = 5L

  def choose(candidates: Seq[SetSummary]): Option[String] = {
    def prefer(sets: Seq[SetSummary], p: SetSummary => Boolean): Seq[SetSummary] = {
      val kept = sets.filter(p)
      if (kept.nonEmpty) kept else sets
    }
    val single = candidates.filter(_.isSingleIngredient)
    val routed = prefer(single, !_.isLocal)
    val brands = prefer(routed, _.isBrand)
    val trade =
      if (!brands.exists(_.isBrand)) brands
      else {
        val newest = brands.map(_.latestEffectiveDate.toLocalDate).maxBy(_.toEpochDay)
        prefer(
          brands,
          s => !s.isGenericNamed && !s.latestEffectiveDate.toLocalDate.isBefore(newest.minusYears(tradeYears))
        )
      }
    val group = prefer(trade, !_.isLaterBiologic)
    group
      .sortBy(s =>
        (
          -s.latestEffectiveDate.toLocalDate.toEpochDay,
          if (s.isModifiedRelease) 1 else 0,
          -s.versionCount,
          s.setId
        )
      )
      .headOption
      .map(_.setId)
  }

  /** The route of each version, from the title on its section rows. */
  def routes(sections: Dataset[LabelSection])(implicit spark: SparkSession): Dataset[VersionRoute] = {
    import spark.implicits._
    sections
      .select("setId", "version", "title")
      .dropDuplicates("setId", "version")
      .as[(String, Int, String)]
      .map { case (setId, version, title) =>
        VersionRoute(
          setId,
          version,
          Route.isLocal(title),
          Title.product(title),
          Title.isLaterBiologic(title),
          Title.isModifiedRelease(title)
        )
      }
  }

  /** The latest version of each `setId`, as a summary. A version with no route row counts as systemic. */
  def summaries(
      versions: Dataset[LabelVersion],
      routes: Dataset[VersionRoute],
      names: Map[String, String] = Map.empty
  )(implicit spark: SparkSession): Dataset[SetSummary] = {
    import spark.implicits._
    val ingredient = spark.sparkContext.broadcast(names)
    versions
      .joinWith(
        routes,
        versions("setId") === routes("setId") && versions("version") === routes("version"),
        "left"
      )
      .map { case (v, r) => (v, Option(r)) }
      .groupByKey(_._1.setId)
      .mapGroups { (setId, rows) =>
        val all = rows.toSeq
        val (latest, route) = all.maxBy(_._1.version)
        SetSummary(
          setId,
          latest.rxcui,
          latest.isBrand,
          latest.isSingleIngredient,
          latest.version,
          latest.effectiveDate,
          route.exists(_.isLocal),
          route.exists(r => ingredient.value.get(latest.rxcui).exists(Title.isGenericNamed(r.product, _))),
          route.exists(_.isLaterBiologic),
          route.exists(_.isModifiedRelease),
          all.size
        )
      }
  }

  /** The reference `setId` per `rxcui`. */
  def choices(
      versions: Dataset[LabelVersion],
      routes: Dataset[VersionRoute],
      names: Map[String, String] = Map.empty
  )(implicit spark: SparkSession): Dataset[ReferenceChoice] = {
    import spark.implicits._
    summaries(versions, routes, names)
      .groupByKey(_.rxcui)
      .flatMapGroups((rxcui, sets) => choose(sets.toSeq).map(ReferenceChoice(rxcui, _)).toSeq)
  }

  /** `isReference` set on every single-ingredient version of each chosen `setId`, cleared elsewhere. */
  def mark(
      versions: Dataset[LabelVersion],
      routes: Dataset[VersionRoute],
      names: Map[String, String] = Map.empty
  )(implicit spark: SparkSession): Dataset[LabelVersion] = {
    import spark.implicits._
    val chosen = choices(versions, routes, names).select(col("setId"), lit(true).as("_chosen"))
    versions
      .join(broadcast(chosen), Seq("setId"), "left")
      .withColumn("isReference", col("_chosen").isNotNull && col("isSingleIngredient"))
      .select(LabelVersions.Columns.map(col): _*)
      .as[LabelVersion]
  }
}
