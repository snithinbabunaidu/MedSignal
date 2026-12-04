package medsignal.labeltext.eval

import java.nio.file.{Files, Path, Paths}

import scala.jdk.CollectionConverters._
import scala.util.{Try, Using}

import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import medsignal.common.{Delta, Reject, Tables}
import medsignal.labeltext.dictionary.ReactionDictionary
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.{Dataset, SparkSession}

/** One reaction a person recorded for one section. */
final case class CheckedReaction(term: String, loinc: String, negated: Boolean)

/** One checked label file of `data/reference/checked_labels/` (L6). */
final case class CheckedLabel(
    setId: String,
    version: Int,
    annotator: String,
    sectionsAnnotated: Seq[String],
    reactions: Seq[CheckedReaction]
)

/** Reads the top-level checked files. `shared/` and the `.md` and `.csv` files are not read. */
object CheckedSet {

  val Source: String = "checked_labels"
  val UnknownLabel: String = "no such label version in raw.label_section"

  private val json = new ObjectMapper()

  /** The checked labels, the files that cannot be used, and the checksum of the set: the first 8 hex
    * characters of SHA-256 over the file names and bytes, in name order.
    */
  def read(dir: String)(implicit spark: SparkSession): (Dataset[CheckedLabel], Seq[Reject], String) = {
    import spark.implicits._
    val files = jsonFiles(Paths.get(dir))
    val bytes = files.map(f => f -> Files.readAllBytes(f))
    val checksum = ReactionDictionary
      .sha256Hex(bytes.flatMap { case (f, b) => f.getFileName.toString.getBytes("UTF-8") ++ b }.toArray)
      .take(8)
    val parsed = bytes.map { case (f, b) => f.getFileName.toString -> parse(b) }
    val labels = parsed.collect { case (name, Right(l)) => name -> l }
    val known = if (labels.isEmpty) Set.empty[(String, Int)] else knownVersions(labels.map(_._2))
    val rejects =
      parsed.collect { case (name, Left(reason)) => reject(name, reason) } ++
        labels.collect {
          case (name, l) if !known.contains((l.setId, l.version)) => reject(name, UnknownLabel)
        }
    val usable = labels.collect { case (_, l) if known.contains((l.setId, l.version)) => l }
    (usable.toDS(), rejects, checksum)
  }

  /** `runId` is left empty here; the stage sets it. */
  private def reject(file: String, reason: String): Reject = Reject(Source, file, 0L, file, reason, "")

  /** The (`setId`, `version`) pairs of `labels` that have rows in `raw.label_section`. */
  private def knownVersions(labels: Seq[CheckedLabel])(implicit spark: SparkSession): Set[(String, Int)] = {
    import spark.implicits._
    val wanted = labels.map(l => (l.setId, l.version)).toDF("setId", "version")
    Delta
      .read[LabelSection](Tables.raw("label_section"))
      .select("setId", "version")
      .distinct()
      .join(wanted, Seq("setId", "version"), "left_semi")
      .as[(String, Int)]
      .collect()
      .toSet
  }

  def jsonFiles(dir: Path): Seq[Path] =
    if (!Files.isDirectory(dir)) Seq.empty
    else
      Using.resource(Files.list(dir)) { s =>
        s.iterator.asScala
          .filter(p => Files.isRegularFile(p) && p.getFileName.toString.endsWith(".json"))
          .toList
          .sortBy(_.getFileName.toString)
      }

  /** A file as a `CheckedLabel`, or why it cannot be used. */
  def parse(bytes: Array[Byte]): Either[String, CheckedLabel] =
    for {
      parsed <- Try(json.readTree(bytes)).toEither.left.map(e =>
        s"does not parse: ${e.getMessage.takeWhile(_ != '\n')}"
      )
      root <- Option(parsed).filter(_.isObject).toRight("not a JSON object")
      setId <- text(root, "setId")
      version <- field(root, "version").filterOrElse(_.isInt, "version is not an integer").map(_.asInt)
      annotator <- text(root, "annotator")
      sections <- array(root, "sectionsAnnotated").flatMap(nodes =>
        traverse(nodes)(n => asText(n, "sectionsAnnotated"))
      )
      reactionNodes <- array(root, "reactions")
      reactions <- traverse(reactionNodes)(reaction)
    } yield CheckedLabel(setId, version, annotator, sections, reactions)

  private def reaction(n: JsonNode): Either[String, CheckedReaction] =
    for {
      term <- text(n, "term")
      loinc <- text(n, "loinc")
      negated <- field(n, "negated").filterOrElse(_.isBoolean, "negated is not a boolean").map(_.asBoolean)
    } yield CheckedReaction(term, loinc, negated)

  private def field(n: JsonNode, name: String): Either[String, JsonNode] =
    Option(n.get(name)).filterNot(_.isNull).toRight(s"missing field $name")

  private def text(n: JsonNode, name: String): Either[String, String] =
    field(n, name).flatMap(asText(_, name))

  private def asText(n: JsonNode, name: String): Either[String, String] =
    Either.cond(n.isTextual, n.asText, s"$name is not a string")

  private def array(n: JsonNode, name: String): Either[String, Seq[JsonNode]] =
    field(n, name).filterOrElse(_.isArray, s"$name is not an array").map(_.elements.asScala.toList)

  private def traverse[A, B](as: Seq[A])(f: A => Either[String, B]): Either[String, Seq[B]] =
    as.foldLeft[Either[String, Vector[B]]](Right(Vector.empty))((acc, a) =>
      acc.flatMap(bs => f(a).map(bs :+ _))
    )
}
