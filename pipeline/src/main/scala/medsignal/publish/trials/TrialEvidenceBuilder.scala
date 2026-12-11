package medsignal.publish.trials

import medsignal.raw.trials.TrialAdverseEvent
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{Column, Dataset}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.{
  broadcast,
  col,
  count_distinct,
  max,
  regexp_replace,
  row_number,
  sum,
  trim,
  udf,
  upper,
  when
}

/** Builds `results.TrialEvidence` from `raw.trial_adverse_event`. */
object TrialEvidenceBuilder {

  /** As FAERS terms are: trimmed, upper case, runs of white space as one space. */
  def normalized(term: Column): Column = upper(regexp_replace(trim(term), "\\s+", " "))

  private val britishSpelling = udf((term: String) => Spelling.british(term))

  /** Each term in the British spelling of FAERS ([[Spelling]]) where that spelling is a known FAERS term, so
    * that DIARRHEA meets DIARRHOEA; other terms as they are. With no known terms, every term as it is.
    */
  def spelled(
      rows: org.apache.spark.sql.DataFrame,
      known: Option[Dataset[String]]
  ): org.apache.spark.sql.DataFrame =
    known match {
      case None        => rows
      case Some(terms) =>
        val k = terms.toDF("_known").distinct()
        rows
          .withColumn("_british", britishSpelling(col("term")))
          .join(broadcast(k), col("_british") === col("_known"), "left")
          .withColumn("term", when(col("_known").isNotNull, col("_british")).otherwise(col("term")))
          .drop("_british", "_known")
    }

  /** Rows the evidence can use: a resolved `rxcui` and someone at risk. */
  private def usable(events: Dataset[TrialAdverseEvent]): Dataset[TrialAdverseEvent] =
    events.filter(col("rxcui").isNotNull && col("atRisk") > 0)

  /** Rows without an `rxcui`: counted, not rejected (contracts.md decision 18). */
  def withoutRxcui(events: Dataset[TrialAdverseEvent]): Long = events.filter(col("rxcui").isNull).count()

  /** One row per drug and reaction.
    *
    * Raw keeps a serious and an "other" row for the same trial, arm and term, so these are first reduced to
    * one row per arm (`nctId`, `intervention`), taking the larger counts, and serious when either row is.
    */
  def build(
      events: Dataset[TrialAdverseEvent],
      known: Option[Dataset[String]] = None
  ): Dataset[TrialEvidence] = {
    import events.sparkSession.implicits._
    val perArm = spelled(usable(events).withColumn("term", normalized(col("term"))), known)
      .groupBy(col("nctId"), col("intervention"), col("rxcui"), col("term"))
      .agg(
        max(col("affected")).as("affected"),
        max(col("atRisk")).as("atRisk"),
        max(col("serious").cast("int")).as("serious")
      )
    val perTrial = perArm
      .groupBy(col("rxcui"), col("term"), col("nctId"))
      .agg(sum(col("affected")).as("affected"))
    val example = perTrial
      .withColumn(
        "n",
        row_number().over(Window.partitionBy("rxcui", "term").orderBy(col("affected").desc, col("nctId").asc))
      )
      .filter(col("n") === 1)
      .select(col("rxcui"), col("term"), col("nctId").as("exampleNctId"))
    perArm
      .groupBy(col("rxcui"), col("term"))
      .agg(
        count_distinct(col("nctId")).as("trials"),
        sum(col("affected")).as("affected"),
        sum(col("atRisk")).as("atRisk"),
        count_distinct(when(col("serious") === 1, col("nctId"))).as("seriousTrials")
      )
      .join(example, Seq("rxcui", "term"))
      .select("rxcui", "term", "trials", "affected", "atRisk", "seriousTrials", "exampleNctId")
      .as[TrialEvidence]
  }

  /** The share of signals with evidence, and of evidence terms that are FAERS terms. */
  def matchRate(evidence: Dataset[TrialEvidence], signals: Dataset[Signal]): MatchRate = {
    val pairs = signals.select(col("rxcui"), col("term")).distinct()
    val withEvidence =
      pairs.join(evidence.select(col("rxcui"), col("term")), Seq("rxcui", "term"), "left_semi")
    val terms = evidence.select(col("term")).distinct()
    val matched = terms.join(signals.select(col("term")).distinct(), Seq("term"), "left_semi")
    MatchRate(pairs.count(), withEvidence.count(), terms.count(), matched.count())
  }
}
