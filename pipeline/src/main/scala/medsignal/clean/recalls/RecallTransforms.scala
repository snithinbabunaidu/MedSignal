package medsignal.clean.recalls

import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.sql.Date
import java.time.LocalDate
import java.time.format.{DateTimeFormatter, ResolverStyle}

import scala.util.Try

import medsignal.common.Reject
import medsignal.identity.{DrugIdentity, DrugNames}
import medsignal.raw.recalls.RecallRaw
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.{col, row_number, when}

/** From `raw.recall_raw` to `clean.recall` rows. C3 reuses `clean` for the weekly merge. */
object RecallTransforms {

  val Source: String = "recalls"
  val InputTable: String = "raw.recall_raw"

  val EmptyRecallNumber: String = "empty recall_number"
  val BadReportDate: String = "report_date does not parse"

  private val Ymd = DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT)

  /** An openFDA date, `yyyyMMdd`. */
  def parseDate(s: String): Option[Date] =
    Option(s).map(_.trim).filter(_.nonEmpty).flatMap(v => Try(Date.valueOf(LocalDate.parse(v, Ymd))).toOption)

  /** The openFDA query that returns the one record. */
  def sourceUrl(recallNumber: String): String =
    "https://api.fda.gov/drug/enforcement.json?search=recall_number:" +
      URLEncoder.encode("\"" + recallNumber + "\"", UTF_8)

  /** The record of each recall with the newest report date, then the most final status. */
  def latest(raw: Dataset[RecallRaw]): Dataset[RecallRaw] = {
    import raw.sparkSession.implicits._
    val rank = when(col("status") === "Terminated", 3)
      .when(col("status") === "Completed", 2)
      .when(col("status") === "Ongoing", 1)
      .otherwise(0)
    val w = Window.partitionBy("recall_number").orderBy(col("report_date").desc, rank.desc)
    raw
      .withColumn("_n", row_number().over(w))
      .filter(col("_n") === 1)
      .drop("_n")
      .as[RecallRaw]
  }

  /** Text fields trimmed and dates parsed; `rxcui` is filled later. A row without a recall number or with a
    * report date that does not parse becomes a `Reject`.
    */
  def validate(r: RecallRaw, runId: String): CheckedRecall = {
    val number = Option(r.recall_number).map(_.trim).getOrElse("")
    def reject(reason: String) =
      CheckedRecall(None, Some(Reject(Source, InputTable, 0L, number, reason, runId)))
    if (number.isEmpty) reject(EmptyRecallNumber)
    else
      parseDate(r.report_date) match {
        case None             => reject(BadReportDate)
        case Some(reportDate) =>
          CheckedRecall(
            Some(
              RecallClean(
                recallNumber = number,
                rxcui = None,
                classification = trim(r.classification),
                status = trim(r.status),
                reason = trim(r.reason_for_recall),
                productText = trim(r.product_description),
                firm = trim(r.recalling_firm),
                initiationDate = parseDate(r.recall_initiation_date),
                reportDate = reportDate,
                terminationDate = r.termination_date.flatMap(parseDate),
                sourceUrl = sourceUrl(number)
              )
            ),
            None
          )
      }
  }

  /** The ingredients of the earliest candidate that resolved. Of several, a formulary ingredient, then the
    * lowest `rxcui` as a number.
    */
  def chooseRxcui(found: Seq[RecallIngredient], formulary: Set[String]): Option[String] =
    if (found.isEmpty) None
    else {
      val first = found.map(_.position).min
      val atFirst = found.filter(_.position == first).map(_.rxcui).distinct.sortBy(numeric)
      atFirst.find(formulary.contains).orElse(atFirst.headOption)
    }

  private def numeric(rxcui: String): (Long, String) = (Try(rxcui.toLong).getOrElse(Long.MaxValue), rxcui)

  /** Clean rows (one per recall, unresolved ones kept with `rxcui` empty) and rejects. Calls
    * `DrugIdentity.ensureResolved`, which appends new names to `clean.drug_xref`.
    */
  def clean(raw: Dataset[RecallRaw], formulary: Dataset[FormularyDrug], runId: String)(implicit
      spark: SparkSession
  ): (Dataset[RecallClean], Dataset[Reject]) = {
    import spark.implicits._
    val checked = latest(raw).map(validate(_, runId))
    val rows = checked.flatMap(_.row)
    val rejects = checked.flatMap(_.reject)

    val candidates = rows.flatMap(r =>
      ProductText.candidates(r.productText).zipWithIndex.map { case (name, i) =>
        RecallCandidate(r.recallNumber, i, name)
      }
    )
    val xref = DrugIdentity
      .ensureResolved(candidates.map(_.name).distinct())
      .filter($"rxcui".isNotNull)
      .select($"rawName", $"rxcui")
    val found = candidates
      .map(c => (c.recallNumber, c.position, DrugNames.key(c.name)))
      .toDF("recallNumber", "position", "rawName")
      .join(xref, Seq("rawName"))
      .select($"recallNumber", $"position", $"rxcui")
      .as[RecallIngredient]

    val onFormulary = spark.sparkContext.broadcast(formulary.map(_.rxcui).collect().toSet)
    val chosen = found
      .groupByKey(_.recallNumber)
      .flatMapGroups((number, group) =>
        chooseRxcui(group.toSeq, onFormulary.value).map(RecallRxcui(number, _)).toSeq
      )

    val resolved = rows
      .drop("rxcui")
      .join(chosen, Seq("recallNumber"), "left")
      .select(Columns.map(col): _*)
      .as[RecallClean]
    (resolved, rejects)
  }

  /** The columns of `RecallClean`, in order. */
  private val Columns: Seq[String] = Seq(
    "recallNumber",
    "rxcui",
    "classification",
    "status",
    "reason",
    "productText",
    "firm",
    "initiationDate",
    "reportDate",
    "terminationDate",
    "sourceUrl"
  )

  private def trim(s: String): String = Option(s).map(_.trim).getOrElse("")
}
