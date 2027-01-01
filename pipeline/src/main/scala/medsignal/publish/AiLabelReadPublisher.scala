package medsignal.publish

import java.sql.Timestamp

import medsignal.common.RunContext
import medsignal.labeltext.labeled.ReferenceLabelRef
import medsignal.labeltext.second.{AiSectionRead, AiTables, ReferenceSections}
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.{DataFrame, SparkSession}

/** How much of one drug's reference label the second reader has read. */
final case class AiLabel(
    rxcui: String,
    setId: String,
    version: Int,
    sectionsTotal: Int,
    sectionsRead: Int,
    sectionsFailed: Int,
    claims: Int,
    quotesMissing: Int,
    model: Option[String],
    promptVersion: Option[Int],
    costUsd: Option[Double],
    readAt: Option[Timestamp]
)

/** `ai_label_read`: one row per formulary drug with a reference label, read or not. */
final class AiLabelReadPublisher extends Publisher {

  val table: String = "ai_label_read"

  val ddl: Seq[String] = Seq(
    """CREATE TABLE IF NOT EXISTS ai_label_read (
      |  rxcui VARCHAR NOT NULL PRIMARY KEY, set_id VARCHAR NOT NULL, version INT NOT NULL,
      |  sections_total INT NOT NULL, sections_read INT NOT NULL, sections_failed INT NOT NULL,
      |  claims INT NOT NULL, quotes_missing INT NOT NULL, model VARCHAR, prompt_version INT,
      |  cost_usd DOUBLE PRECISION, read_at TIMESTAMP)""".stripMargin
  )

  val columns: Seq[String] = AiLabelReadPublisher.Names.map(_._2)

  override val sortedBy: Seq[String] = Seq("rxcui")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val (refs, sections) = ReferenceSections.load(ctx.runId)
    val reads = Publisher.optional[AiSectionRead](AiTables.reads).collect().toSeq
    Publisher.renamed(AiLabelReadPublisher.rows(refs, sections, reads).toDS(), AiLabelReadPublisher.Names)
  }
}

object AiLabelReadPublisher {

  val Names: Seq[(String, String)] = Seq(
    "rxcui" -> "rxcui",
    "setId" -> "set_id",
    "version" -> "version",
    "sectionsTotal" -> "sections_total",
    "sectionsRead" -> "sections_read",
    "sectionsFailed" -> "sections_failed",
    "claims" -> "claims",
    "quotesMissing" -> "quotes_missing",
    "model" -> "model",
    "promptVersion" -> "prompt_version",
    "costUsd" -> "cost_usd",
    "readAt" -> "read_at"
  )

  /** Counts only the reads of sections the label version has now. `model`, cost and time are of the answers,
    * and are empty when there is none.
    */
  def rows(
      refs: Seq[ReferenceLabelRef],
      sections: Seq[LabelSection],
      reads: Seq[AiSectionRead]
  ): Seq[AiLabel] = {
    val byLabel = sections.groupBy(s => (s.setId, s.version)).view.mapValues(_.map(_.loinc).toSet).toMap
    val readsByLabel = reads.groupBy(r => (r.setId, r.version))
    refs.map { ref =>
      val label = (ref.setId, ref.version)
      val codes = byLabel.getOrElse(label, Set.empty[String])
      val mine = readsByLabel.getOrElse(label, Nil).filter(r => codes.contains(r.loinc))
      val answered = mine.filter(_.readAt.isDefined)
      AiLabel(
        ref.rxcui,
        ref.setId,
        ref.version,
        codes.size,
        mine.count(_.status == AiSectionRead.Read),
        mine.count(_.status == AiSectionRead.Failed),
        mine.map(_.claims).sum,
        mine.map(_.quotesMissing).sum,
        answered.map(_.model).sorted.lastOption,
        answered.map(_.promptVersion).maxOption,
        if (answered.isEmpty) None else Some(answered.map(_.costUsd).sum),
        answered.flatMap(_.readAt).sortBy(_.getTime).lastOption
      )
    }
  }
}
