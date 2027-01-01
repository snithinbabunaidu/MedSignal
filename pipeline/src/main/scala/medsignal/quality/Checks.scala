package medsignal.quality

import java.sql.Timestamp
import java.time.{LocalDate, YearMonth}
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

import scala.util.Try

import medsignal.common.RunMetric
import org.apache.spark.sql.{DataFrame, Dataset}
import org.apache.spark.sql.functions.{col, count, lit, max, struct, sum, when}
import org.apache.spark.sql.types.{ArrayType, DataType, MapType, StructField, StructType}

/** One row of `extraction_score`, reduced to what the extraction check reads. */
final case class Score(precision: Double, recall: Double, regressed: Boolean, scoredAt: Timestamp)

/** One row of `ai_score`, reduced to what the AI check reads. */
final case class AiScoreRow(
    model: String,
    promptVersion: Int,
    checkedSet: String,
    precision: Double,
    recall: Double,
    scoredAt: Timestamp
)

/** The seven kinds of check. Each takes plain inputs (a dataset, numbers, limits) and returns result rows;
  * none of them writes anything or knows about the stage. An input that is not there yet gives `skipped`.
  */
object Checks {

  val Schema: String = "schema"
  val RowCount: String = "row_count"
  val Rejects: String = "rejects"
  val Freshness: String = "freshness"
  val Keys: String = "keys"
  val Extraction: String = "extraction"
  val AiReader: String = "ai_reader"

  /** The checks made on every listed table. */
  val perTable: Seq[String] = Seq(Schema, RowCount, Keys)

  val MetricsTable: String = "run_metrics"
  val ScoreTable: String = "extraction_score"
  val AiReadTable: String = "ai_section_read"
  val AiScoreTable: String = "ai_score"

  // ---- schema

  /** Passes when the table's column names and data types equal the case class's, ignoring column order and
    * nullability. `observed` is the number of columns that differ.
    */
  def schema(
      run: CheckRun,
      table: String,
      actual: StructType,
      expected: Either[String, StructType]
  ): Seq[CheckResult] =
    expected match {
      case Left(reason)  => Seq(run.skipped(Schema, table, reason))
      case Right(wanted) =>
        val differences = schemaDifferences(actual, wanted)
        val message =
          if (differences.isEmpty) s"${plural(wanted.length, "column")} match the case class"
          else {
            val verb = if (differences.length == 1) "differs" else "differ"
            s"${plural(differences.length, "column")} $verb (allowed 0): ${differences.mkString("; ")}"
          }
        Seq(run.judged(Schema, table, differences.isEmpty, differences.length.toDouble, 0.0, message))
    }

  /** One sentence per column that is missing, unexpected or of another type. Empty when the schemas agree. */
  def schemaDifferences(actual: StructType, expected: StructType): Seq[String] = {
    val have = actual.fields.map(f => f.name -> relaxed(f.dataType)).toMap
    val want = expected.fields.map(f => f.name -> relaxed(f.dataType)).toMap
    val missing = (want.keySet -- have.keySet).toSeq.sorted.map(name => s"$name is missing")
    val unexpected = (have.keySet -- want.keySet).toSeq.sorted.map(name => s"$name is not in the case class")
    val retyped = (want.keySet & have.keySet).toSeq.sorted.collect {
      case name if have(name) != want(name) =>
        s"$name is ${have(name).simpleString}, expected ${want(name).simpleString}"
    }
    missing ++ unexpected ++ retyped
  }

  /** The same type with every part nullable and no field metadata. */
  private def relaxed(dataType: DataType): DataType = dataType match {
    case s: StructType =>
      StructType(s.fields.map(f => StructField(f.name, relaxed(f.dataType), nullable = true)))
    case a: ArrayType => ArrayType(relaxed(a.elementType), containsNull = true)
    case m: MapType   => MapType(relaxed(m.keyType), relaxed(m.valueType), valueContainsNull = true)
    case other        => other
  }

