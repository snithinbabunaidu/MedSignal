package medsignal.results.drug

import medsignal.common.{Cadence, Delta, Reject, Rejects, RunContext, Stage, StageResult, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.rxnorm.{RxClassMember, RxNormName}
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{collect_set, lit, min}
import org.slf4j.LoggerFactory

/** One ingredient. Row of `results.Drug`, unique on `rxcui`.
  *
  * @param rxcui
  *   the RxNorm ingredient identifier (term type IN)
  * @param name
  *   the RxNorm name of the ingredient
  * @param drugClass
  *   the formulary's class for a formulary drug; otherwise an RxClass class name when one is known
  * @param onFormulary
  *   the hospital stocks it
  */
final case class Drug(rxcui: String, name: String, drugClass: Option[String], onFormulary: Boolean)

/** Everything known about one ingredient before it becomes a `Drug`.
  *
  * @param formularyClass
  *   set when the ingredient is on the formulary
  * @param listed
  *   set when the ingredient is on the formulary
  * @param classNames
  *   its class names in `raw.rxclass`, when it has any
  */
final case class DrugFacts(
    rxcui: String,
    name: String,
    formularyClass: Option[String],
    listed: Option[Boolean],
    classNames: Option[Seq[String]]
)

object DrugResults {

  val IngredientType: String = "IN"

  /** The formulary's class wins. Without one, the alphabetically first RxClass name. */
  def drugClass(formularyClass: Option[String], classNames: Seq[String]): Option[String] =
    formularyClass.orElse(classNames.sorted.headOption)

  def toDrug(facts: DrugFacts): Drug =
    Drug(
      rxcui = facts.rxcui,
      name = facts.name,
      drugClass = drugClass(facts.formularyClass, facts.classNames.getOrElse(Nil)),
      onFormulary = facts.listed.getOrElse(false)
    )

  /** The ingredient concepts of the release: the concepts with an `RXNORM` name of term type `IN`. Should a
    * concept have two such names, the alphabetically first is used, so `rxcui` stays unique.
    */
  def ingredients(names: Dataset[RxNormName]): DataFrame = {
    import names.sparkSession.implicits._
    names
      .filter(n => n.tty == IngredientType && n.sab == "RXNORM")
      .groupBy($"rxcui")
      .agg(min($"name").as("name"))
  }

  /** Formulary drugs whose `rxcui` does not occur in the release at all. The prescribable subset of RxNorm
    * leaves out an ingredient that has no product on the market, so this is not a mistake in the formulary.
    */
  def absent(names: Dataset[RxNormName], formulary: Dataset[FormularyDrug]): Dataset[FormularyDrug] = {
    import names.sparkSession.implicits._
    formulary.join(names.select($"rxcui").distinct(), Seq("rxcui"), "left_anti").as[FormularyDrug]
  }

  /** Formulary drugs whose `rxcui` is in the release, but as something other than an ingredient (a brand, a
    * salt, a product). That is a mistake in the formulary; they get no `Drug` row.
    */
  def notIngredients(
      names: Dataset[RxNormName],
      formulary: Dataset[FormularyDrug]
  ): Dataset[FormularyDrug] = {
    import names.sparkSession.implicits._
    formulary
      .join(names.select($"rxcui").distinct(), Seq("rxcui"), "left_semi")
      .join(ingredients(names), Seq("rxcui"), "left_anti")
      .as[FormularyDrug]
  }

  /** One row per ingredient concept of the release, and one per formulary drug the release does not hold,
    * named as the formulary names it.
    */
  def build(
      names: Dataset[RxNormName],
      classes: Dataset[RxClassMember],
      formulary: Dataset[FormularyDrug]
  ): Dataset[Drug] = {
    import names.sparkSession.implicits._
    val unlisted = absent(names, formulary).dropDuplicates("rxcui").select($"rxcui", $"ingredient".as("name"))
    val listed =
      formulary.select($"rxcui", $"drugClass".as("formularyClass"), lit(true).as("listed")).distinct()
    val classNames = classes.groupBy($"rxcui").agg(collect_set($"className").as("classNames"))
    ingredients(names)
      .unionByName(unlisted)
      .join(listed, Seq("rxcui"), "left")
      .join(classNames, Seq("rxcui"), "left")
      .as[DrugFacts]
      .map(toDrug)
  }
}

/** Writes `results.Drug` from `raw.rxnorm_names`, `raw.rxclass` and `raw.formulary`. The table is replaced on
  * every run.
  */
final class DrugResultsStage extends Stage {

  val name: String = "results.drug"

  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  private val log = LoggerFactory.getLogger("medsignal.results.drug.DrugResultsStage")

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val runId = ctx.runId

    val names = Delta.readOrEmpty[RxNormName](Tables.raw("rxnorm_names"))
    val classes = Delta.readOrEmpty[RxClassMember](Tables.raw("rxclass"))
    val formulary = Delta.readOrEmpty[FormularyDrug](Tables.raw("formulary"))

    if (DrugResults.ingredients(names).isEmpty) {
      // without names every formulary drug would look absent from RxNorm, so nothing is written
      log.info("raw.rxnorm_names has no ingredients; run raw.rxnorm first")
      StageResult(0L, 0L, 0L)
    } else {
      val drugs = DrugResults.build(names, classes, formulary).cache()
      try {
        val rejects = DrugResults
          .notIngredients(names, formulary)
          .collect()
          .toSeq
          .map(d =>
            Reject(
              DrugResultsStage.Source,
              DrugResultsStage.FormularyTable,
              0L,
              s"${d.rxcui},${d.ingredient}",
              DrugResultsStage.NotAnIngredient,
              runId
            )
          )
        Delta.overwrite(drugs, Tables.results(DrugResultsStage.Table))
        Rejects.write(rejects.toDS())

        val rowsOut = drugs.count()
        val listed = drugs.filter(_.onFormulary).count()
        val absent = DrugResults.absent(names, formulary).collect().toSeq.sortBy(_.rxcui)
        log.info(s"results.Drug: $rowsOut rows, $listed on the formulary, ${rejects.length} rejects")
        absent.foreach(d =>
          log.info(
            s"results.Drug: formulary drug ${d.rxcui} (${d.ingredient}) is not in raw.rxnorm_names; " +
              "its row is named by the formulary"
          )
        )
        StageResult(
          rowsIn = rowsOut + rejects.length,
          rowsOut = rowsOut,
          rowsRejected = rejects.length.toLong
        )
      } finally drugs.unpersist()
    }
  }
}

object DrugResultsStage {
  val Table: String = "Drug"
  val Source: String = "drug"

  /** A reject from a stage that reads a table names the table and has line 0. */
  val FormularyTable: String = "raw.formulary"
  val NotAnIngredient: String = "formulary rxcui is not an RxNorm ingredient"
}
