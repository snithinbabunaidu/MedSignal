package medsignal.raw.reference.formulary

import medsignal.common.{Cadence, Delta, Reject, Rejects, RunContext, Settings, Stage, StageResult, Tables}

/** Loads `<dataDir>/reference/formulary.csv` into the raw table `raw.formulary`.
  *
  * The table is a full snapshot of the file on every run: re-running never duplicates rows and a row removed
  * from the file disappears. Every other task reads the table, not the file.
  */
class FormularyStage extends Stage {

  val name: String = "raw.formulary"

  /** The file is tiny and every run needs it. */
  val cadences: Set[Cadence] = Cadence.all.toSet

  def run(ctx: RunContext): StageResult = {
    val spark = ctx.spark
    import spark.implicits._

    val path = s"${Settings.referenceDir}/${FormularyStage.FileName}"
    val lines = spark.read.textFile(path).rdd.zipWithIndex().collect().sortBy(_._2).toList

    lines match {
      case Nil => throw new IllegalStateException(s"$path is empty: it must have a header line")
      case (header, _) :: data =>
        // line numbers are 1-based and the header is line 1
        val loaded = FormularyParser.load(header, data.map { case (line, index) => (index + 1, line) })
        val rejects = loaded.rejects.map(r =>
          Reject("formulary", FormularyStage.FileName, r.line, r.raw, r.reason, ctx.runId)
        )
        Delta.overwrite(loaded.rows.toDS(), Tables.raw("formulary"))
        Rejects.write(rejects.toDS())
        StageResult(
          rowsIn = data.length.toLong,
          rowsOut = loaded.rows.length.toLong,
          rowsRejected = rejects.length.toLong
        )
    }
  }
}

object FormularyStage {
  val FileName: String = "formulary.csv"
}
