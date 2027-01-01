package medsignal.signals.group

import java.nio.file.{Files, Paths}
import java.util.Locale

import medsignal.common.Settings
import medsignal.labeltext.labeled.LabeledReaction
import org.apache.spark.sql.{Dataset, Encoder, SparkSession}
import org.apache.spark.sql.functions.{coalesce, col, element_at, lit, typedLit}

/** Terms that name the same problem, read from `<dataDir>/reference/term_groups.csv`. A grouped term is
  * counted, labeled and matched as its group, whose name is itself a reaction term, so that one problem is
  * one signal. The list was drafted by hand for the terms that reach the queue and has not been checked by a
  * pharmacist. Without the file nothing is grouped.
  *
  * @param groupOf
  *   member term to group name; a group name is not a member
  */
final case class TermGroups(groupOf: Map[String, String]) {

  def of(term: String): String = groupOf.getOrElse(term, term)

  /** Group name to its member terms, in order. */
  def members: Map[String, Seq[String]] =
    groupOf.toSeq.groupMap(_._2)(_._1).view.mapValues(_.sorted).toMap

  /** The rows with each `term` replaced by its group. Rows that become equal are kept once. */
  def apply[T: Encoder](rows: Dataset[T]): Dataset[T] =
    if (groupOf.isEmpty) rows
    else
      rows
        .withColumn("term", coalesce(element_at(typedLit(groupOf), col("term")), col("term")))
        .distinct()
        .as[T]

  /** What each label says about a group: the strongest of its terms, a plain mention before a negated one. */
  def labeled(rows: Dataset[LabeledReaction]): Dataset[LabeledReaction] =
    if (groupOf.isEmpty) rows
    else {
      import rows.sparkSession.implicits._
      val map = groupOf
      rows
        .map(r => r.copy(term = map.getOrElse(r.term, r.term)))
        .groupByKey(r => (r.setId, r.version, r.term, r.extractorVersion))
        .reduceGroups((a, b) => TermGroups.stronger(a, b))
        .map(_._2)
    }
}

object TermGroups {

  val FileName: String = "term_groups.csv"

  private def stronger(a: LabeledReaction, b: LabeledReaction): LabeledReaction =
    Seq(a, b).minBy(r => (r.negated, r.loinc, r.startOffset, r.passage))

  /** The groups from `term,group` pairs, upper-cased. A term in two groups, or a group that is itself a
    * member of another, is an error in the file.
    */
  def of(pairs: Seq[(String, String)]): TermGroups = {
    val clean = pairs
      .map { case (t, g) => (t.trim.toUpperCase(Locale.ROOT), g.trim.toUpperCase(Locale.ROOT)) }
      .filter { case (t, g) => t.nonEmpty && g.nonEmpty && t != g }
      .distinct
    val twice = clean.groupBy(_._1).filter(_._2.size > 1).keys.toSeq.sorted
    val chained = clean.map(_._2).toSet.intersect(clean.map(_._1).toSet).toSeq.sorted
    if (twice.nonEmpty || chained.nonEmpty)
      throw new IllegalStateException(
        s"$FileName: in two groups: ${twice.mkString(", ")}; both a group and a member: ${chained.mkString(", ")}"
      )
    TermGroups(clean.toMap)
  }

  def load()(implicit spark: SparkSession): TermGroups = {
    import spark.implicits._
    val path = s"${Settings.referenceDir}/$FileName"
    if (!Files.isRegularFile(Paths.get(path))) TermGroups(Map.empty)
    else
      of(
        spark.read
          .option("header", "true")
          .option("escape", "\"")
          .csv(path)
          .select(coalesce(col("term"), lit("")), coalesce(col("group"), lit("")))
          .as[(String, String)]
          .collect()
          .toSeq
      )
  }
}
