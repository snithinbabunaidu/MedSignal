package medsignal.results.recall

import medsignal.clean.recalls.{RecallIdentifiers, RecallTransforms}
import medsignal.common.{Cadence, Delta, RunContext, SparkSessions, Stage, StageResult, Tables}
import medsignal.raw.recalls.RecallRaw
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, count, lit, when}

/** One NDC or lot of one recall, with the text it was read from. Row of `results.RecallCode`, unique on
  * `(recallNumber, kind, value)`. See `Identifier` for the other columns.
  */
final case class RecallCode(
    recallNumber: String,
    kind: String,
    value: String,
    field: String,
    found: String,
    start: Int
)

/** What could be read from one recall. Row of `results.RecallReading`, unique on `recallNumber`.
  *
  * @param allLots
  *   the text says every lot, or every lot in date, is recalled
  * @param lotRange
  *   lots are given as a range, so the lots read do not cover it
  * @param noNdcReason
  *   set when no NDC was read
  */
final case class RecallReading(
    recallNumber: String,
    status: String,
    ndcs: Int,
    lots: Int,
    allLots: Boolean,
    lotRange: Boolean,
    noNdcReason: Option[String]
)

/** The code text of one recall, which `results.Recall` does not carry. Row of `results.RecallText`, unique on
  * `recallNumber`.
  */
final case class RecallText(recallNumber: String, codeText: String)

/** One recall and what was read from it. */
final case class ReadRecall(reading: RecallReading, codes: Seq[RecallCode], text: RecallText)

object RecallCodes {

  def path: String = Tables.results("RecallCode")
  def readingPath: String = Tables.results("RecallReading")
  def textPath: String = Tables.results("RecallText")

  def read(r: RecallRaw): ReadRecall = {
    val number = r.recall_number.trim
    val info = r.code_info.getOrElse("")
    val more = r.more_code_info.getOrElse("")
    val codeText = s"$info\n$more"
    val codes = RecallIdentifiers
      .read(r.product_description, info, more)
      .map(i => RecallCode(number, i.kind, i.value, i.field, i.found, i.start))
    val ndcs = codes.count(_.kind != RecallIdentifiers.Lot)
    ReadRecall(
      RecallReading(
        number,
        Option(r.status).map(_.trim).getOrElse(""),
        ndcs,
        codes.size - ndcs,
        RecallIdentifiers.saysAllLots(codeText),
        RecallIdentifiers.saysRange(codeText),
        if (ndcs > 0) None
        else Some(RecallIdentifiers.reasonWithoutNdc(r.product_description, codeText))
      ),
      codes,
      RecallText(number, Seq(info, more).filter(_.trim.nonEmpty).mkString("\n"))
    )
  }

  def build(raw: Dataset[RecallRaw])(implicit spark: SparkSession): Dataset[ReadRecall] = {
    import spark.implicits._
    RecallTransforms.latest(raw).filter(r => r.recall_number.trim.nonEmpty).map(read)
  }
}

/** Builds `results.RecallCode`, `results.RecallReading` and `results.RecallText` in full from
  * `raw.recall_raw`.
  */
final class RecallCodesStage extends Stage {

  val name: String = "results.recall_code"

  val cadences: Set[Cadence] = Set(Cadence.Weekly, Cadence.Full)

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val raw = Delta.read[RecallRaw](Tables.raw("recall_raw"))
    val read = RecallCodes.build(raw).persist()
    Delta.overwrite(read.flatMap(_.codes), RecallCodes.path)
    Delta.overwrite(read.map(_.reading), RecallCodes.readingPath)
    Delta.overwrite(read.map(_.text), RecallCodes.textPath)
    read.unpersist()
    StageResult(raw.count(), Delta.read[RecallCode](RecallCodes.path).count(), 0L)
  }
}

/** `sbt "pipeline/runMain medsignal.results.recall.RecallCodesReport"` prints the match rate and the
  * unmatched reasons of `docs/results/R2.md` from the stored table.
  */
object RecallCodesReport {

  private val Closed = Seq("Completed", "Terminated")

  def lines(readings: Dataset[RecallReading]): Seq[String] = {
    def share(n: Long, of: Long) = f"$n of $of (${100.0 * n / math.max(of, 1L)}%.1f%%)"
    def summary(title: String, rows: Dataset[RecallReading]): Seq[String] = {
      val ndc = col("ndcs") > 0
      val lot = col("lots") > 0
      def when1(c: org.apache.spark.sql.Column) = count(when(c, lit(1)))
      val r = rows
        .agg(
          count(lit(1)),
          when1(ndc),
          when1(ndc && (lot || col("allLots"))),
          when1(col("allLots")),
          when1(col("lotRange")),
          when1(!lot && !col("allLots"))
        )
        .head()
      val total = r.getLong(0)
      val reasons = rows
        .filter(!ndc)
        .groupBy("noNdcReason")
        .agg(count(lit(1)).as("n"))
        .orderBy(col("n").desc)
        .collect()
        .toSeq
        .map(x => s"    ${x.getString(0)}: ${share(x.getLong(1), total)}")
      Seq(
        s"$title: $total recalls",
        s"  with an NDC: ${share(r.getLong(1), total)}",
        s"  with an NDC and lots or all lots: ${share(r.getLong(2), total)}",
        s"  says all lots: ${share(r.getLong(3), total)}",
        s"  gives a lot range: ${share(r.getLong(4), total)}",
        s"  no lot read and not all lots: ${share(r.getLong(5), total)}",
        "  without an NDC:"
      ) ++ reasons
    }
    summary("all", readings) ++ summary("open", readings.filter(!col("status").isin(Closed: _*)))
  }

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("recall codes report")
    import spark.implicits._
    lines(Delta.read[RecallReading](RecallCodes.readingPath)).foreach(println)
    spark.stop()
  }
}
