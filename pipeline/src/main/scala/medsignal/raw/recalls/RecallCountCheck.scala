package medsignal.raw.recalls

import medsignal.common.{Delta, SparkSessions, Tables}
import org.apache.spark.sql.{Row, SparkSession}
import org.apache.spark.sql.functions.{col, count, lit, max, min, trim, when}

/** The table against what openFDA reports for the same dates, and how many of its rows hold code text. */
final case class RecallCount(from: String, to: String, inTable: Long, atSource: Long, withCodeText: Long) {
  def difference: Long = inTable - atSource
}

object RecallCountCheck {

  def run(client: OpenFdaClient)(implicit spark: SparkSession): Either[String, RecallCount] = {
    import spark.implicits._
    Delta
      .readOrEmpty[RecallRaw](Tables.raw("recall_raw"))
      .agg(
        min(col("report_date")),
        max(col("report_date")),
        count(lit(1)),
        count(when(trim(col("code_info")) =!= "", lit(1)))
      )
      .collect()
      .headOption
      .collect { case Row(from: String, to: String, n: Long, coded: Long) => (from, to, n, coded) }
      .toRight("raw.recall_raw is empty")
      .flatMap { case (from, to, n, coded) => client.total(from, to).map(RecallCount(from, to, n, _, coded)) }
  }

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal recall count")
    val result =
      try run(OpenFdaClient.fromSettings(Http.fromSettings(), "count"))
      finally spark.stop()
    result match {
      case Right(c) =>
        println(
          s"report_date ${c.from} to ${c.to}: table ${c.inTable}, openFDA ${c.atSource}, " +
            s"difference ${c.difference}, with code_info ${c.withCodeText}"
        )
      case Left(message) =>
        System.err.println(message)
        sys.exit(1)
    }
  }
}
