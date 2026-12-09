package medsignal.publish

import medsignal.common.{Delta, RunContext, Tables}
import medsignal.results.drug.Drug
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}

/** `drug`: the formulary drugs of `results.Drug`. */
final class DrugPublisher extends Publisher {

  val table: String = "drug"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS drug (
      |  rxcui VARCHAR PRIMARY KEY, name VARCHAR NOT NULL, drug_class VARCHAR, on_formulary BOOLEAN NOT NULL)""".stripMargin
  )

  val columns: Seq[String] = DrugPublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("rxcui")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    DrugPublisher.scoped(Delta.read[Drug](DrugPublisher.path))
  }
}

object DrugPublisher {

  def path: String = Tables.results("Drug")

  val Names: Seq[(String, String)] =
    Seq("rxcui" -> "rxcui", "name" -> "name", "drugClass" -> "drug_class", "onFormulary" -> "on_formulary")

  def scoped(drugs: Dataset[Drug]): DataFrame = Publisher.renamed(drugs.filter(_.onFormulary), Names)
}
