package medsignal.publish.exposure

import medsignal.advanced.exposure.{ExposureStage, SignalExposure}
import medsignal.common.{Delta, RunContext}
import medsignal.publish.{Publisher, SignalPublisher}
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, max, struct}

/** `signal_exposure`: for each signal, its reports per 100,000 Medicare Part D claims in the latest year that
  * has a row. The rate is empty when the drug had too few claims that year.
  *
  * `results.SignalExposure` is written by a phase 6 stage that a machine may not have run; the serving table
  * is then published empty. The year is published as `data_year`, because `year` means something in SQL.
  */
final class SignalExposurePublisher extends Publisher {

  val table: String = "signal_exposure"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS signal_exposure (
      |  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, data_year INT NOT NULL,
      |  reports_per_100k_claims DOUBLE PRECISION,
      |  PRIMARY KEY (rxcui, term))""".stripMargin
  )

  val columns: Seq[String] = SignalExposurePublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("rxcui", "term")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    SignalExposurePublisher.scoped(
      Publisher.optional[SignalExposure](ExposureStage.SignalExposurePath),
      Delta.read[Signal](SignalPublisher.path)
    )
  }
}

object SignalExposurePublisher {

  val Names: Seq[(String, String)] = Seq(
    "rxcui" -> "rxcui",
    "term" -> "term",
    "year" -> "data_year",
    "reportsPer100kClaims" -> "reports_per_100k_claims"
  )

  /** One row per signal: the latest year of the pair. A pair that is no longer in `results.Signal` is left
    * out, because the application could not show it.
    */
  def scoped(exposure: Dataset[SignalExposure], signals: Dataset[Signal]): DataFrame = {
    val latest = exposure
      .join(signals.select(col("rxcui"), col("term")), Seq("rxcui", "term"), "left_semi")
      .groupBy(col("rxcui"), col("term"))
      .agg(max(struct(col("year"), col("reportsPer100kClaims"))).as("latest"))
      .select(
        col("rxcui"),
        col("term"),
        col("latest.year").as("year"),
        col("latest.reportsPer100kClaims").as("reportsPer100kClaims")
      )
    Publisher.renamed(latest, Names)
  }
}
