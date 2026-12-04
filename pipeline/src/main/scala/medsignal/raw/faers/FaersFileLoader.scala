package medsignal.raw.faers

import scala.reflect.runtime.universe.TypeTag

import medsignal.common.{Reject, RunContext}
import org.apache.spark.rdd.RDD
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{count, lit}

/** "Row or error" for one line, in a shape Spark can encode (it has no encoder for `Either`). Exactly one of
  * `row` and `error` is set.
  *
  * @param line
  *   the 1-based physical line number in the file; a header is line 1
  * @param raw
  *   the line as it was read
  */
final case class NumberedParsed[T](line: Long, raw: String, row: Option[T], error: Option[String])

object NumberedParsed {
  def from[T](line: Long, raw: String, result: Either[String, T]): NumberedParsed[T] = result match {
    case Right(row)  => NumberedParsed(line, raw, Some(row), None)
    case Left(error) => NumberedParsed(line, raw, None, Some(error))
  }
}

/** How a file is laid out. */
sealed trait Layout

object Layout {

  /** A header on line 1, then one row per line. A blank line is a reject. */
  case object Table extends Layout

  /** One id per line and no header. Blank lines are not data: they are skipped and counted. A first line
    * without any digit is taken as a header and skipped too.
    */
  case object IdList extends Layout
}

/** Turns one FAERS file into rows and rejects. The only place in this package with untyped Spark code. */
object FaersFileLoader {

  /** The source name in rejects and in the run manifest, and the folder under `<dataDir>/raw`. */
  val Source: String = "faers"

  /** One file after parsing. `parsed` is persisted and `rows` and `rejects` read from it: write them, then
    * call `release`.
    */
  final case class Loaded[T](
      parsed: Dataset[NumberedParsed[T]],
      rows: Dataset[T],
      rejects: Dataset[Reject],
      count: FileCount
  ) {
    def release(): Unit = {
      parsed.unpersist()
      ()
    }
  }

  /** The data lines of a file, each with its 0-based position in the file.
    *
    * @param header
    *   the header line; empty for an id list
    * @param count
    *   the number of data lines, counted from the file and not from what the parser returned
    * @param blankSkipped
    *   blank lines left out of an id list
    */
  private[faers] final case class DataLines(
      header: String,
      lines: RDD[(String, Long)],
      count: Long,
      blankSkipped: Long
  )

  /** Reads `path` and parses every data line with the parser `mk(header, quarter)`.
    *
    * @param file
    *   the name written to rejects and counts, for example `2024Q3/DRUG.txt`
    * @param required
    *   the columns the header must have; a file without one of them fails as a whole
    */
  def load[T <: Product: TypeTag](
      path: String,
      file: String,
      quarter: String,
      table: String,
      layout: Layout,
      required: Seq[String],
      ctx: RunContext
  )(mk: (String, String) => String => Either[String, T]): Loaded[T] = {
    val spark = ctx.spark
    import spark.implicits._

    val data = dataLines(spark, path, file, layout, required)
    val header = data.header
    val parsed = data.lines
      .mapPartitions { it =>
        val parse = mk(header, quarter) // built on the executor, once per partition
        it.map { case (line, index) => NumberedParsed.from(index + 1, line, parse(line)) }
      }
      .toDS()
      .persist()

    // one pass over the parsed lines fills the cache and counts both sides
    val tally = parsed.select(count($"row"), count($"error")).head()
    val rows = parsed.where($"row".isNotNull).select($"row.*").as[T]
    val runId = ctx.runId
    val rejects = parsed
      .where($"error".isNotNull)
      .select(
        lit(Source).as("source"),
        lit(file).as("file"),
        $"line",
        $"raw",
        $"error".as("reason"),
        lit(runId).as("runId")
      )
      .as[Reject]

    Loaded(
      parsed,
      rows,
      rejects,
      FileCount(quarter, table, file, data.count, tally.getLong(0), tally.getLong(1), data.blankSkipped)
    )
  }

  /** Finds the header and the data lines. `zipWithIndex` follows file order, so index 0 is line 1. */
  private[faers] def dataLines(
      spark: SparkSession,
      path: String,
      file: String,
      layout: Layout,
      required: Seq[String]
  ): DataLines = {
    def fail(message: String): Nothing =
      throw new IllegalStateException(s"${FaersRawStage.Name}: $file: $message")

    val indexed = spark.read.textFile(path).rdd.zipWithIndex()
    val first = indexed.take(1).headOption.map(_._1)
    layout match {
      case Layout.Table =>
        val header = first.getOrElse(fail("the file is empty"))
        FaersLineParsers.missingColumns(header, required) match {
          case Left(message)                      => fail(message)
          case Right(missing) if missing.nonEmpty => fail(s"missing column ${missing.mkString(", ")}")
          case Right(_)                           => ()
        }
        DataLines(header, indexed.filter { case (_, index) => index > 0 }, indexed.count() - 1L, 0L)

      case Layout.IdList =>
        val hasHeader = first.exists(line => !FaersLineParsers.isBlank(line) && !line.exists(_.isDigit))
        val lines = indexed.filter { case (line, index) =>
          !FaersLineParsers.isBlank(line) && !(hasHeader && index == 0L)
        }
        val kept = lines.count()
        DataLines("", lines, kept, indexed.count() - kept - (if (hasHeader) 1L else 0L))
    }
  }
}
