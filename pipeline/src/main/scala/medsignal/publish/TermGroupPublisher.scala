package medsignal.publish

import medsignal.common.RunContext
import medsignal.signals.group.TermGroups
import org.apache.spark.sql.{DataFrame, SparkSession}

/** `term_group`: per grouped signal term, the other terms counted in it. */
final class TermGroupPublisher extends Publisher {

  val table: String = "term_group"

  val ddl: Seq[String] = Seq(
    "CREATE TABLE IF NOT EXISTS term_group (term VARCHAR PRIMARY KEY, members VARCHAR NOT NULL)"
  )

  val columns: Seq[String] = Seq("term", "members")

  def frame(ctx: RunContext): DataFrame = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val rows = TermGroups.load().members.toSeq.map { case (group, terms) => (group, terms.mkString("; ")) }
    rows.toDF("term", "members")
  }
}
