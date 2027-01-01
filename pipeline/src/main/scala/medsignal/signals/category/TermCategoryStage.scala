package medsignal.signals.category

import java.util.Locale

import medsignal.common.{Cadence, Delta, Reject, Rejects, RunContext, Settings, Stage, StageResult, Tables}

/** Loads `<dataDir>/reference/term_categories.csv` into results `TermCategory`, a full snapshot of the file
  * on every run. The list was drafted from word patterns and has not been checked by a pharmacist; MedDRA's
  * hierarchy is not used.
  */
final class TermCategoryStage extends Stage {

  import TermCategoryStage._

  val name: String = Name

  val cadences: Set[Cadence] = Cadence.all.toSet

  def run(ctx: RunContext): StageResult = {
    val spark = ctx.spark
    import spark.implicits._

    val path = s"${Settings.referenceDir}/$FileName"
    val lines = spark.read
      .option("header", "true")
      .option("escape", "\"")
      .csv(path)
      .select("term", "category")
      .as[(Option[String], Option[String])]
      .collect()
      .toSeq

    val parsed = lines.map { case (term, category) => parse(term, category) }
    val rows = parsed.collect { case Right(row) => row }.distinct
    val repeated = rows.groupBy(_.term).filter(_._2.size > 1).keys.toSeq.sorted
    if (repeated.nonEmpty)
      throw new IllegalStateException(
        s"$path gives more than one category to: ${repeated.take(10).mkString(", ")}"
      )
    val rejects = parsed.collect { case Left((raw, reason)) =>
      Reject("term_category", FileName, 0L, raw, reason, ctx.runId)
    }
    Delta.overwrite(rows.toDS().coalesce(1), Path)
    Rejects.write(rejects.toDS())
    StageResult(lines.length.toLong, rows.length.toLong, rejects.length.toLong)
  }
}

object TermCategoryStage {

  val Name: String = "signals.category"

  val FileName: String = "term_categories.csv"

  def Path: String = Tables.results("TermCategory")

  /** The row with the term upper-cased, or the line and why it cannot be used. */
  def parse(term: Option[String], category: Option[String]): Either[(String, String), TermCategory] = {
    val t = term.map(_.trim.toUpperCase(Locale.ROOT)).getOrElse("")
    val c = category.map(_.trim.toLowerCase(Locale.ROOT)).getOrElse("")
    val raw = s"$t,$c"
    if (t.isEmpty) Left((raw, "blank term"))
    else if (!TermCategory.Categories(c)) Left((raw, s"unknown category '$c'"))
    else Right(TermCategory(t, c))
  }
}
