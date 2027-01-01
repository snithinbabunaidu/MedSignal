package medsignal.publish

import medsignal.common.RunContext
import medsignal.signals.counts.{EventCountsStage, SetAsideTotal}
import org.apache.spark.sql.{DataFrame, SparkSession}

/** `set_aside_total`: how many cases the counts leave out in all, by reason. */
final class SetAsideTotalPublisher extends Publisher {

  val table: String = "set_aside_total"

  val ddl: Seq[String] = Seq(
    "CREATE TABLE IF NOT EXISTS set_aside_total (reason VARCHAR PRIMARY KEY, cases BIGINT NOT NULL)"
  )

  val columns: Seq[String] = Seq("reason", "cases")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    Publisher.optional[SetAsideTotal](EventCountsStage.SetAsideTotalPath).select("reason", "cases")
  }
}
