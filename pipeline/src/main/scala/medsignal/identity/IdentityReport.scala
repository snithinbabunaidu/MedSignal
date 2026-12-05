package medsignal.identity

import medsignal.common.{Delta, SparkSessions, Tables}
import medsignal.raw.faers.FaersDrug
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{coalesce, col, count, countDistinct, lit, sum, udf, when}

/** Mentions that resolved, out of a total. */
final case class ResolutionRate(resolved: Long, total: Long) {

  /** 0 for no mentions. */
  def rate: Double = if (total == 0L) 0.0 else resolved.toDouble / total.toDouble
}

/** Strings and rows of `clean.drug_xref` that one method produced. */
final case class MethodCount(method: String, strings: Long, rows: Long)

/** A string that did not resolve and how many FAERS drug rows carry it. */
final case class UnmatchedName(rawName: String, mentions: Long)

/** Measurements of `clean.drug_xref` against the FAERS drug rows. A "mention" is one row of `raw.faers_drug`.
  */
object IdentityReport {

  /** True when `name` occurs in `text` as whole words. Both must be normalized (`DrugNames.normalize`). */
  def containsWholeWords(text: String, name: String): Boolean =
    name.nonEmpty && s" $text ".contains(s" $name ")

  /** A drug row is a formulary mention when its normalized name or its normalized active-ingredient text
    * contains the name of a formulary ingredient as whole words. `ingredients` must be normalized.
    */
  def isFormularyMention(ingredients: Seq[String])(drugname: String, prodAi: Option[String]): Boolean = {
    val texts = (Option(drugname).toSeq ++ prodAi.toSeq).map(DrugNames.normalize)
    ingredients.exists(name => texts.exists(containsWholeWords(_, name)))
  }

  /** The distinct (drugname, prod_ai) pairs with their mention counts, their `rawName` key and whether that
    * key has at least one `rxcui`. Columns: `drugname`, `prod_ai`, `mentions`, `rawName`, `resolved`.
    */
  def mentions(drug: Dataset[FaersDrug], xref: Dataset[DrugXref])(implicit spark: SparkSession): DataFrame = {
    import spark.implicits._
    val keyOf = udf((drugname: String, prodAi: String) => DrugIdentity.faersKey(drugname, Option(prodAi)))
    val resolvedNames =
      xref.where($"rxcui".isNotNull).select($"rawName").distinct().withColumn("hit", lit(true))
    drug
      .groupBy($"drugname", $"prod_ai")
      .agg(count(lit(1)).as("mentions"))
      .withColumn("rawName", keyOf($"drugname", $"prod_ai"))
      .join(resolvedNames, Seq("rawName"), "left")
      .withColumn("resolved", coalesce($"hit", lit(false)))
      .drop("hit")
  }

  /** The share of all drug rows whose key resolves to at least one `rxcui`. */
  def overall(mentioned: DataFrame): ResolutionRate = rateOf(mentioned)

  /** The same over formulary mentions only (acceptance criterion 2). Brand-only mentions, which name no
    * formulary ingredient, are outside this denominator.
    */
  def formulary(mentioned: DataFrame, formularyDrugs: Dataset[FormularyDrug]): ResolutionRate =
    rateOf(formularyMentions(mentioned, formularyDrugs))

  /** The rows of `mentioned` that are formulary mentions. */
  def formularyMentions(mentioned: DataFrame, formularyDrugs: Dataset[FormularyDrug]): DataFrame = {
    val spark = formularyDrugs.sparkSession
    import spark.implicits._
    val ingredients =
      formularyDrugs.map(f => DrugNames.normalize(f.ingredient)).collect().toSeq.filter(_.nonEmpty)
    val isMention =
      udf((drugname: String, prodAi: String) => isFormularyMention(ingredients)(drugname, Option(prodAi)))
    mentioned.where(isMention($"drugname", $"prod_ai"))
  }

