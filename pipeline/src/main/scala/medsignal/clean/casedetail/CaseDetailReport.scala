package medsignal.clean.casedetail

import medsignal.clean.cases.Case
import medsignal.common.{Delta, SparkSessions, Tables}
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.col

/** One detail table measured against its key and against `clean.case`. */
final case class TableMeasure(
    table: String,
    rows: Long,
    distinctKeys: Long,
    caseIds: Long,
    caseIdsNotInCase: Long
) {
  def keyIsUnique: Boolean = rows == distinctKeys
}

/** The checks `docs/results/S3.md` reports: each primary key is unique, and every case is in `clean.case`. */
object CaseDetailReport {

  val Keys: Seq[(String, Seq[String])] = Seq(
    "case_drug" -> Seq("caseid", "rxcui"),
    "case_reaction" -> Seq("caseid", "term"),
    "case_outcome" -> Seq("caseid", "outcome"),
    "case_indication" -> Seq("caseid", "rxcui", "term")
  )

  def measure(table: String, keys: Seq[String])(implicit spark: SparkSession): TableMeasure = {
    import spark.implicits._
    val rows = spark.read.format("delta").load(Tables.clean(table))
    val cases = Delta.read[Case](Tables.clean("case")).select(col("caseid"))
    val caseIds = rows.select(col("caseid")).distinct()
    TableMeasure(
      table,
      rows.count(),
      rows.select(keys.map(col): _*).distinct().count(),
      caseIds.count(),
      caseIds.join(cases, Seq("caseid"), "left_anti").count()
    )
  }

  /** `sbt "pipeline/runMain medsignal.clean.casedetail.CaseDetailReport"` */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal case detail report")
    try {
      import spark.implicits._
      val cases = Delta.read[Case](Tables.clean("case")).count()
      val measures = LargeJoins(spark)(Keys.map { case (table, keys) => measure(table, keys) })
      val lines = measures.map { m =>
        s"| ${m.table} | ${m.rows} | ${m.distinctKeys} | ${if (m.keyIsUnique) "yes" else "NO"} | ${m.caseIds} | " +
          s"${m.caseIdsNotInCase} |"
      }
      val withDrug = measures.find(_.table == "case_drug").map(_.caseIds).getOrElse(0L)
      println(
        (Seq(
          s"cases in clean.case: $cases",
          "| Table | Rows | Distinct keys | Key unique | Cases | Cases not in clean.case |",
          "|---|---|---|---|---|---|"
        ) ++ lines :+
          f"cases with at least one resolved suspect drug: $withDrug of $cases (${withDrug * 100.0 / cases.max(1L)}%.2f%%)")
          .mkString("\n")
      )
    } finally spark.stop()
  }
}
