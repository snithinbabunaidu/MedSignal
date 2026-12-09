package medsignal.incremental.faers

import medsignal.clean.casedetail.LargeJoins
import medsignal.common.{Delta, SparkSessions}
import org.apache.spark.sql.SparkSession

/** One table in two data folders.
  *
  * @param onlyLeft
  *   distinct rows that the left folder has and the right one lacks
  * @param onlyRight
  *   distinct rows that the right folder has and the left one lacks
  */
final case class TableDifference(
    table: String,
    leftRows: Long,
    rightRows: Long,
    onlyLeft: Long,
    onlyRight: Long
) {
  def equal: Boolean = leftRows == rightRows && onlyLeft == 0L && onlyRight == 0L
}

/** Compares the clean and result tables of two data folders, row for row: the check behind "incremental
  * equals full rebuild" on real data.
  *
  * `sbt "pipeline/runMain medsignal.incremental.faers.CompareDataDirs <left data folder> <right data folder>"`,
  * optionally followed by table names such as `clean/drug_xref` to compare those instead.
  */
object CompareDataDirs {

  val Compared: Seq[String] = Seq(
    "clean/case",
    "clean/case_drug",
    "clean/case_reaction",
    "clean/case_outcome",
    "clean/case_indication",
    "results/AdverseEventStat",
    "results/Signal"
  )

  /** Counts, and the rows of each side that the other lacks. A table missing on both sides compares equal. */
  def compare(table: String, left: String, right: String)(implicit spark: SparkSession): TableDifference = {
    def rows(root: String) = {
      val path = s"$root/$table"
      if (Delta.exists(path)) Some(spark.read.format("delta").load(path)) else None
    }
    (rows(left), rows(right)) match {
      case (Some(l), Some(r)) =>
        // the columns are put in the same order, so that a row means the same on both sides
        val columns = l.columns.sorted.toSeq
        val (a, b) = (l.selectExpr(columns: _*), r.selectExpr(columns: _*))
        TableDifference(table, a.count(), b.count(), a.except(b).count(), b.except(a).count())
      case (Some(l), None) => val n = l.count(); TableDifference(table, n, 0L, n, 0L)
      case (None, Some(r)) => val n = r.count(); TableDifference(table, 0L, n, 0L, n)
      case (None, None)    => TableDifference(table, 0L, 0L, 0L, 0L)
    }
  }

  /** A few of the rows of `left` that `right` lacks, as text, to see what differs. */
  def sample(table: String, left: String, right: String, limit: Int = 5)(implicit
      spark: SparkSession
  ): Seq[String] = {
    val (l, r) =
      (spark.read.format("delta").load(s"$left/$table"), spark.read.format("delta").load(s"$right/$table"))
    val columns = l.columns.sorted.toSeq
    l.selectExpr(columns: _*).except(r.selectExpr(columns: _*)).limit(limit).collect().toSeq.map(_.toString)
  }

  def main(args: Array[String]): Unit = args.toSeq match {
    case Seq(left, right, tables @ _*) =>
      implicit val spark: SparkSession = SparkSessions.create("medsignal compare data folders")
      try {
        val chosen = if (tables.isEmpty) Compared else tables
        val differences = LargeJoins(spark)(chosen.map(compare(_, left, right)))
        println("| Table | Rows left | Rows right | Only left | Only right | Equal |")
        println("|---|---|---|---|---|---|")
        differences.foreach { d =>
          println(
            s"| ${d.table} | ${d.leftRows} | ${d.rightRows} | ${d.onlyLeft} | ${d.onlyRight} | ${if (d.equal) "yes"
              else "NO"} |"
          )
        }
        differences.filterNot(_.equal).filter(d => d.leftRows > 0L && d.rightRows > 0L).foreach { d =>
          println(s"only left in ${d.table}:")
          LargeJoins(spark)(sample(d.table, left, right)).foreach(row => println(s"  $row"))
          println(s"only right in ${d.table}:")
          LargeJoins(spark)(sample(d.table, right, left)).foreach(row => println(s"  $row"))
        }
      } finally spark.stop()
    case _ =>
      System.err.println("usage: CompareDataDirs <left data folder> <right data folder> [table ...]")
      sys.exit(1)
  }
}
