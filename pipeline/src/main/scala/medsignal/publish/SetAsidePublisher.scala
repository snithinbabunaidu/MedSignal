package medsignal.publish

import medsignal.common.RunContext
import medsignal.signals.counts.{EventCountsStage, SetAsidePair}
import org.apache.spark.sql.{DataFrame, SparkSession}

/** `set_aside`: per formulary drug and reaction, the cases the counts leave out. */
final class SetAsidePublisher extends Publisher {

  val table: String = "set_aside"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS set_aside (
      |  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, cases BIGINT NOT NULL,
      |  PRIMARY KEY (rxcui, term))""".stripMargin
  )

  val columns: Seq[String] = Seq("rxcui", "term", "cases")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    Publisher.optional[SetAsidePair](EventCountsStage.SetAsidePath).select("rxcui", "term", "cases")
  }
}
