package medsignal.labeltext.matcher

import java.nio.file.Files

import medsignal.clean.casedetail.CaseReaction
import medsignal.clean.labels.LabelVersion
import medsignal.common.{Delta, SparkSessions, Tables}
import medsignal.labeltext.dictionary.{DictionaryLoader, ReactionDictionary}
import medsignal.labeltext.sentences.Sentences
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.{col, count, countDistinct}

/** A one-off count over every label version:
  * `sbt "pipeline/runMain medsignal.labeltext.matcher.MatchAllLabels"`. Writes nothing. Without the synonym
  * file it matches FAERS terms only and says so.
  */
object MatchAllLabels {

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal match all labels")
    import spark.implicits._
    val started = System.nanoTime()

    val sections = Delta.read[LabelSection](Tables.raw("label_section"))
    val versions = Delta.read[LabelVersion](Tables.clean("label_version"))
    val reactions = Delta.read[CaseReaction](Tables.clean("case_reaction"))

    val dictionary =
      if (Files.isRegularFile(DictionaryLoader.synonymPath)) DictionaryLoader.load(reactions, "adhoc")._1
      else {
        println(s"NOTE: ${DictionaryLoader.synonymPath} is missing; matching FAERS terms only, no synonyms")
        val terms = reactions.map(_.term).distinct().collect().toVector
        ReactionDictionary.build(terms, Nil, DictionaryLoader.stopTerms(), "no-synonyms")
      }
    val trie = spark.sparkContext.broadcast(Trie.build(dictionary.entries))

    val (selected, _) = Sentences.select(sections, versions, "adhoc")
    val sentences = Sentences.split(selected).persist()
    val mentions = Matcher.run(sentences, trie).persist()

    println(
      s"dictionary              ${dictionary.rulesVersion} ${dictionary.contentHash}, ${dictionary.entries.size} entries"
    )
    println(s"label versions          ${selected.select("setId", "version").distinct().count()}")
    println(s"sections                ${selected.count()}")
    println(s"sentences               ${sentences.count()}")
    println(s"mentions                ${mentions.count()}")
    println(s"distinct terms          ${mentions.select("term").distinct().count()}")
    println("mentions per LOINC code:")
    mentions
      .groupBy("loinc")
      .agg(count("*").as("mentions"), countDistinct("term").as("terms"))
      .orderBy("loinc")
      .collect()
      .foreach(r => println(s"  ${r.getString(0)}  ${r.getLong(1)} mentions, ${r.getLong(2)} terms"))
    println("30 most frequent terms (mentions, label versions):")
    mentions
      .groupBy("term")
      .agg(count("*").as("n"), countDistinct(col("setId"), col("version")).as("labels"))
      .orderBy(col("n").desc, col("term"))
      .take(30)
      .foreach(r => println(f"  ${r.getString(0)}%-40s ${r.getLong(1)}%8d ${r.getLong(2)}%6d"))
    println(f"wall time               ${(System.nanoTime() - started) / 1e9}%.1f s")
    spark.stop()
  }
}
