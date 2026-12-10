package medsignal.advanced.exposure

import medsignal.identity.{DrugIdentity, DrugNames, DrugXref}
import medsignal.raw.partd.PartDDrug
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{coalesce, col, count, lit, sum, when}

/** The Part D claims of one ingredient in one year. */
final case class DrugYearClaims(rxcui: String, year: Int, totalClaims: Long)

/** How much of Part D the identity step could place: distinct generic names, and claims over all years. */
final case class NameCoverage(names: Long, resolvedNames: Long, claims: Long, resolvedClaims: Long) {
  def unresolvedNames: Long = names - resolvedNames
}

/** Part D claims by ingredient. The only link between a Part D row and an `rxcui` is its generic name,
  * resolved through `clean.drug_xref` like every other drug name of the project.
  */
object ClaimsByDrug {

  /** The `drug_xref` rows of the generic names. Names the table does not have yet are resolved and appended
    * to it, which is what `DrugIdentity.ensureResolved` does for labels and recalls too.
    */
  def resolve(partd: Dataset[PartDDrug])(implicit spark: SparkSession): Dataset[DrugXref] = {
    import spark.implicits._
    DrugIdentity.ensureResolved(partd.map(_.genericName).distinct())
  }

  /** Claims per ingredient and year. Brand lines of one generic name add up; a name that did not resolve is
    * left out; a combination product gives its claims to each ingredient, so those claims are counted once
    * per ingredient.
    */
  def claims(partd: Dataset[PartDDrug], xref: Dataset[DrugXref]): Dataset[DrugYearClaims] = {
    import partd.sparkSession.implicits._
    val ingredients =
      xref.flatMap(x => x.rxcui.map(rxcui => (x.rawName, rxcui))).distinct().toDF("rawName", "rxcui")
    keyed(partd)
      .join(ingredients, Seq("rawName"))
      .groupBy(col("rxcui"), col("year"))
      .agg(sum(col("totalClaims")).as("totalClaims"))
      .as[DrugYearClaims]
  }

  /** The generic names and claims that resolved to at least one ingredient, against all of them. */
  def coverage(partd: Dataset[PartDDrug], xref: Dataset[DrugXref]): NameCoverage = {
    import partd.sparkSession.implicits._
    val resolved =
      xref
        .flatMap(x => x.rxcui.map(_ => x.rawName))
        .distinct()
        .toDF("rawName")
        .withColumn("resolved", lit(true))
    val row = keyed(partd)
      .groupBy(col("rawName"))
      .agg(sum(col("totalClaims")).as("claims"))
      .join(resolved, Seq("rawName"), "left")
      .agg(
        count(lit(1)),
        count(col("resolved")),
        coalesce(sum(col("claims")), lit(0L)),
        coalesce(sum(when(col("resolved"), col("claims")).otherwise(lit(0L))), lit(0L))
      )
      .head()
    NameCoverage(row.getLong(0), row.getLong(1), row.getLong(2), row.getLong(3))
  }

  /** Part D rows under the key `drug_xref` stores a name by. */
  private def keyed(partd: Dataset[PartDDrug]): DataFrame = {
    import partd.sparkSession.implicits._
    partd
      .map(p => (DrugNames.key(p.genericName), p.year, p.totalClaims))
      .toDF("rawName", "year", "totalClaims")
  }
}
