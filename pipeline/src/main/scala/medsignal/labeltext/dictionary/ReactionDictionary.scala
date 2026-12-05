package medsignal.labeltext.dictionary

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest

/** One key the matcher looks for, and the FAERS term it stands for.
  *
  * @param source
  *   `synonym`, `faers` or `permutation`
  */
final case class DictionaryEntry(key: Seq[String], term: String, source: String)

/** The vocabulary of the matcher.
  *
  * @param rulesVersion
  *   the normalizer rules, the synonym file and the stop list; not the FAERS vocabulary
  * @param contentHash
  *   first 8 hex characters of SHA-256 over the entries, for the log
  */
final case class ReactionDictionary(rulesVersion: String, contentHash: String, entries: Seq[DictionaryEntry])

/** A dictionary and the numbers about how it was built. */
final case class BuiltDictionary(dictionary: ReactionDictionary, collisions: Int, dropped: Seq[String])

object ReactionDictionary {

  val Synonym: String = "synonym"
  val Faers: String = "faers"
  val Permutation: String = "permutation"

  private val rank: Map[String, Int] = Map(Synonym -> 0, Faers -> 1, Permutation -> 2)

  def build(
      terms: Seq[String],
      synonyms: Seq[(String, String)],
      stopTerms: Set[String],
      rulesVersion: String
  ): ReactionDictionary = buildCounted(terms, synonyms, stopTerms, rulesVersion).dictionary

  /** `build`, also returning the number of keys claimed by more than one term (`collisions`) and the terms
    * left out for an empty or too short key (`dropped`).
    */
  def buildCounted(
      terms: Seq[String],
      synonyms: Seq[(String, String)],
      stopTerms: Set[String],
      rulesVersion: String
  ): BuiltDictionary = {
    val keyed = terms.distinct.filterNot(stopTerms.contains).map(t => t -> Normalizer.key(t))
    val (vocabulary, dropped) = keyed.partition { case (_, k) =>
      k.nonEmpty && !(k.length == 1 && k.head.length < 3)
    }

    val faers = vocabulary.map { case (t, k) => DictionaryEntry(k, t, Faers) }
    val permutations = vocabulary.flatMap { case (t, k) =>
      reorderings(k).map(DictionaryEntry(_, t, Permutation))
    }
    val fromSynonyms = synonyms.flatMap { case (s, t) =>
      Some(Normalizer.key(s)).filter(_.nonEmpty).map(DictionaryEntry(_, t, Synonym))
    }

    val byKey = (fromSynonyms ++ faers ++ permutations).distinct.groupBy(_.key)
    val kept = byKey.values.map(_.minBy(e => (rank(e.source), e.term))).toVector.sortBy(_.key.mkString(" "))
    val collisions = byKey.values.count(_.map(_.term).distinct.size > 1)
    BuiltDictionary(ReactionDictionary(rulesVersion, contentHash(kept), kept), collisions, dropped.map(_._1))
  }

  /** Other word orders of a key: every other order for 2 or 3 words; for 4 or more, the last word first. */
  def reorderings(key: Seq[String]): Seq[Seq[String]] =
    if (key.length == 2 || key.length == 3) key.permutations.filterNot(_ == key).toVector
    else if (key.length >= 4) Vector(key.last +: key.init)
    else Vector.empty

  /** First 8 hex characters of SHA-256 over the entries sorted by key, one `key\tterm\n` line each. */
  def contentHash(entries: Seq[DictionaryEntry]): String = {
    val text = entries
      .map(e => (e.key.mkString(" "), e.term))
      .sorted
      .map { case (k, t) => s"$k\t$t\n" }
      .mkString
    sha256Hex(text.getBytes(UTF_8)).take(8)
  }

  def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString
}
