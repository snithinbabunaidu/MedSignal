package medsignal.raw.faers

import java.nio.file.{Files, Paths}

import cats.kernel.CommutativeMonoid
import cats.syntax.all._
import medsignal.common.{Delta, Reject, RunMetric, Settings, SparkSessions, Tables}
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.{col, explode, regexp_replace, split}

/** What happened to the data lines of one file.
  *
  * @param file
  *   for example `2024Q3/DRUG.txt`
  * @param linesIn
  *   data lines: every line but the header, and for a deleted-case list every line that is not blank
  * @param blankSkipped
  *   blank lines of a deleted-case list, which are not data lines
  */
final case class FileCount(
    quarter: String,
    table: String,
    file: String,
    linesIn: Long,
    rows: Long,
    rejects: Long,
    blankSkipped: Long = 0L
) {

  /** Every data line is a row or a reject. */
  def balanced: Boolean = linesIn == rows + rejects
}

/** Sums of file counts. */
final case class LineTotals(linesIn: Long, rows: Long, rejects: Long, blankSkipped: Long) {
  def balanced: Boolean = linesIn == rows + rejects

  /** Rejects as a share of data lines; 0 for no lines. */
  def rejectRate: Double = if (linesIn == 0L) 0.0 else rejects.toDouble / linesIn.toDouble
}

object LineTotals {

  def of(count: FileCount): LineTotals =
    LineTotals(count.linesIn, count.rows, count.rejects, count.blankSkipped)

  implicit val monoid: CommutativeMonoid[LineTotals] = new CommutativeMonoid[LineTotals] {
    val empty: LineTotals = LineTotals(0L, 0L, 0L, 0L)

    def combine(x: LineTotals, y: LineTotals): LineTotals =
      LineTotals(
        x.linesIn + y.linesIn,
        x.rows + y.rows,
        x.rejects + y.rejects,
        x.blankSkipped + y.blankSkipped
      )
  }
}

/** One reason for rejecting lines of one table, with how many lines had it. */
final case class ReasonCount(table: String, reason: String, lines: Long)

/** The accounting behind acceptance criterion 1: for every file, lines in equals rows loaded plus rows
  * rejected.
  *
  * The stage checks each file with `check` while it loads. `audit` repeats the comparison afterwards from
  * what is stored: it counts the lines of the files again and compares them with the rows in the raw tables
  * and the rejects of one run.
  */
object FaersAccounting {

  def check(count: FileCount): Either[String, FileCount] =
    Either.cond(
      count.balanced,
      count,
      s"${count.file}: ${count.linesIn} data lines, but ${count.rows} rows + ${count.rejects} rejects = " +
        s"${count.rows + count.rejects}"
    )

  def totals(counts: Seq[FileCount]): LineTotals = counts.map(LineTotals.of).toList.combineAll

  /** Totals per table, in the order the tables first appear. */
  def byTable(counts: Seq[FileCount]): Seq[(String, LineTotals)] =
    counts.map(_.table).distinct.map(table => table -> totals(counts.filter(_.table == table)))

  /** One line per file, as a Markdown table. */
  def markdown(counts: Seq[FileCount]): String = {
    val head = Seq(
      "| Quarter | Table | File | Lines | Rows | Rejects | Lines = rows + rejects |",
      "|---|---|---|---|---|---|---|"
    )
    val body = counts.map { c =>
      s"| ${c.quarter} | ${c.table} | ${c.file} | ${c.linesIn} | ${c.rows} | ${c.rejects} | ${yesNo(c.balanced)} |"
    }
    (head ++ body).mkString("\n")
  }

  /** One line per table and one for everything, as a Markdown table. */
  def totalsMarkdown(counts: Seq[FileCount]): String = {
    val head = Seq(
      "| Table | Files | Lines | Rows | Rejects | Reject rate | Lines = rows + rejects |",
      "|---|---|---|---|---|---|---|"
    )
    def line(name: String, files: Int, t: LineTotals): String =
      f"| $name | $files | ${t.linesIn} | ${t.rows} | ${t.rejects} | ${t.rejectRate * 100}%.5f%% | ${yesNo(t.balanced)} |"
    val body = byTable(counts).map { case (table, t) => line(table, counts.count(_.table == table), t) }
    (head ++ body :+ line("all", counts.length, totals(counts))).mkString("\n")
  }

