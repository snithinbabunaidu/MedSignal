package medsignal.publish

import medsignal.common.{Delta, RunContext, Tables}
import medsignal.results.drug.Drug
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{DataFrame, Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, concat_ws}

/** `signal`: every row of `results.Signal`, which holds formulary drugs only. The publish fails when a signal
  * names a drug that `drug` will not hold, because the application could not show it.
  */
final class SignalPublisher extends Publisher {

  val table: String = "signal"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS signal (
      |  rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL,
      |  a BIGINT NOT NULL, b BIGINT NOT NULL, c BIGINT NOT NULL, d BIGINT NOT NULL,
      |  prr DOUBLE PRECISION, chi_square DOUBLE PRECISION, ror DOUBLE PRECISION,
      |  ror_lower DOUBLE PRECISION, ror_upper DOUBLE PRECISION,
      |  serious_share DOUBLE PRECISION, growth4q DOUBLE PRECISION, score DOUBLE PRECISION,
      |  first_flagged_quarter VARCHAR, indication_flag BOOLEAN NOT NULL, spike_flag BOOLEAN NOT NULL,
      |  labeled_status VARCHAR NOT NULL, deciding_set_id VARCHAR, deciding_version INT,
      |  passage VARCHAR, sections_searched VARCHAR NOT NULL, triage_status VARCHAR NOT NULL,
      |  PRIMARY KEY (rxcui, term))""".stripMargin,
    // the application lists signals by score; without this it reads and sorts the whole table per request
    "CREATE INDEX IF NOT EXISTS signal_score ON signal(score DESC NULLS LAST, rxcui, term)"
  )

  val columns: Seq[String] = SignalPublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("rxcui", "term")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val signals = Delta.read[Signal](SignalPublisher.path)
    val orphans = SignalPublisher.withoutDrug(signals, Delta.read[Drug](DrugPublisher.path))
    if (orphans.nonEmpty)
      throw new IllegalStateException(
        s"publish: ${orphans.length} drugs have signals but no formulary row in results.Drug: " +
          orphans.take(10).mkString(", ")
      )
    SignalPublisher.scoped(signals)
  }
}

object SignalPublisher {

  def path: String = Tables.results("Signal")

  /** `sectionsSearched` is not in this list: it is joined into one string. */
  val Names: Seq[(String, String)] = Seq(
    "rxcui" -> "rxcui",
    "term" -> "term",
    "a" -> "a",
    "b" -> "b",
    "c" -> "c",
    "d" -> "d",
    "prr" -> "prr",
    "chiSquare" -> "chi_square",
    "ror" -> "ror",
    "rorLower" -> "ror_lower",
    "rorUpper" -> "ror_upper",
    "seriousShare" -> "serious_share",
    "growth4q" -> "growth4q",
    "score" -> "score",
    "firstFlaggedQuarter" -> "first_flagged_quarter",
    "indicationFlag" -> "indication_flag",
    "spikeFlag" -> "spike_flag",
    "labeledStatus" -> "labeled_status",
    "decidingSetId" -> "deciding_set_id",
    "decidingVersion" -> "deciding_version",
    "passage" -> "passage",
    "sectionsSearched" -> "sections_searched",
    "triageStatus" -> "triage_status"
  )

  /** The section codes become one string joined by commas: arrays differ between H2 and PostgreSQL. */
  def scoped(signals: Dataset[Signal]): DataFrame =
    Publisher.renamed(signals.withColumn("sectionsSearched", concat_ws(",", col("sectionsSearched"))), Names)

  /** The drugs of `signals` that have no formulary row in `drugs`, in ascending order. */
  def withoutDrug(signals: Dataset[Signal], drugs: Dataset[Drug]): Seq[String] = {
    import signals.sparkSession.implicits._
    signals
      .select(col("rxcui"))
      .distinct()
      .join(drugs.filter(_.onFormulary).select(col("rxcui")), Seq("rxcui"), "left_anti")
      .as[String]
      .collect()
      .toSeq
      .sorted
  }
}
