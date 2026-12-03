package medsignal.raw.rxnorm

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.security.MessageDigest

import scala.util.Try

import medsignal.common.{Cadence, Delta, Reject, Rejects, RunContext, RunManifest, StageResult, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{Column, Row, SparkSession}
import org.apache.spark.sql.functions.{col, explode, filter, input_file_name, regexp_extract, size, when}
import org.apache.spark.sql.types.{ArrayType, StringType, StructField, StructType}
import org.slf4j.LoggerFactory

/** What one saved response holds.
  *
  * @param corrupt
  *   the file is not JSON
  * @param entries
  *   how many entries have both a class identifier and a class name
  * @param classes
  *   how many of those are classes of the ingredient itself, not of a combination that contains it
  */
final case class RxClassFile(rxcui: String, corrupt: Boolean, entries: Int, classes: Int)

/** The `raw.rxclass` part of the stage `raw.rxnorm`: the drug classes of the formulary ingredients. */
object RxClassLoader {

  val Source: String = "rxclass"

  val Unparseable: String = "unparseable response"
  val NoClass: String = "no class returned"

  private val CorruptColumn = "_corrupt_record"

  /** RxClass answers a question about an ingredient with the classes of the ingredient and of its salts, and
    * also with the classes of every combination that contains it: each entry names the concept it is about in
    * `minConcept`. An entry about a concept of this term type (a multiple ingredient) says what the
    * combination is, not what the ingredient is, so it is not written to the table.
    */
  val CombinationType: String = "MIN"

  /** `rxclassDrugInfoList.rxclassDrugInfo[]`, each with `minConcept { rxcui, name, tty }` and
    * `rxclassMinConceptItem { classId, className, classType }`. Other fields of the response are not read.
    */
  val ResponseSchema: StructType = {
    val concept = StructType(
      Seq(StructField("rxcui", StringType), StructField("name", StringType), StructField("tty", StringType))
    )
    val item = StructType(
      Seq(
        StructField("classId", StringType),
        StructField("className", StringType),
        StructField("classType", StringType)
      )
    )
    val info = StructType(Seq(StructField("minConcept", concept), StructField("rxclassMinConceptItem", item)))
    val list = StructType(Seq(StructField("rxclassDrugInfo", ArrayType(info))))
    StructType(Seq(StructField("rxclassDrugInfoList", list), StructField(CorruptColumn, StringType)))
  }

  private val log = LoggerFactory.getLogger("medsignal.raw.rxnorm.RxClassLoader")

  /** Why a saved response gives no rows, or `None` when it gives some. A response whose only classes are
    * those of combinations gives none.
    */
  def rejectReason(file: RxClassFile): Option[String] =
    if (file.corrupt) Some(Unparseable) else if (file.classes == 0) Some(NoClass) else None

  /** The unit recorded in the run manifest: the first 16 hex characters of the SHA-256 of the sorted
    * identifiers joined by commas. It changes exactly when the set of formulary drugs changes.
    */
  def listId(rxcuis: Seq[String]): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(rxcuis.distinct.sorted.mkString(",").getBytes(UTF_8))
      .map(b => f"${b & 0xff}%02x")
      .mkString
      .take(16)

  /** Replaces the table with the classes of every drug in `raw.formulary`. A response already on disk is not
    * fetched again, except under the `Full` cadence.
    *
    * @param today
    *   the watermark recorded in the run manifest, `yyyyMMdd`
    */
  def load(ctx: RunContext, client: RxClassClient, today: String): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._

    val rxcuis =
      Delta.readOrEmpty[FormularyDrug](Tables.raw("formulary")).map(_.rxcui).distinct().collect().sorted.toSeq

    if (rxcuis.isEmpty) {
      log.info("raw.formulary is empty; run raw.formulary first")
      StageResult(0L, 0L, 0L)
    } else {
      val wanted = if (ctx.cadence == Cadence.Full) rxcuis else rxcuis.filterNot(client.isSaved)
      val failed = wanted.flatMap(rxcui => client.fetch(rxcui).left.toOption.map(rxcui -> _))
      log.info(
        s"rxclass: ${rxcuis.length} formulary drugs, ${wanted.length} requested, ${failed.length} failed"
      )

      val saved = rxcuis.filter(client.isSaved)
      val infos = col("rxclassDrugInfoList.rxclassDrugInfo")
      val named = filter(infos, info => classId(info).isNotNull && className(info).isNotNull)
      val own = filter(named, info => conceptType(info).isNull || conceptType(info) =!= CombinationType)
      val rxcui = regexp_extract(input_file_name(), """([^/]+)\.json$""", 1).as("rxcui")

      // with no response on disk there is nothing to read; the reader does not accept an empty list of files
      val read =
        if (saved.isEmpty) spark.createDataFrame(spark.sparkContext.emptyRDD[Row], ResponseSchema)
        else
          spark.read
            .schema(ResponseSchema)
            .option("multiLine", value = true)
            .option("mode", "PERMISSIVE")
            .option("columnNameOfCorruptRecord", CorruptColumn)
            .json(saved.map(client.path(_).toString): _*)
      val responses = read
        .select(
          rxcui,
          col(CorruptColumn).isNotNull.as("corrupt"),
          when(infos.isNull, 0).otherwise(size(named)).as("entries"),
          when(infos.isNull, 0).otherwise(size(own)).as("classes"),
          own.as("own")
        )
        .cache()

      try {
        val files =
          responses.select($"rxcui", $"corrupt", $"entries", $"classes").as[RxClassFile].collect().toSeq

        val members = responses
          .select($"rxcui", explode($"own").as("info"))
          .select($"rxcui", classId($"info").as("classId"), className($"info").as("className"))
          .as[RxClassMember]
          .distinct()
        Delta.overwrite(members, Tables.raw("rxclass"))
        val rowsIn = files.map(_.entries.toLong).sum
        val ofCombinations = rowsIn - files.map(_.classes.toLong).sum

        // a saved file that gave no record at all (an empty file) is unparseable too
        val unread = saved.filterNot(files.map(_.rxcui).toSet).map(_ -> Unparseable)
        val unusable = files.flatMap(file => rejectReason(file).map(file.rxcui -> _))
        val rejects = (failed.map { case (id, message) => (id, s"request failed: $message", "") } ++
          (unusable ++ unread).map { case (id, reason) => (id, reason, body(client, id)) })
          .map { case (id, reason, raw) => Reject(Source, s"$id.json", 0L, raw, reason, ctx.runId) }
        Rejects.write(rejects.toDS())

        val id = listId(rxcuis)
        RunManifest.record(Source, id, id, Some(today))

        val rowsOut = Delta.read[RxClassMember](Tables.raw("rxclass")).count()
        log.info(
          s"rxclass: $rowsIn class entries, $ofCombinations of them about a combination and not written, " +
            s"$rowsOut rows, ${rejects.length} rejects"
        )
        log.info(s"rxclass classes per formulary drug: ${perDrug(rxcuis, members.collect().toSeq)}")
        rejects.foreach(r => log.info(s"rxclass reject ${r.file}: ${r.reason}"))
        StageResult(rowsIn = rowsIn, rowsOut = rowsOut, rowsRejected = rejects.length.toLong)
      } finally responses.unpersist()
    }
  }

  // the three fields read from one entry of `rxclassDrugInfo`
  private def classId(info: Column): Column = info("rxclassMinConceptItem")("classId")
  private def className(info: Column): Column = info("rxclassMinConceptItem")("className")
  private def conceptType(info: Column): Column = info("minConcept")("tty")

  /** "60 with 1, 8 with 2": how many drugs have each number of classes, fewest first. */
  private def perDrug(rxcuis: Seq[String], members: Seq[RxClassMember]): String = {
    val classes =
      members.groupBy(_.rxcui).map { case (rxcui, rows) => rxcui -> rows.map(_.classId).distinct.size }
    rxcuis
      .groupBy(classes.getOrElse(_, 0))
      .toSeq
      .sortBy(_._1)
      .map { case (n, drugs) => s"${drugs.size} with $n" }
      .mkString(", ")
  }

  /** The start of a saved response, for the `raw` field of a reject. */
  private def body(client: RxClassClient, rxcui: String): String =
    Try(new String(Files.readAllBytes(client.path(rxcui)), UTF_8)).getOrElse("").take(MaxRaw)

  private val MaxRaw = 2000
}