  /** Counts from what is stored: for every quarter folder and table, the data lines of the file or files
    * counted again, the rows of that quarter in the raw table, and the rejects `runId` wrote for them. It is
    * meaningful for a run that loaded every quarter on disk (a full run).
    */
  def audit(runId: String)(implicit spark: SparkSession): Seq[FileCount] = {
    import spark.implicits._

    val root = Paths.get(Settings.rawDir(FaersFileLoader.Source))
    val quarters = FaersRawStage.quartersOnDisk(root)
    val rejected: Map[String, Long] = Delta
      .readOrEmpty[Reject](Tables.ops("rejects"))
      .filter($"source" === FaersFileLoader.Source && $"runId" === runId)
      .groupBy($"file")
      .count()
      .as[(String, Long)]
      .collect()
      .toMap

    FaersRawStage.AllTables.flatMap { table =>
      val path = Tables.raw(table.name)
      val stored: Map[String, Long] =
        if (!Delta.exists(path)) Map.empty
        else
          spark.read.format("delta").load(path).groupBy($"quarter").count().as[(String, Long)].collect().toMap
      quarters.flatMap { quarter =>
        val present = table.files.filter(f => Files.isRegularFile(root.resolve(quarter).resolve(f)))
        if (present.isEmpty) None
        else {
          val lines = present.map { f =>
            FaersFileLoader.dataLines(
              spark,
              root.resolve(quarter).resolve(f).toString,
              s"$quarter/$f",
              table.layout,
              table.required
            )
          }
          Some(
            FileCount(
              quarter,
              table.name,
              present.map(f => s"$quarter/$f").mkString(" + "),
              lines.map(_.count).sum,
              stored.getOrElse(quarter, 0L),
              present.map(f => rejected.getOrElse(s"$quarter/$f", 0L)).sum,
              lines.map(_.blankSkipped).sum
            )
          )
        }
      }
    }
  }

  /** The rejects of one run by table and single reason, most frequent first. A line rejected for several
    * reasons counts once under each. The value is left out of `bad <column>: <value>` so that the reasons
    * group.
    */
  def reasons(runId: String)(implicit spark: SparkSession): Seq[ReasonCount] = {
    import spark.implicits._

    Delta
      .readOrEmpty[Reject](Tables.ops("rejects"))
      .filter($"source" === FaersFileLoader.Source && $"runId" === runId)
      .select(
        regexp_replace($"file", "^.*/", "").as("table"),
        explode(split($"reason", "; ")).as("part")
      )
      .select($"table", regexp_replace($"part", "^(bad \\w+): .*$", "$1").as("reason"))
      .groupBy($"table", $"reason")
      .count()
      .orderBy(col("count").desc, $"table", $"reason")
      .as[(String, String, Long)]
      .collect()
      .toSeq
      .map { case (table, reason, lines) => ReasonCount(table, reason, lines) }
  }

  /** The audit of one run as Markdown: per file, per table, and rejects by reason. */
  def report(runId: String)(implicit spark: SparkSession): String = {
    val counts = audit(runId)
    val reasonLines = reasons(runId).map(r => s"| ${r.table} | ${r.reason} | ${r.lines} |")
    val skipped = counts.filter(_.blankSkipped > 0L).map(c => s"${c.file}: ${c.blankSkipped}")
    Seq(
      s"Run $runId",
      "",
      totalsMarkdown(counts),
      "",
      (Seq("| File | Reason | Lines |", "|---|---|---|") ++ reasonLines).mkString("\n"),
      "",
      s"Blank lines skipped in deleted-case lists: ${if (skipped.isEmpty) "none" else skipped.mkString(", ")}",
      "",
      (Seq("| File | Line | Reason | Text |", "|---|---|---|---|") ++ sample(runId)).mkString("\n"),
      "",
      markdown(counts)
    ).mkString("\n")
  }

  /** The first rejects of one run by file and line, as Markdown table lines, with the text cut short. */
  def sample(runId: String, limit: Int = 40)(implicit spark: SparkSession): Seq[String] = {
    import spark.implicits._
    Delta
      .readOrEmpty[Reject](Tables.ops("rejects"))
      .filter($"source" === FaersFileLoader.Source && $"runId" === runId)
      .orderBy($"file", $"line")
      .limit(limit)
      .collect()
      .toSeq
      .map { r =>
        val text = r.raw.take(100).replace('|', '/').replace('`', '\'')
        s"| ${r.file} | ${r.line} | ${r.reason} | `$text` |"
      }
  }

  /** The run id of the newest `raw.faers` row in `run_metrics`. */
  def latestRun()(implicit spark: SparkSession): Option[String] = {
    import spark.implicits._
    Delta
      .readOrEmpty[RunMetric](Tables.ops("run_metrics"))
      .filter($"stage" === FaersRawStage.Name)
      .orderBy($"recordedAt".desc)
      .select($"runId")
      .as[String]
      .head(1)
      .headOption
  }

  /** `sbt "pipeline/runMain medsignal.raw.faers.FaersAccounting [run id]"`. Without a run id, the newest
    * `raw.faers` run.
    */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal raw.faers audit")
    try
      args.headOption.orElse(latestRun()) match {
        case Some(runId) => println(report(runId))
        case None        => System.err.println("no raw.faers run in run_metrics")
      }
    finally spark.stop()
  }

  private def yesNo(b: Boolean): String = if (b) "yes" else "NO"
}
