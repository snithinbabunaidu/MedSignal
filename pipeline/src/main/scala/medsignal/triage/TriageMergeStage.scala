package medsignal.triage

import medsignal.common.{Cadence, Delta, Reject, Rejects, RunContext, Settings, Stage, StageResult, Tables}
import medsignal.publish.ServingDb
import org.apache.spark.sql.SparkSession
import org.apache.spark.sql.functions.{col, lit}
import org.slf4j.LoggerFactory

/** Copies the triage events of the serving database into `results.TriageDecision`. Runs at the start of every
  * run.
  *
  * Every event is read on every run: the table holds a person's decisions, so it is small, and the serving
  * database is the only place a decision is first stored. An event already in the result table is left as it
  * is, and an event that was rejected is not rejected a second time, so a run with no new decision writes
  * nothing. If `results.TriageDecision` is lost, the next run imports every event again.
  *
  * @param database
  *   the serving database; tests pass one in memory
  */
final class TriageMergeStage(database: () => ServingDb) extends Stage {

  def this() = this(() => ServingDb.load(Settings.config))

  import TriageMergeStage._

  val name: String = Name

  val cadences: Set[Cadence] = Cadence.all.toSet

  def run(ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val db = database()
    val events = TriageEventReader.read(db.url, db.user, db.password).collect().toSeq
    addCasesColumn()
    val imported = Delta.readOrEmpty[TriageDecision](Path).map(d => (d.eventId, d.cases)).collect().toMap
    val (unusable, usable) =
      events.partitionMap(e => TriageStatus.validate(e).left.map(reason => (e, reason)))

    // an event stored without its cases is stored again once they can be read
    val fresh = usable
      .filter(d => imported.get(d.eventId).forall(stored => stored.isEmpty && d.cases.isDefined))
      .distinctBy(_.eventId)
    if (fresh.nonEmpty) Delta.merge(fresh.toDS(), Path, Seq("eventId"))

    val rejectedBefore = Delta
      .readOrEmpty[Reject](Tables.ops("rejects"))
      .filter(col("source") === Source)
      .map(_.raw)
      .collect()
      .toSet
    val rejects = unusable
      .map { case (event, reason) =>
        Reject(Source, TriageEventReader.Table, 0L, TriageStatus.describe(event), reason, ctx.runId)
      }
      .filterNot(r => rejectedBefore(r.raw))
      .distinctBy(_.raw)
    if (rejects.nonEmpty) Rejects.write(rejects.toDS())

    log.info(
      s"$Name: ${events.length} events read, ${fresh.length} new decisions stored, ${rejects.length} rejected"
    )
    StageResult(events.length.toLong, fresh.length.toLong, rejects.length.toLong)
  }
}

object TriageMergeStage {

  val Name: String = "triage.merge"

  /** `source` of a reject raised here. */
  val Source: String = "triage_event"

  def Path: String = Tables.results("TriageDecision")

  private val log = LoggerFactory.getLogger(classOf[TriageMergeStage])

  /** Rewrites a table stored before decisions carried their cases, with the column empty. */
  private def addCasesColumn()(implicit spark: SparkSession): Unit =
    if (Delta.exists(Path)) {
      val stored = spark.read.format("delta").load(Path)
      if (!stored.columns.contains("cases"))
        stored
          .withColumn("cases", lit(null).cast("long"))
          .write
          .format("delta")
          .mode("overwrite")
          .option("overwriteSchema", "true")
          .save(Path)
    }
}
