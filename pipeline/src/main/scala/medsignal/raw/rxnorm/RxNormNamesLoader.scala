package medsignal.raw.rxnorm

import medsignal.common.{Delta, Reject, Rejects, RunContext, StageResult, Tables}
import org.apache.spark.sql.functions.{count, lit}
import org.slf4j.LoggerFactory

/** A line of `RXNCONSO.RRF` after parsing, in a shape Spark can encode: exactly one of `row` and `error` is
  * set. `line` is the 1-based line number; the file has no header, so the first line is line 1.
  */
final case class ParsedName(line: Long, raw: String, row: Option[RxNormName], error: Option[String])

object ParsedName {
  def from(line: Long, raw: String, result: Either[String, RxNormName]): ParsedName = result match {
    case Right(row)   => ParsedName(line, raw, Some(row), None)
    case Left(reason) => ParsedName(line, raw, None, Some(reason))
  }
}

/** The `raw.rxnorm_names` part of the stage `raw.rxnorm`: every line of `RXNCONSO.RRF` becomes a row or a
  * reject. Nothing is filtered; the drug identity resolver chooses term types and sources.
  */
object RxNormNamesLoader {

  val FileName: String = "RXNCONSO.RRF"

  /** The `source` of rejects from both release files. */
  val Source: String = "rxnorm"

  private val log = LoggerFactory.getLogger("medsignal.raw.rxnorm.RxNormNamesLoader")

  /** Replaces the table with the names in `<rrfPath>/RXNCONSO.RRF`. */
  def load(rrfPath: String, ctx: RunContext): StageResult = {
    val spark = ctx.spark
    import spark.implicits._
    val runId = ctx.runId

    val parsed = spark.read
      .textFile(s"$rrfPath/$FileName")
      .rdd
      .zipWithIndex()
      .mapPartitions { lines =>
        val parse = RxConsoParser.parser() // built on the executor, once per partition
        lines.map { case (line, index) => ParsedName.from(index + 1, line, parse(line)) }
      }
      .toDS()
      .cache()

    try {
      val rows = parsed.flatMap(_.row)
      val rejects = parsed.flatMap(p => p.error.map(Reject(Source, FileName, p.line, p.raw, _, runId)))
      Delta.overwrite(rows, Tables.raw("rxnorm_names"))
      Rejects.write(rejects)

      // one pass: every line, the lines with a row, the lines with an error
      val (lines, read, rejected) =
        parsed.agg(count(lit(1)), count($"row"), count($"error")).as[(Long, Long, Long)].head()
      val result = StageResult(rowsIn = lines, rowsOut = read, rowsRejected = rejected)
      if (result.rowsIn != result.rowsOut + result.rowsRejected)
        throw new IllegalStateException(
          s"$FileName: ${result.rowsIn} lines but ${result.rowsOut} rows and ${result.rowsRejected} rejects"
        )

      log.info(s"$FileName: ${result.rowsIn} lines, ${result.rowsOut} rows, ${result.rowsRejected} rejects")
      val groups = rows.groupByKey(row => (row.tty, row.sab)).count().collect().toSeq
      log.info(s"rxnorm_names rows by tty: ${counts(groups.map { case ((tty, _), n) => tty -> n })}")
      log.info(s"rxnorm_names rows by sab: ${counts(groups.map { case ((_, sab), n) => sab -> n })}")
      result
    } finally parsed.unpersist()
  }

  /** "IN=5904, BN=4152": the total per key, largest first. */
  private def counts(pairs: Seq[(String, Long)]): String =
    pairs
      .groupMapReduce(_._1)(_._2)(_ + _)
      .toSeq
      .sortBy { case (key, n) => (-n, key) }
      .map { case (key, n) => s"$key=$n" }
      .mkString(", ")
}
