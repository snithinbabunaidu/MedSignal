package medsignal.publish

import medsignal.common.{Delta, RunContext}
import medsignal.signals.counts.{AdverseEventStat, EventCountsStage}
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.col

/** `adverse_event_stat`: the counts by quarter of the drug and reaction pairs that are signals. The counts of
  * every other pair stay in the result table.
  */
final class AdverseEventStatPublisher extends Publisher {

  val table: String = "adverse_event_stat"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS adverse_event_stat (
      |  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, quarter VARCHAR NOT NULL,
      |  cases BIGINT NOT NULL, serious_cases BIGINT NOT NULL, death_cases BIGINT NOT NULL,
      |  cumulative_cases BIGINT NOT NULL, PRIMARY KEY (rxcui, term, quarter))""".stripMargin
  )

  val columns: Seq[String] = AdverseEventStatPublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("rxcui", "term", "quarter")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    AdverseEventStatPublisher.scoped(
      Delta.read[AdverseEventStat](EventCountsStage.StatsPath),
      Delta.read[Signal](SignalPublisher.path)
    )
  }
}

object AdverseEventStatPublisher {

  val Names: Seq[(String, String)] = Seq(
    "rxcui" -> "rxcui",
    "term" -> "term",
    "quarter" -> "quarter",
    "cases" -> "cases",
    "seriousCases" -> "serious_cases",
    "deathCases" -> "death_cases",
    "cumulativeCases" -> "cumulative_cases"
  )

  def scoped(stats: Dataset[AdverseEventStat], signals: Dataset[Signal]): DataFrame =
    Publisher.renamed(
      stats.join(signals.select(col("rxcui"), col("term")), Seq("rxcui", "term"), "left_semi"),
      Names
    )
}
