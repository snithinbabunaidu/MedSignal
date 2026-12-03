package medsignal.raw.trials

import org.apache.spark.sql.types._

/** Row of `raw.trial_adverse_event`: one trial, arm, term and seriousness, as received. */
final case class TrialAdverseEvent(
    nctId: String,
    intervention: String,
    rxcui: Option[String],
    term: String,
    serious: Boolean,
    affected: Long,
    atRisk: Long
)

object TrialAdverseEvent {

  private def struct(fields: (String, DataType)*): StructType =
    StructType(fields.map { case (name, dataType) => StructField(name, dataType) })

  private val stat =
    struct("groupId" -> StringType, "numAffected" -> LongType, "numAtRisk" -> LongType)

  private val event = struct("term" -> StringType, "stats" -> ArrayType(stat))

  private val module = struct(
    "eventGroups" -> ArrayType(struct("id" -> StringType, "title" -> StringType)),
    "seriousEvents" -> ArrayType(event),
    "otherEvents" -> ArrayType(event)
  )

  private val study = struct(
    "protocolSection" -> struct("identificationModule" -> struct("nctId" -> StringType)),
    "resultsSection" -> struct("adverseEventsModule" -> module)
  )

  /** One page of the studies API: only the fields that are used. */
  val pageSchema: StructType = struct("studies" -> ArrayType(study))
}