  // ---- row count

  /** Passes when `previous * (1 - maxDropShare) <= now <= previous * (1 + maxGrowthShare)`. `observed` is the
    * row count, which is what the next run reads back as its previous value. With no previous count, or a
    * previous count of zero, there is nothing to compare and the check passes. A table in `limits.appendOnly`
    * passes when `previous <= now`: it has no growth limit, and one lost row fails it.
    */
  def rowCount(
      run: CheckRun,
      table: String,
      now: Long,
      previous: Option[Double],
      limits: RowCountLimits
  ): Seq[CheckResult] = {
    val observed = Some(now.toDouble)
    val result = previous match {
      case None => run.pass(RowCount, table, observed, None, s"${plural(now, "row")}, no previous count")
      case Some(before) if before <= 0.0 =>
        run.pass(RowCount, table, observed, None, s"${plural(now, "row")}, the previous count was 0")
      case Some(before) if limits.appendOnly.contains(table) =>
        if (now < before)
          run.fail(
            RowCount,
            table,
            observed,
            Some(before),
            s"${plural(now, "row")}, ${percent((before - now) / before)} fewer than the previous " +
              s"${number(before)} (append-only table, no drop allowed)"
          )
        else
          run.pass(
            RowCount,
            table,
            observed,
            Some(before),
            s"${plural(now, "row")}, previous ${number(before)} (append-only table, no growth limit)"
          )
      case Some(before) =>
        val lowest = before * (1.0 - limits.maxDropShare)
        val highest = before * (1.0 + limits.maxGrowthShare)
        val change = percent(math.abs(now - before) / before)
        if (now < lowest)
          run.fail(
            RowCount,
            table,
            observed,
            Some(lowest),
            s"${plural(now, "row")}, $change fewer than the previous ${number(before)} " +
              s"(allowed drop ${percent(limits.maxDropShare)})"
          )
        else if (now > highest)
          run.fail(
            RowCount,
            table,
            observed,
            Some(highest),
            s"${plural(now, "row")}, $change more than the previous ${number(before)} " +
              s"(allowed growth ${percent(limits.maxGrowthShare)})"
          )
        else
          run.pass(
            RowCount,
            table,
            observed,
            Some(if (now < before) lowest else highest),
            s"${plural(now, "row")}, previous ${number(before)} " +
              s"(allowed ${number(lowest)} to ${number(highest)})"
          )
    }
    Seq(result)
  }

  /** For each table, `observed` of its newest `row_count` row from an earlier run. Reading this stage's own
    * results means no other task's table layout is assumed.
    */
  def previousRowCounts(history: Dataset[CheckResult], runId: String): Map[String, Double] = {
    val spark = history.sparkSession
    import spark.implicits._
    history
      .filter(col("check") === RowCount && col("runId") =!= runId && col("observed").isNotNull)
      .groupBy(col("target"))
      .agg(max(struct(col("checkedAt"), col("observed"))).as("newest"))
      .select(col("target"), col("newest.observed"))
      .as[(String, Double)]
      .collect()
      .toMap
  }

  // ---- rejects

  /** For each stage of this run that read at least one row: passes when `rowsRejected / rowsIn` is at most
    * the stage's limit. `observed` is that share.
    */
  def rejects(run: CheckRun, metrics: Dataset[RunMetric], limits: RejectLimits): Seq[CheckResult] = {
    val counts = metrics
      .filter(col("runId") === run.runId && col("rowsIn") > 0)
      .collect()
      .toSeq
      .groupBy(_.stage)
      .map { case (stage, rows) => (stage, rows.map(_.rowsIn).sum, rows.map(_.rowsRejected).sum) }
      .toSeq
      .sortBy(_._1)

    if (counts.isEmpty) Seq(run.skipped(Rejects, MetricsTable, "no stage of this run read any rows"))
    else
      counts.map { case (stage, rowsIn, rowsRejected) =>
        val share = rowsRejected.toDouble / rowsIn
        val allowed = limits.allowed(stage)
        run.judged(
          Rejects,
          stage,
          share <= allowed,
          share,
          allowed,
          s"${percent(share)} of ${plural(rowsIn, "row")} rejected (allowed ${percent(allowed)})"
        )
      }
  }

