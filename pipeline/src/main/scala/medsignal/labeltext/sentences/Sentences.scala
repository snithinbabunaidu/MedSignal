package medsignal.labeltext.sentences

import medsignal.clean.labels.LabelVersion
import medsignal.common.Reject
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.{col, length, row_number}

/** One sentence of one label section, with its offsets into `LabelSection.text`.
  *
  * @param sentenceIndex
  *   0-based within the section
  */
final case class LabelSentence(
    setId: String,
    version: Int,
    loinc: String,
    sentenceIndex: Int,
    startOffset: Int,
    endOffset: Int,
    text: String
)

/** The sections searched for reactions, and their sentences. A library: L5 reads the tables and calls it. */
object Sentences {

  val Source: String = "label_section"
  val EmptyText: String = "empty section text"
  val Duplicate: String = "duplicate section"

  /** Sections with a searched code and a label version. Rows with another code or no label version are left
    * out, not rejected. Rejects: a blank text, and every row but the longest of a (`setId`, `version`,
    * `loinc`) that occurs more than once.
    */
  def select(sections: Dataset[LabelSection], versions: Dataset[LabelVersion], runId: String)(implicit
      spark: SparkSession
  ): (Dataset[LabelSection], Dataset[Reject]) = {
    import spark.implicits._
    val inScope = sections
      .filter(col("loinc").isin(Loinc.searched: _*))
      .join(versions.select("setId", "version"), Seq("setId", "version"), "left_semi")
      .as[LabelSection]
    val byLength = Window
      .partitionBy("setId", "version", "loinc")
      .orderBy(length(col("text")).desc, col("text").asc)
    val ranked = inScope.filter(s => !isBlank(s.text)).withColumn("_n", row_number().over(byLength))
    val kept = ranked.filter(col("_n") === 1).drop("_n").as[LabelSection]

    def rejects(rows: Dataset[LabelSection], reason: String): Dataset[Reject] =
      rows.map(s => Reject(Source, Source, 0L, s"${s.setId}:${s.version}:${s.loinc}", reason, runId))

    val rejected = rejects(inScope.filter(s => isBlank(s.text)), EmptyText)
      .union(rejects(ranked.filter(col("_n") > 1).drop("_n").as[LabelSection], Duplicate))
    (kept, rejected)
  }

  /** Empty, or whitespace only (including line breaks and no-break spaces). */
  def isBlank(text: String): Boolean =
    Option(text).forall(_.forall(c => Character.isWhitespace(c) || Character.isSpaceChar(c)))

  /** One row per sentence; `text` is the section text between the offsets. */
  def split(sections: Dataset[LabelSection])(implicit spark: SparkSession): Dataset[LabelSentence] = {
    import spark.implicits._
    sections.flatMap(sentencesOf)
  }

  /** The same without Spark. */
  def sentencesOf(s: LabelSection): Seq[LabelSentence] =
    SentenceSplitter.split(s.text).zipWithIndex.map { case (span, i) =>
      LabelSentence(
        s.setId,
        s.version,
        s.loinc,
        i,
        span.start,
        span.end,
        s.text.substring(span.start, span.end)
      )
    }
}
