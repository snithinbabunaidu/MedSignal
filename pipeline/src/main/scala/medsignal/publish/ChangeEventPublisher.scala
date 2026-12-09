package medsignal.publish

import medsignal.changes.{ChangeEvent, ChangeEventStage}
import medsignal.common.{Delta, RunContext, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{broadcast, col}

/** `change_event`: the changes that name a formulary drug or no drug at all. `before` and `after` are
  * published as `before_value` and `after_value`.
  */
final class ChangeEventPublisher extends Publisher {

  val table: String = "change_event"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS change_event (
      |  run_date DATE NOT NULL, kind VARCHAR NOT NULL, object_key VARCHAR NOT NULL,
      |  rxcui VARCHAR, before_value VARCHAR, after_value VARCHAR,
      |  PRIMARY KEY (run_date, kind, object_key))""".stripMargin,
    "CREATE INDEX IF NOT EXISTS change_event_run_date ON change_event(run_date)"
  )

  val columns: Seq[String] = ChangeEventPublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("run_date", "kind", "object_key")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    ChangeEventPublisher.scoped(
      Publisher.optional[ChangeEvent](ChangeEventStage.path),
      Delta.read[FormularyDrug](Tables.raw("formulary"))
    )
  }
}

object ChangeEventPublisher {

  val Names: Seq[(String, String)] = Seq(
    "runDate" -> "run_date",
    "kind" -> "kind",
    "objectKey" -> "object_key",
    "rxcui" -> "rxcui",
    "before" -> "before_value",
    "after" -> "after_value"
  )

  def scoped(events: Dataset[ChangeEvent], formulary: Dataset[FormularyDrug]): DataFrame = {
    val listed = broadcast(formulary.select(col("rxcui").as("listed")))
    Publisher.renamed(
      events
        .join(listed, col("rxcui") === col("listed"), "left")
        .filter(col("rxcui").isNull || col("listed").isNotNull),
      Names
    )
  }
}