  // ---- freshness

  /** For each stage in `maxAgeDays`: passes when its newest `newestSourceDate`, over every run, is at most
    * that many days before `runDate`. `observed` is the age in days. A stage that never recorded a date is
    * skipped; a date that cannot be read is a failure, because the check can then never run.
    */
  def freshness(
      run: CheckRun,
      metrics: Dataset[RunMetric],
      maxAgeDays: Map[String, Int],
      runDate: LocalDate
  ): Seq[CheckResult] =
    if (maxAgeDays.isEmpty) Seq.empty
    else {
      val spark = metrics.sparkSession
      import spark.implicits._
      val newest = metrics
        .filter(col("newestSourceDate").isNotNull && col("stage").isin(maxAgeDays.keys.toSeq: _*))
        .groupBy(col("stage"))
        .agg(max(col("newestSourceDate")))
        .as[(String, String)]
        .collect()
        .toMap

      maxAgeDays.toSeq.sortBy(_._1).map { case (stage, limit) =>
        newest.get(stage) match {
          case None       => run.skipped(Freshness, stage, "no source date is recorded for this stage")
          case Some(text) =>
            sourceDate(text) match {
              case None =>
                run.fail(
                  Freshness,
                  stage,
                  None,
                  Some(limit.toDouble),
                  s"cannot read the newest source date '$text' (expected yyyy-MM-dd, yyyyMMdd or a quarter)"
                )
              case Some(date) =>
                val age = ChronoUnit.DAYS.between(date, runDate)
                run.judged(
                  Freshness,
                  stage,
                  age <= limit,
                  age.toDouble,
                  limit.toDouble,
                  s"newest source date $date is ${plural(age, "day")} old (allowed $limit)"
                )
            }
        }
      }
    }

  private val Quarter = """(\d{4})Q([1-4])""".r

  /** `2024-09-30` (anything after the date is ignored), `20240930`, or `2024Q3`, read as its last day. */
  def sourceDate(text: String): Option[LocalDate] = {
    val trimmed = text.trim
    trimmed match {
      case Quarter(year, quarter) => Some(YearMonth.of(year.toInt, quarter.toInt * 3).atEndOfMonth())
      case _                      =>
        Try(LocalDate.parse(trimmed.take(10))).toOption
          .orElse(Try(LocalDate.parse(trimmed, DateTimeFormatter.BASIC_ISO_DATE)).toOption)
    }
  }

  // ---- keys

  /** Passes when no value of the key columns appears on more than one row. `observed` is the number of key
    * values that do. A key column that the table does not have is a failure.
    */
  def keys(run: CheckRun, table: String, rows: DataFrame, keys: Seq[String]): Seq[CheckResult] = {
    val absent = keys.filterNot(rows.columns.contains)
    val result =
      if (keys.isEmpty) run.skipped(Keys, table, "no key columns are configured")
      else if (absent.nonEmpty)
        run.fail(Keys, table, None, Some(0.0), s"key columns not in the table: ${absent.mkString(", ")}")
      else {
        val duplicated = rows
          .groupBy(keys.map(key => col(s"`$key`")): _*)
          .agg(count(lit(1)).as("rowsWithKey"))
          .filter(col("rowsWithKey") > 1)
          .count()
        run.judged(
          Keys,
          table,
          duplicated == 0L,
          duplicated.toDouble,
          0.0,
          s"${plural(duplicated, "duplicated key")} (allowed 0)"
        )
      }
    Seq(result)
  }

  // ---- extraction

  private val ScoreColumns: Seq[String] = Seq("precision", "recall", "regressed", "scoredAt")

