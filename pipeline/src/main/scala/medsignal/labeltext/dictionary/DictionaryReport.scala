package medsignal.labeltext.dictionary

import java.nio.file.Files

import medsignal.clean.casedetail.CaseReaction
import medsignal.common.{Delta, SparkSessions, Tables}
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.{col, count}

/** The numbers of `docs/results/L2.md`:
  * `sbt "pipeline/runMain medsignal.labeltext.dictionary.DictionaryReport"`. Writes nothing. Without the
  * synonym file it builds the dictionary from FAERS terms only and says so.
  */
object DictionaryReport {

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal dictionary report")
    import spark.implicits._
    val reactions = Delta.read[CaseReaction](Tables.clean("case_reaction"))
    val hasSynonyms = Files.isRegularFile(DictionaryLoader.synonymPath)
    val (built, rejects) =
      if (hasSynonyms) DictionaryLoader.loadCounted(reactions, "adhoc")
      else {
        println(s"NOTE: ${DictionaryLoader.synonymPath} is missing; FAERS terms only")
        val terms = reactions.map(_.term).distinct().collect().toVector
        (ReactionDictionary.buildCounted(terms, Nil, DictionaryLoader.stopTerms(), "no-synonyms"), Nil)
      }
    val d = built.dictionary
    val terms = reactions.select("term").distinct().count()
    println(s"distinct FAERS terms        $terms")
    println(s"rules version, content hash ${d.rulesVersion} ${d.contentHash}")
    println(s"entries                     ${d.entries.size}")
    d.entries.groupBy(_.source).toSeq.sortBy(_._1).foreach { case (s, es) => println(s"  $s ${es.size}") }
    println(s"keys claimed by >1 term     ${built.collisions}")
    println(
      s"terms dropped (short/empty) ${built.dropped.size}: ${built.dropped.sorted.take(20).mkString(", ")}"
    )
    println(s"synonym rows rejected       ${rejects.size}")
    rejects.foreach(r => println(s"  line ${r.line} ${r.raw}: ${r.reason}"))

    val counts = reactions.groupBy("term").agg(count("*").as("cases")).persist()
    println("stop list terms, cases in clean.case_reaction (0 = not a FAERS term):")
    DictionaryLoader.stopTerms().toSeq.sorted.foreach { t =>
      println(
        s"  $t ${counts.filter(col("term") === t).select("cases").as[Long].collect().headOption.getOrElse(0L)}"
      )
    }
    println("ten most frequent single-token terms (cases):")
    counts
      .as[(String, Long)]
      .filter(r => Normalizer.key(r._1).size == 1)
      .orderBy(col("cases").desc)
      .take(10)
      .foreach { case (t, n) => println(s"  $t $n") }
    spark.stop()
  }
}
