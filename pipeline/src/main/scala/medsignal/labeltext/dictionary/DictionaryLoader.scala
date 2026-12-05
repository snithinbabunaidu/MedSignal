package medsignal.labeltext.dictionary

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import scala.util.Using

import medsignal.clean.casedetail.CaseReaction
import medsignal.common.{Reject, Settings}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.slf4j.LoggerFactory

/** Reads the inputs of the dictionary and builds it on the driver. */
object DictionaryLoader {

  val SynonymFile: String = "reaction_synonyms.csv"
  val StopListResource: String = "medsignal/labeltext/dictionary/stop_terms.txt"
  val Source: String = "reaction_synonyms"

  val BlankField: String = "blank synonym or term"
  val UnknownTerm: String = "unknown term"
  val Redundant: String = "redundant"

  private val log = LoggerFactory.getLogger(getClass)

  def synonymPath: Path = Paths.get(Settings.referenceDir, SynonymFile)

  /** `d<normalizer version>-` and the first 8 hex characters of SHA-256 over the synonym file's bytes
    * followed by the stop list's bytes. A missing synonym file stops the run.
    */
  def rulesVersion(): String =
    s"d${Normalizer.Version}-" + ReactionDictionary.sha256Hex(synonymBytes() ++ stopListBytes()).take(8)

  /** The FAERS terms excluded from the vocabulary. */
  def stopTerms(): Set[String] =
    new String(stopListBytes(), UTF_8).linesIterator.map(_.trim).filter(_.nonEmpty).toSet

  /** The dictionary for the distinct terms of `reactions`, and the synonym rows that cannot be used. */
  def load(reactions: Dataset[CaseReaction], runId: String)(implicit
      spark: SparkSession
  ): (ReactionDictionary, Seq[Reject]) = {
    val (built, rejects) = loadCounted(reactions, runId)
    (built.dictionary, rejects)
  }

  /** `load` with the build numbers. */
  def loadCounted(reactions: Dataset[CaseReaction], runId: String)(implicit
      spark: SparkSession
  ): (BuiltDictionary, Seq[Reject]) = {
    import spark.implicits._
    val terms = reactions.map(_.term).distinct().collect().toVector
    val file = synonymPath.toString
    requireSynonymFile()
    val rows = spark.read
      .option("header", "true")
      .csv(file)
      .select("synonym", "term")
      .as[(Option[String], Option[String])]
      .collect()
      .toVector
    val (synonyms, rejects) = checkSynonyms(rows, terms.toSet, file, runId)
    val built = ReactionDictionary.buildCounted(terms, synonyms, stopTerms(), rulesVersion())
    val bySource = built.dictionary.entries.groupBy(_.source).view.mapValues(_.size).toMap
    log.info(
      s"dictionary ${built.dictionary.rulesVersion} ${built.dictionary.contentHash}: ${terms.size} FAERS terms, " +
        s"entries by source $bySource, ${built.collisions} collisions, ${built.dropped.size} terms dropped, " +
        s"${rejects.size} synonym rows rejected"
    )
    (built, rejects)
  }

  /** The usable synonym rows, and a `Reject` for each other row. `line` is the 1-based data line. */
  def checkSynonyms(
      rows: Seq[(Option[String], Option[String])],
      vocabulary: Set[String],
      file: String,
      runId: String
  ): (Seq[(String, String)], Seq[Reject]) = {
    val checked = rows.zipWithIndex.map { case ((synonym, term), i) =>
      val s = synonym.map(_.trim).getOrElse("")
      val t = term.map(_.trim).getOrElse("")
      def reject(reason: String) = Left(Reject(Source, file, i + 1L, s"$s,$t", reason, runId))
      if (s.isEmpty || t.isEmpty) reject(BlankField)
      else if (!vocabulary.contains(t)) reject(UnknownTerm)
      else if (Normalizer.key(s) == Normalizer.key(t)) reject(Redundant)
      else Right(s -> t)
    }
    (checked.collect { case Right(r) => r }, checked.collect { case Left(r) => r })
  }

  private def requireSynonymFile(): Unit =
    if (!Files.isRegularFile(synonymPath))
      throw new IllegalStateException(s"labeltext: the synonym file $synonymPath does not exist")

  private def synonymBytes(): Array[Byte] = {
    requireSynonymFile()
    Files.readAllBytes(synonymPath)
  }

  private def stopListBytes(): Array[Byte] =
    Using.resource(
      Option(getClass.getClassLoader.getResourceAsStream(StopListResource))
        .getOrElse(throw new IllegalStateException(s"no classpath resource $StopListResource"))
    )(_.readAllBytes())
}
