package medsignal.labeltext.eval

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters._

import com.fasterxml.jackson.databind.ObjectMapper
import medsignal.common.{Settings, SparkSessions}
import medsignal.labeltext.labeled.ExtractorVersion
import medsignal.labeltext.negation.Negation
import org.apache.spark.sql.SparkSession

/** One annotated event of one sentence of the negation challenge set. */
final case class ChallengeMention(id: Int, sentence: String, wording: String, negated: Boolean)

/** How many of the negated and of the plain mentions the negation rules get right. */
final case class NegationCounts(negatedCorrect: Int, negated: Int, plainCorrect: Int, plain: Int)

/** The two measurements on data the rules were not developed on:
  * `sbt "pipeline/runMain medsignal.labeltext.eval.HoldoutReport"`. Writes nothing.
  *
  *   1. The extractor against `data/reference/fresh_labels/`, with the scorer of `labeltext.eval`.
  *   1. The negation rules against `data/reference/negation_challenge/`, on the annotator's own words, so
  *      that the result does not depend on the dictionary. Sentences with an even id were never used to write
  *      a rule; those with an odd id were.
  */
object HoldoutReport {

  private val json = new ObjectMapper()

  /** The mentions of `annotations`, joined to their sentences. A wording that is not in its sentence is left
    * out.
    */
  def mentions(sentences: Path, annotations: Path): Seq[ChallengeMention] = {
    def rows(p: Path) =
      Files.readAllLines(p, UTF_8).asScala.toVector.filter(_.trim.nonEmpty).map(json.readTree)
    val texts = rows(sentences).map(n => n.get("id").asInt -> n.get("sentence").asText).toMap
    for {
      row <- rows(annotations)
      id = row.get("id").asInt
      text <- texts.get(id).toSeq
      m <- row.get("mentions").elements.asScala.toVector
      wording = m.get("wording").asText
      if text.contains(wording)
    } yield ChallengeMention(id, text, wording, m.get("negated").asBoolean)
  }

  def score(mentions: Seq[ChallengeMention]): NegationCounts = {
    val results = mentions.map { m =>
      val start = m.sentence.indexOf(m.wording)
      m.negated -> Negation.isNegated(m.sentence, start, start + m.wording.length)
    }
    val (negated, plain) = results.partition(_._1)
    NegationCounts(negated.count(_._2), negated.size, plain.count(!_._2), plain.size)
  }

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal holdout report")
    println(s"extractor ${ExtractorVersion.current()}")

    val (checked, rejects, checksum) = CheckedSet.read(s"${Settings.referenceDir}/fresh_labels")
    val labels = checked.collect().toSeq
    val reference = ExtractionScoreStage.checkedItems(labels)
    val extracted = ExtractionScoreStage.extractedItems(labels, "holdout")
    val c = Scorer.score(reference, extracted)
    println(s"fresh labels ${labels.size}, rejects ${rejects.size}, checksum $checksum")
    println(
      f"tp ${c.truePositives} fp ${c.falsePositives} fn ${c.falseNegatives} " +
        f"precision ${100 * c.precision}%.2f recall ${100 * c.recall}%.2f"
    )

    val dir = Paths.get(Settings.referenceDir, "negation_challenge")
    Seq("annotations.jsonl", "annotations_first.jsonl").foreach { file =>
      val all = mentions(dir.resolve("sentences.jsonl"), dir.resolve(file))
      Seq("unseen" -> 0, "development" -> 1).foreach { case (name, parity) =>
        val n = score(all.filter(_.id % 2 == parity))
        println(
          s"negation $file $name: negated ${n.negatedCorrect}/${n.negated}, plain ${n.plainCorrect}/${n.plain}"
        )
      }
    }
    spark.stop()
  }
}