  /** Strings and rows per method, in the order the methods are tried. */
  def byMethod(xref: Dataset[DrugXref]): Seq[MethodCount] = {
    val spark = xref.sparkSession
    import spark.implicits._
    val counted = xref
      .groupBy($"method")
      .agg(countDistinct($"rawName"), count(lit(1)))
      .as[(String, Long, Long)]
      .collect()
      .map { case (method, strings, rows) => method -> MethodCount(method, strings, rows) }
      .toMap
    Resolver.methods.map(m => counted.getOrElse(m, MethodCount(m, 0L, 0L)))
  }

  /** The strings that did not resolve, by mention count, most frequent first. */
  def topUnmatched(mentioned: DataFrame, limit: Int = 200): Seq[UnmatchedName] = {
    val spark = mentioned.sparkSession
    import spark.implicits._
    mentioned
      .where(!$"resolved")
      .groupBy($"rawName")
      .agg(sum($"mentions").as("mentions"))
      .orderBy($"mentions".desc, $"rawName")
      .limit(limit)
      .as[UnmatchedName]
      .collect()
      .toSeq
  }

  private def rateOf(mentioned: DataFrame): ResolutionRate = {
    val row = mentioned
      .agg(
        coalesce(sum(when(col("resolved"), col("mentions")).otherwise(lit(0L))), lit(0L)),
        coalesce(sum(col("mentions")), lit(0L))
      )
      .head()
    ResolutionRate(row.getLong(0), row.getLong(1))
  }

  private def percent(r: ResolutionRate): String = f"${r.rate * 100}%.2f%%"

  /** Everything `docs/results/S2.md` reports, as Markdown. */
  def report()(implicit spark: SparkSession): String = {
    import spark.implicits._
    val drug = Delta.read[FaersDrug](Tables.raw("faers_drug"))
    val xref = Delta.read[DrugXref](DrugIdentity.path)
    val formularyDrugs = Delta.read[FormularyDrug](Tables.raw("formulary"))
    val mentioned = mentions(drug, xref).persist()
    try {
      val all = overall(mentioned)
      val onFormulary = formulary(mentioned, formularyDrugs)
      val methods = byMethod(xref)
      val unmatched = topUnmatched(mentioned)
      val unmatchedOnFormulary = topUnmatched(formularyMentions(mentioned, formularyDrugs), 60)
      val strings = xref.select(col("rawName")).distinct().count()
      val ambiguous = DrugIdentity.loadIndex().ambiguousNames.toSeq.sortBy(_._1)
      Seq(
        s"Distinct strings in clean.drug_xref: $strings; rows: ${xref.count()}",
        s"Ambiguous RxNorm names left out of the index: ${ambiguous.length}",
        ambiguous
          .map { case (name, sets) => s"  $name -> ${sets.map(_.mkString("+")).mkString(" or ")}" }
          .mkString("\n"),
        "",
        "| Unmatched formulary mention | Mentions |",
        "|---|---|",
        unmatchedOnFormulary.map(u => s"| ${u.rawName.replace("|", "/")} | ${u.mentions} |").mkString("\n"),
        "",
        "| Method | Strings | Rows |",
        "|---|---|---|",
        methods.map(m => s"| ${m.method} | ${m.strings} | ${m.rows} |").mkString("\n"),
        "",
        s"All drug rows: ${all.resolved} of ${all.total} resolve (${percent(all)}); " +
          s"unmatched ${all.total - all.resolved}",
        s"Formulary mentions: ${onFormulary.resolved} of ${onFormulary.total} resolve (${percent(onFormulary)})",
        "",
        "| Unmatched string | Mentions |",
        "|---|---|",
        unmatched.map(u => s"| ${u.rawName.replace("|", "/")} | ${u.mentions} |").mkString("\n")
      ).mkString("\n")
    } finally {
      mentioned.unpersist()
      ()
    }
  }

  /** `sbt "pipeline/runMain medsignal.identity.IdentityReport"` */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal identity report")
    try println(report())
    finally spark.stop()
  }
}
