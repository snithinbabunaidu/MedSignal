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
  */
final case class SetSummary(
    setId: String,
    rxcui: String,
    isBrand: Boolean,
    isSingleIngredient: Boolean,
    latestVersion: Int,
    latestEffectiveDate: Date,
    isLocal: Boolean = false
)

/** The chosen reference `setId` of an ingredient. */
final case class ReferenceChoice(rxcui: String, setId: String)

/** Whether one label version is for local use, read from its title. */
final case class VersionRoute(setId: String, version: Int, isLocal: Boolean)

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

/** The reference label of an ingredient: among its single-ingredient labels, those for systemic use where one
  * exists, then the brand-name label where one exists, then the most recent. Ties go to the lowest `setId`,
  * only to make the result repeatable.
  */
object ReferenceLabel {

  def choose(candidates: Seq[SetSummary]): Option[String] = {
    val single = candidates.filter(_.isSingleIngredient)
    val systemic = single.filterNot(_.isLocal)
    val routed = if (systemic.nonEmpty) systemic else single
    val brands = routed.filter(_.isBrand)
    val group = if (brands.nonEmpty) brands else routed
    group
      .sortBy(s => (-s.latestEffectiveDate.toLocalDate.toEpochDay, s.setId))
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
      .map { case (setId, version, title) => VersionRoute(setId, version, Route.isLocal(title)) }
  }

  /** The latest version of each `setId`, as a summary. A version with no route row counts as systemic. */
  def summaries(versions: Dataset[LabelVersion], routes: Dataset[VersionRoute])(implicit
      spark: SparkSession
  ): Dataset[SetSummary] = {
    import spark.implicits._
    versions
      .joinWith(
        routes,
        versions("setId") === routes("setId") && versions("version") === routes("version"),
        "left"
      )
      .map { case (v, r) => (v, Option(r).exists(_.isLocal)) }
      .groupByKey(_._1.setId)
      .mapGroups { (setId, rows) =>
        val (latest, isLocal) = rows.maxBy(_._1.version)
        SetSummary(
          setId,
          latest.rxcui,
          latest.isBrand,
          latest.isSingleIngredient,
          latest.version,
          latest.effectiveDate,
          isLocal
        )
      }
  }

  /** The reference `setId` per `rxcui`. */
  def choices(versions: Dataset[LabelVersion], routes: Dataset[VersionRoute])(implicit
      spark: SparkSession
  ): Dataset[ReferenceChoice] = {
    import spark.implicits._
    summaries(versions, routes)
      .groupByKey(_.rxcui)
      .flatMapGroups((rxcui, sets) => choose(sets.toSeq).map(ReferenceChoice(rxcui, _)).toSeq)
  }

  /** `isReference` set on every single-ingredient version of each chosen `setId`, cleared elsewhere. */
  def mark(versions: Dataset[LabelVersion], routes: Dataset[VersionRoute])(implicit
      spark: SparkSession
  ): Dataset[LabelVersion] = {
    import spark.implicits._
    val chosen = choices(versions, routes).select(col("setId"), lit(true).as("_chosen"))
    versions
      .join(broadcast(chosen), Seq("setId"), "left")
      .withColumn("isReference", col("_chosen").isNotNull && col("isSingleIngredient"))
      .select(LabelVersions.Columns.map(col): _*)
      .as[LabelVersion]
  }
}
