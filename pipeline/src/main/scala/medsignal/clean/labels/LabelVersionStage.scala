package medsignal.clean.labels

import medsignal.common.{
  Cadence,
  Delta,
  Reject,
  Rejects,
  RunContext,
  SparkSessions,
  Stage,
  StageResult,
  Tables
}
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, count, countDistinct}
import org.slf4j.LoggerFactory

/** Builds `clean.label_version` in full from `raw.label_section`. */
final class LabelVersionStage extends Stage {

  val name: String = "clean.label_version"

  val cadences: Set[Cadence] = Set(Cadence.Daily, Cadence.Full)

  private val log = LoggerFactory.getLogger(getClass)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val sections = Delta.read[LabelSection](Tables.raw("label_section"))
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))
    val names = formulary.map(f => (f.rxcui, f.ingredient)).collect().toMap
    val (rows, rejects) = LabelVersions.build(sections, names.keySet, ctx.runId, names)
    Delta.overwrite(rows, LabelVersionStage.path)
    val rejected = rejects.count()
    if (rejected > 0L) Rejects.write(rejects)
    val conflicts = LabelVersions.conflicts(sections)
    if (conflicts > 0L) log.warn(s"$name: $conflicts versions have sections that disagree on their metadata")
    val missing = LabelVersionStage.missing(formulary, Delta.read[LabelVersion](LabelVersionStage.path))
    if (missing.nonEmpty) log.warn(s"$name: no reference label for ${missing.mkString(", ")}")
    StageResult(
      sections.select("setId", "version").distinct().count(),
      Delta.read[LabelVersion](LabelVersionStage.path).count(),
      rejected
    )
  }
}

/** `sbt "pipeline/runMain medsignal.clean.labels.LabelVersionStage"` prints the numbers of
  * `docs/results/S4.md` from the stored tables.
  */
object LabelVersionStage {

  def path: String = Tables.clean("label_version")

  /** Formulary ingredients without a reference label, as `ingredient (rxcui)`. */
  def missing(formulary: Dataset[FormularyDrug], versions: Dataset[LabelVersion]): Seq[String] = {
    import versions.sparkSession.implicits._
    formulary
      .join(versions.filter(col("isReference")).select("rxcui").distinct(), Seq("rxcui"), "left_anti")
      .as[FormularyDrug]
      .collect()
      .sortBy(_.ingredient)
      .map(f => s"${f.ingredient} (${f.rxcui})")
      .toSeq
  }

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal clean.label_version measurements")
    import spark.implicits._
    val sections = Delta.read[LabelSection](Tables.raw("label_section"))
    val versions = Delta.read[LabelVersion](path)
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary"))
    val keys = versions.select("setId", "version")
    println(s"versions in raw                ${sections.select("setId", "version").distinct().count()}")
    println(s"rows written                   ${versions.count()}")
    println(s"distinct (setId, version)      ${keys.distinct().count()}")
    println(s"metadata conflicts             ${LabelVersions.conflicts(sections)}")
    println(s"single-ingredient versions     ${versions.filter(col("isSingleIngredient")).count()}")
    println(s"reference versions             ${versions.filter(col("isReference")).count()}")
    println(
      s"rxcuis with a reference setId  ${versions.filter(col("isReference")).select("rxcui").distinct().count()}"
    )
    val refPerRxcui = versions
      .filter(col("isReference"))
      .groupBy("rxcui")
      .agg(countDistinct("setId").as("n"))
      .filter(col("n") =!= 1)
      .count()
    println(s"rxcuis with != 1 reference set $refPerRxcui")
    println("rejects by reason (all runs of this stage):")
    Delta
      .readOrEmpty[Reject](Tables.ops("rejects"))
      .filter(col("source") === LabelVersions.Source && col("file") === LabelVersions.InputTable)
      .groupBy("runId", "reason")
      .agg(count("*").as("n"))
      .orderBy(col("runId").desc)
      .collect()
      .foreach(r => println(s"  $r"))
    val formularyOnly = versions.join(formulary.select("rxcui", "ingredient"), "rxcui")
    val sets = formularyOnly.groupBy("ingredient").agg(countDistinct("setId").as("sets"))
    println(s"formulary ingredients with more than one setId: ${sets.filter(col("sets") > 1).count()}")
    sets.orderBy(col("sets").desc).take(10).foreach(r => println(s"  $r"))
    val brands = formularyOnly
      .filter(col("isBrand"))
      .groupBy("ingredient")
      .agg(countDistinct("setId").as("brandSets"))
      .filter(col("brandSets") > 1)
    println(s"formulary ingredients with more than one brand setId: ${brands.count()}")
    brands.orderBy(col("brandSets").desc).collect().foreach(r => println(s"  $r"))
    val gone = missing(formulary, versions)
    println(s"missing list (${gone.size}):")
    gone.foreach(m => println(s"  $m"))
    spark.stop()
  }
}
