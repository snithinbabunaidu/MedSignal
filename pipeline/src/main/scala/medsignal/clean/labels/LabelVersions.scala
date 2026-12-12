package medsignal.clean.labels

import java.sql.Date
import java.time.LocalDate
import java.time.format.{DateTimeFormatter, ResolverStyle}

import scala.util.Try

import medsignal.common.Reject
import medsignal.identity.{DrugIdentity, DrugNames}
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.{col, collect_set, countDistinct, row_number, struct}

/** The metadata of one label version, as repeated on each of its section rows. */
final case class VersionMeta(
    setId: String,
    version: Int,
    effectiveDate: String,
    activeIngredients: Seq[String],
    isBrand: Boolean,
    loinc: String
)

/** The ingredients that resolved for a version, and whether every ingredient string resolved. */
final case class VersionIngredients(setId: String, version: Int, rxcuis: Seq[String], allResolved: Boolean)

/** A version after its date and ingredients were checked: exactly one of the two is set. */
final case class CheckedVersion(row: Option[LabelVersion], reject: Option[Reject])

/** From `raw.label_section` to `clean.label_version` rows (without the reference flag). */
object LabelVersions {

  val Source: String = "labels"
  val InputTable: String = "raw.label_section"
  val Unresolved: String = "label ingredient unresolved"
  val BadDate: String = "effectiveDate does not parse"

  val Columns: Seq[String] =
    Seq("setId", "version", "rxcui", "effectiveDate", "isBrand", "isSingleIngredient", "isReference")

  private val Ymd = DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT)

  /** SPL writes `yyyyMMdd`. */
  def parseDate(s: String): Option[Date] =
    Option(s).map(_.trim).flatMap(v => Try(Date.valueOf(LocalDate.parse(v, Ymd))).toOption)

  /** One row per (`setId`, `version`). Where the metadata differs between sections, the row of the lowest
    * `loinc` is kept.
    */
  def meta(sections: Dataset[LabelSection])(implicit spark: SparkSession): Dataset[VersionMeta] = {
    import spark.implicits._
    val w = Window.partitionBy("setId", "version").orderBy(col("loinc"))
    distinctMeta(sections)
      .withColumn("_n", row_number().over(w))
      .filter(col("_n") === 1)
      .drop("_n")
      .as[VersionMeta]
  }

  /** Versions whose sections disagree on their metadata. */
  def conflicts(sections: Dataset[LabelSection])(implicit spark: SparkSession): Long =
    distinctMeta(sections)
      .groupBy("setId", "version")
      .agg(countDistinct(struct(col("effectiveDate"), col("activeIngredients"), col("isBrand"))).as("n"))
      .filter(col("n") > 1)
      .count()

  private def distinctMeta(
      sections: Dataset[LabelSection]
  )(implicit spark: SparkSession): Dataset[VersionMeta] = {
    import spark.implicits._
    sections
      .map(s =>
        VersionMeta(
          s.setId,
          s.version,
          s.effectiveDate,
          Option(s.activeIngredients).getOrElse(Nil).sorted,
          s.isBrand,
          s.loinc
        )
      )
      .dropDuplicates("setId", "version", "effectiveDate", "activeIngredients", "isBrand")
  }

  /** Ingredients a kit lists next to the drug that are not part of it: the alcohol prep pads of an injection
    * kit (HUMIRA lists ADALIMUMAB and ISOPROPYL ALCOHOL) and a diluent (water, sodium chloride, the benzyl
    * alcohol of bacteriostatic water). Counted as ingredients, they make the drug's own label a combination,
    * and it can never be the reference label.
    */
  val KitParts: Set[String] = Set("ISOPROPYL ALCOHOL", "WATER", "SODIUM CHLORIDE", "BENZYL ALCOHOL")

  /** The ingredients that count: without the kit parts, unless nothing else is left. */
  def drugIngredients(names: Seq[String]): Seq[String] = {
    val drugs = names.filterNot(n => KitParts(n.trim.toUpperCase))
    if (drugs.nonEmpty) drugs else names
  }

  /** The resolved ingredients of each version, through `DrugIdentity.ensureResolved`, without kit parts. */
  def ingredients(meta: Dataset[VersionMeta])(implicit spark: SparkSession): Dataset[VersionIngredients] = {
    import spark.implicits._
    val names = meta.flatMap(m => drugIngredients(m.activeIngredients))
    val xref = DrugIdentity
      .ensureResolved(names.distinct())
      .filter(col("rxcui").isNotNull)
      .groupBy("rawName")
      .agg(collect_set("rxcui").as("rxcuis"))
      .as[(String, Seq[String])]
      .collect()
      .toMap
    val resolved = spark.sparkContext.broadcast(xref)
    meta.map { m =>
      val found =
        drugIngredients(m.activeIngredients).map(n => resolved.value.getOrElse(DrugNames.key(n), Seq.empty))
      VersionIngredients(
        m.setId,
        m.version,
        found.flatten.distinct.sorted,
        found.nonEmpty && found.forall(_.nonEmpty)
      )
    }
  }

  /** The row for one version, or its reject. A version with several ingredients stores a formulary one, else
    * the lowest `rxcui` as a number, and is not single-ingredient. A version where one ingredient string did
    * not resolve is not single-ingredient either: it may be a combination whose other part is unknown.
    */
  def check(
      m: VersionMeta,
      found: VersionIngredients,
      formulary: Set[String],
      runId: String
  ): CheckedVersion = {
    def reject(reason: String) =
      CheckedVersion(None, Some(Reject(Source, InputTable, 0L, s"${m.setId}:${m.version}", reason, runId)))
    parseDate(m.effectiveDate) match {
      case None       => reject(BadDate)
      case Some(date) =>
        val sorted = found.rxcuis.sortBy(numeric)
        sorted.find(formulary.contains).orElse(sorted.headOption) match {
          case None        => reject(Unresolved)
          case Some(rxcui) =>
            val single = sorted.size == 1 && found.allResolved
            CheckedVersion(
              Some(LabelVersion(m.setId, m.version, rxcui, date, m.isBrand, single, false)),
              None
            )
        }
    }
  }

  private def numeric(rxcui: String): (Long, String) = (Try(rxcui.toLong).getOrElse(Long.MaxValue), rxcui)

  /** Every version checked, with the reference flag set. `names` maps a formulary `rxcui` to its ingredient.
    */
  def build(
      sections: Dataset[LabelSection],
      formulary: Set[String],
      runId: String,
      names: Map[String, String] = Map.empty
  )(implicit spark: SparkSession): (Dataset[LabelVersion], Dataset[Reject]) = {
    import spark.implicits._
    val m = meta(sections)
    val found = ingredients(m)
    val listed = spark.sparkContext.broadcast(formulary)
    val checked = m
      .joinWith(found, m("setId") === found("setId") && m("version") === found("version"))
      .map { case (meta, ingredients) => check(meta, ingredients, listed.value, runId) }
    val rows = checked.flatMap(_.row)
    (ReferenceLabel.mark(rows, ReferenceLabel.routes(sections), names), checked.flatMap(_.reject))
  }
}
