package medsignal.publish

import medsignal.common.RunContext
import medsignal.signals.flags.{PairFlag, PairFlagStage}
import org.apache.spark.sql.{DataFrame, SparkSession}
import org.apache.spark.sql.functions.col

/** `pair_flag`: the signals that are shown but not ranked. */
final class PairFlagPublisher extends Publisher {

  val table: String = "pair_flag"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS pair_flag (
      |  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, single_sender VARCHAR, copy_share DOUBLE PRECISION,
      |  PRIMARY KEY (rxcui, term))""".stripMargin
  )

  val columns: Seq[String] = Seq("rxcui", "term", "single_sender", "copy_share")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    Publisher
      .optional[PairFlag](PairFlagStage.Path)
      .select(
        col("rxcui"),
        col("term"),
        col("singleSender").as("single_sender"),
        col("copyShare").as("copy_share")
      )
  }
}
