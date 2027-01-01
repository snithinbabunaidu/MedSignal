package medsignal.triage

import scala.util.{Try, Using}

import medsignal.publish.ServingDb
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{col, lit}
import org.slf4j.LoggerFactory

/** Reads the one serving table the application writes: `triage_event`, every decision ever made. The
  * application only inserts into it and the publish job never touches it.
  */
object TriageEventReader {

  val Table: String = "triage_event"

  private val log = LoggerFactory.getLogger(getClass)

  /** True when the serving database has the table. Fails with a message naming the database when it cannot be
    * reached.
    */
  def tableExists(url: String, user: String, password: String): Boolean =
    Try(Using.resource(ServingDb(url, user, password).connect())(ServingDb.tables(_).contains(Table)))
      .fold(
        e =>
          throw new IllegalStateException(
            s"cannot reach the serving database at ${url.takeWhile(_ != '?')}: ${e.getMessage}",
            e
          ),
        identity
      )

  /** Every event, as stored. Empty when the table does not exist yet, which is the case until the application
    * has started once.
    */
  def read(url: String, user: String, password: String)(implicit
      spark: SparkSession
  ): Dataset[TriageDecision] = {
    import spark.implicits._
    if (!tableExists(url, user, password)) {
      log.info(s"no $Table table in the serving database yet: no triage decisions to read")
      spark.emptyDataset[TriageDecision]
    } else {
      val events = spark.read
        .format("jdbc")
        .option("url", url)
        .option("dbtable", Table)
        .option("user", user)
        .option("password", password)
        .option("driver", ServingDb.driverFor(url))
        .load()
      // a database the application has not opened since cases were stored has no such column
      val cases =
        if (events.columns.exists(_.equalsIgnoreCase("cases"))) col("cases") else lit(null)
      events
        .select(
          col("event_id").cast("string").as("eventId"),
          col("rxcui").cast("string").as("rxcui"),
          col("term").cast("string").as("term"),
          col("decision").cast("string").as("decision"),
          col("note").cast("string").as("note"),
          col("user_name").cast("string").as("user"),
          col("decided_at").cast("timestamp").as("decidedAt"),
          cases.cast("long").as("cases")
        )
        .as[TriageDecision]
    }
  }
}
