package medsignal.raw.reference.warnings

import medsignal.common.{Cadence, Delta, Reject, Rejects, RunContext, Settings, Stage, StageResult, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.SparkSession

/** Loads `<dataDir>/reference/fda_warnings.csv` into the raw table `raw.fda_warning`.
  *
  * The table is a full snapshot of the file on every run: re-running never duplicates rows and a row removed
  * from the file disappears. Every target is checked against `raw.formulary`, so that stage runs first. Every
  * other task reads the table, not the file.
  */
class FdaWarningStage extends Stage {

  val name: String = "raw.fda_warning"

  /** The file is tiny and every run needs it. */
  val cadences: Set[Cadence] = Cadence.all.toSet

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    val formulary = Delta.readOrEmpty[FormularyDrug](Tables.raw("formulary")).collect().toSeq
    if (formulary.isEmpty) throw new IllegalStateException(FdaWarningStage.NoFormulary)

    val path = s"${Settings.referenceDir}/${FdaWarningStage.FileName}"
    val lines = spark.read.textFile(path).rdd.zipWithIndex().collect().sortBy(_._2).toList

    lines match {
      case Nil => throw new IllegalStateException(s"$path is empty: it must have a header line")
      case (header, _) :: data =>
        // line numbers are 1-based and the header is line 1
        val numbered = data.map { case (line, index) => (index + 1, line) }
        val loaded = FdaWarningParser.load(header, numbered, WarningTargets.of(formulary))
        val rejects = loaded.rejects.map(r =>
          Reject(FdaWarningStage.Source, FdaWarningStage.FileName, r.line, r.raw, r.reason, ctx.runId)
        )
        Delta.overwrite(loaded.rows.toDS(), Tables.raw("fda_warning"))
        Rejects.write(rejects.toDS())
        StageResult(
          rowsIn = data.length.toLong,
          rowsOut = loaded.rows.length.toLong,
          rowsRejected = rejects.length.toLong
        )
    }
  }
}

object FdaWarningStage {
  val FileName: String = "fda_warnings.csv"
  val Source: String = "fda_warning"
  val NoFormulary: String = "raw.formulary is empty; run raw.formulary first"
}
