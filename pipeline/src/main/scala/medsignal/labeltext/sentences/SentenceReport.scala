package medsignal.labeltext.sentences

import medsignal.clean.labels.LabelVersion
import medsignal.common.{Delta, SparkSessions, Tables}
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.{col, count, max, percentile_approx, lit}

/** The numbers of `docs/results/L1.md`:
  * `sbt "pipeline/runMain medsignal.labeltext.sentences.SentenceReport"`. Writes nothing.
  */
object SentenceReport {

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal sentence report")
    import spark.implicits._
    val sections = Delta.read[LabelSection](Tables.raw("label_section"))
    val versions = Delta.read[LabelVersion](Tables.clean("label_version"))
    val (selected, rejects) = Sentences.select(sections, versions, "adhoc")
    val sentences = Sentences.split(selected).persist()

    println("sections per LOINC code (selected):")
    selected
      .groupBy("loinc")
      .agg(count("*").as("n"))
      .orderBy("loinc")
      .collect()
      .foreach(r => println(s"  $r"))
    println("rejects by reason:")
    rejects.groupBy("reason").agg(count("*").as("n")).collect().foreach(r => println(s"  $r"))

    val perSection = sentences.groupBy("setId", "version", "loinc").agg(count("*").as("n"))
    println("sentences per section (median, maximum), by LOINC code and overall:")
    perSection
      .groupBy("loinc")
      .agg(percentile_approx(col("n"), lit(0.5), lit(10000)).as("median"), max("n").as("max"))
      .orderBy("loinc")
      .collect()
      .foreach(r => println(s"  $r"))
    perSection
      .agg(percentile_approx(col("n"), lit(0.5), lit(10000)).as("median"), max("n").as("max"))
      .collect()
      .foreach(r => println(s"  all $r"))
    println(s"sentences total: ${sentences.count()}")

    val offsetsOk = sentences
      .join(
        selected.select("setId", "version", "loinc", "text").withColumnRenamed("text", "sectionText"),
        Seq("setId", "version", "loinc")
      )
      .as[(String, Int, String, Int, Int, Int, String, String)]
      .filter { case (_, _, _, _, s, e, t, section) => section.substring(s, e) != t }
      .count()
    println(s"sentences whose offsets do not reproduce the text: $offsetsOk")

    val refs = versions.filter(col("isReference")).groupBy("rxcui").agg(max("version").as("version"))
    val current = versions
      .filter(col("isReference"))
      .join(refs, Seq("rxcui", "version"))
      .select("setId", "version")
      .distinct()
    val n = current.count()
    println(s"current reference label versions: $n")
    println("reference labels lacking each searched code:")
    Loinc.searched.foreach { code =>
      val having = sections.filter(col("loinc") === code).select("setId", "version").distinct()
      println(s"  $code  ${current.join(having, Seq("setId", "version"), "left_anti").count()}")
    }
    val oldFormat = sections
      .filter(col("loinc").isin(Loinc.Warnings, Loinc.Precautions))
      .select("setId", "version")
      .distinct()
    println(s"  reference labels with neither 43685-7 nor an old-format code: ${current
        .join(sections.filter(col("loinc") === Loinc.WarningsAndPrecautions).select("setId", "version").distinct(), Seq("setId", "version"), "left_anti")
        .join(oldFormat, Seq("setId", "version"), "left_anti")
        .count()}")
    spark.stop()
  }
}
