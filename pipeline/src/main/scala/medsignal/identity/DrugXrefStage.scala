package medsignal.identity

import medsignal.common.{Cadence, Delta, RunContext, Stage, StageResult, Tables}
import medsignal.raw.faers.FaersDrug
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.{lit, nullif, row_number, sum, trim, udf}
import org.slf4j.LoggerFactory

/** Resolves the FAERS drug names that `clean.drug_xref` does not have yet.
  *
  * Resolution runs on distinct strings, never on the drug rows themselves. A string that did not resolve is
  * kept with method `none`; it is not a reject.
  */
final class DrugXrefStage extends Stage {

  val name: String = DrugIdentity.StageName

  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val changed = DrugIdentity.applyOverrides()
    val drug = Delta.read[FaersDrug](Tables.raw("faers_drug"))
    val resolution = DrugIdentity.resolveNew(DrugXrefStage.faersCandidates(drug))
    DrugXrefStage.log.info(
      s"$name: ${resolution.newStrings} new strings, ${resolution.rowsAppended} rows appended, " +
        s"$changed rows changed by overrides"
    )
    StageResult(resolution.newStrings, resolution.rowsAppended + changed, 0L)
  }
}

object DrugXrefStage {

  private val log = LoggerFactory.getLogger(classOf[DrugXrefStage])

  /** One candidate per FAERS name that the table does not have: the name's key and its most frequent
    * non-empty active-ingredient text (of two equally frequent, the first alphabetically).
    */
  def faersCandidates(drug: Dataset[FaersDrug])(implicit spark: SparkSession): Dataset[NameCandidate] = {
    import spark.implicits._

    val keyOf = udf((drugname: String, prodAi: String) => DrugIdentity.faersKey(drugname, Option(prodAi)))
    // the distinct (name, ingredient text) pairs first: millions of rows instead of tens of millions
    val pairs = drug
      .groupBy($"drugname", $"prod_ai")
      .count()
      .select(
        keyOf($"drugname", $"prod_ai").as("rawName"),
        nullif(trim($"prod_ai"), lit("")).as("prodAi"),
        $"count"
      )
      .where($"rawName" =!= "")
    val known = Delta.readOrEmpty[DrugXref](DrugIdentity.path).select($"rawName").distinct()
    val mostFrequent = Window
      .partitionBy($"rawName")
      .orderBy($"prodAi".isNull, $"mentions".desc, $"prodAi")
    pairs
      .join(known, Seq("rawName"), "left_anti")
      .groupBy($"rawName", $"prodAi")
      .agg(sum($"count").as("mentions"))
      .withColumn("rank", row_number().over(mostFrequent))
      .where($"rank" === 1)
      .select($"rawName", $"prodAi")
      .as[NameCandidate]
  }
}