  /** Reads `extraction_score` by column name, so that this package does not depend on the task that writes
    * it, then judges with `extractionOf`. No table gives `skipped`; a table without the four columns is a
    * failure.
    */
  def extraction(run: CheckRun, scores: Option[DataFrame], limits: ExtractionLimits): Seq[CheckResult] =
    scores match {
      case None        => Seq(run.skipped(Extraction, ScoreTable, s"table $ScoreTable does not exist"))
      case Some(table) =>
        val absent = ScoreColumns.filterNot(table.columns.contains)
        if (absent.nonEmpty)
          Seq(
            run.fail(
              Extraction,
              ScoreTable,
              None,
              None,
              s"columns not in $ScoreTable: ${absent.mkString(", ")}"
            )
          )
        else {
          val spark = table.sparkSession
          import spark.implicits._
          val rows = table
            .select(
              col("precision").cast("double").as("precision"),
              col("recall").cast("double").as("recall"),
              col("regressed").cast("boolean").as("regressed"),
              col("scoredAt").cast("timestamp").as("scoredAt")
            )
            .na
            .drop()
            .as[Score]
            .collect()
            .toSeq
          extractionOf(run, rows, limits)
        }
    }

  /** The newest score must have precision and recall not below the last accepted score minus `tolerance`. The
    * last accepted score is the newest earlier one with `regressed = false`; when there is none, the two
    * floors apply as they are. One result per measure; `observed` is the score, `threshold` the lowest
    * allowed.
    */
  def extractionOf(run: CheckRun, scores: Seq[Score], limits: ExtractionLimits): Seq[CheckResult] =
    scores.sortBy(score => -score.scoredAt.getTime) match {
      case Seq()                     => Seq(run.skipped(Extraction, ScoreTable, "no score is recorded"))
      case Seq(newest, earlier @ _*) =>
        val accepted = earlier.find(score => !score.regressed)
        def measure(name: String, value: Score => Double, floor: Double): CheckResult = {
          val (lowest, basis) = accepted match {
            case Some(score) =>
              (
                value(score) - limits.tolerance,
                s"last accepted ${number(value(score))}, tolerance ${number(limits.tolerance)}"
              )
            case None => (floor, "the floor, no earlier accepted score")
          }
          val observed = value(newest)
          val ok = observed >= lowest
          val message =
            if (ok) s"$name ${number(observed)} (at least ${number(lowest)}: $basis)"
            else s"$name ${number(observed)} is below ${number(lowest)} ($basis)"
          run.judged(Extraction, s"$ScoreTable.$name", ok, observed, lowest, message)
        }
        Seq(
          measure("precision", _.precision, limits.minPrecision),
          measure("recall", _.recall, limits.minRecall)
        )
    }

  // ---- AI second reader

  /** Warns, and never fails: the second reader changes no signal. `reads` is `ai_section_read` and `scores`
    * is `ai_score`, read by column name.
    */
  def ai(
      run: CheckRun,
      reads: Option[DataFrame],
      scores: Option[DataFrame],
      limits: AiLimits
  ): Seq[CheckResult] =
    aiReads(run, reads, limits) ++ aiScores(run, scores, limits)

