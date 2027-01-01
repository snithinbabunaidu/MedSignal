package medsignal.publish

import medsignal.common.RunContext
import medsignal.signals.priority.{Priority, PriorityStage}
import org.apache.spark.sql.{DataFrame, SparkSession}

/** `signal_priority`: the tier of each signal that can be queued, and whether it is on the queue. */
final class PriorityPublisher extends Publisher {

  val table: String = "signal_priority"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS signal_priority (
      |  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, tier INT NOT NULL, queued BOOLEAN NOT NULL,
      |  PRIMARY KEY (rxcui, term))""".stripMargin
  )

  val columns: Seq[String] = Seq("rxcui", "term", "tier", "queued")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    Publisher.optional[Priority](PriorityStage.Path).select("rxcui", "term", "tier", "queued")
  }
}