  private def aiReads(run: CheckRun, reads: Option[DataFrame], limits: AiLimits): Seq[CheckResult] =
    reads match {
      case None        => Seq(run.skipped(AiReader, AiReadTable, s"table $AiReadTable does not exist"))
      case Some(table) =>
        val totals = table
          .agg(
            sum(col("claims")).cast("long"),
            sum(col("quotesMissing")).cast("long"),
            sum(when(col("status") === "failed", 1).otherwise(0)).cast("long")
          )
          .head()
        def total(i: Int): Long = if (totals.isNullAt(i)) 0L else totals.getLong(i)
        val (claims, missing, failed) = (total(0), total(1), total(2))
        def warned(ok: Boolean, target: String, observed: Double, threshold: Double, message: String) =
          if (ok) run.pass(AiReader, target, Some(observed), Some(threshold), message)
          else run.warn(AiReader, target, Some(observed), Some(threshold), message)
        val quotes =
          if (claims == 0L)
            run.skipped(AiReader, s"$AiReadTable.quotes_missing", "the second reader has made no claim")
          else {
            val share = missing.toDouble / claims
            warned(
              share <= limits.maxQuotesMissingShare,
              s"$AiReadTable.quotes_missing",
              share,
              limits.maxQuotesMissingShare,
              s"$missing of ${plural(claims, "claim")} quote words that are not in the label " +
                s"(${percent(share)}, allowed ${percent(limits.maxQuotesMissingShare)})"
            )
          }
        val failures = warned(
          failed <= limits.maxFailedSections,
          s"$AiReadTable.failed",
          failed.toDouble,
          limits.maxFailedSections.toDouble,
          s"${plural(failed, "section")} without a usable answer (allowed ${limits.maxFailedSections})"
        )
        Seq(quotes, failures)
    }

  private def aiScores(run: CheckRun, scores: Option[DataFrame], limits: AiLimits): Seq[CheckResult] =
    scores match {
      case None        => Seq(run.skipped(AiReader, AiScoreTable, s"table $AiScoreTable does not exist"))
      case Some(table) =>
        val spark = table.sparkSession
        import spark.implicits._
        val rows = table
          .select("model", "promptVersion", "checkedSet", "precision", "recall", "scoredAt")
          .as[AiScoreRow]
          .collect()
          .toSeq
        aiScoresOf(run, rows, limits)
    }

  /** For each checked set, the newest score against that of the model and prompt scored before it. */
  def aiScoresOf(run: CheckRun, scores: Seq[AiScoreRow], limits: AiLimits): Seq[CheckResult] =
    if (scores.isEmpty) Seq(run.skipped(AiReader, AiScoreTable, "no score is recorded"))
    else
      scores.groupBy(_.checkedSet).toSeq.sortBy(_._1).flatMap { case (set, rows) =>
        val newestFirst = rows.sortBy(-_.scoredAt.getTime)
        val newest = newestFirst.head
        val before =
          newestFirst.find(r => r.model != newest.model || r.promptVersion != newest.promptVersion)
        def measure(name: String, value: AiScoreRow => Double): CheckResult = {
          val target = s"$AiScoreTable.$set.$name"
          val observed = value(newest)
          before match {
            case None =>
              run.skipped(AiReader, target, s"$name ${number(observed)}, no earlier model or prompt")
            case Some(earlier) =>
              val lowest = value(earlier) - limits.scoreTolerance
              val basis =
                s"${earlier.model} prompt ${earlier.promptVersion} had ${number(value(earlier))}, " +
                  s"tolerance ${number(limits.scoreTolerance)}"
              if (observed >= lowest)
                run.pass(
                  AiReader,
                  target,
                  Some(observed),
                  Some(lowest),
                  s"$name ${number(observed)} ($basis)"
                )
              else
                run.warn(
                  AiReader,
                  target,
                  Some(observed),
                  Some(lowest),
                  s"$name ${number(observed)} is below ${number(lowest)} ($basis)"
                )
          }
        }
        Seq(measure("precision", _.precision), measure("recall", _.recall))
      }

  // ---- wording

  private def plural(n: Long, noun: String): String = if (n == 1L) s"1 $noun" else s"$n ${noun}s"

  /** At most four decimal places, no trailing zeros. */
  private def number(value: Double, places: Int = 4): String =
    if (value.isNaN || value.isInfinite) value.toString
    else
      BigDecimal(value)
        .setScale(places, BigDecimal.RoundingMode.HALF_UP)
        .bigDecimal
        .stripTrailingZeros
        .toPlainString

  private def percent(share: Double): String = s"${number(share * 100.0, 2)}%"
}
