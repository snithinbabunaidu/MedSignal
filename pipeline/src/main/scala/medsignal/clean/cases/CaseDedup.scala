package medsignal.clean.cases

import java.util.Locale

import medsignal.raw.faers.{FaersDeleted, FaersDemo}
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.{col, row_number}

/** From every version of every case to one row per case. The transforms have no side effects, so the
  * incremental load (C2) can call them on a single quarter.
  */
object CaseDedup {

  val MaxAgeYears: Double = 120.0

  /** The highest `caseversion` of each `caseid`. When a version is repeated in two quarterly files, the row
    * from the later file wins, and then the higher `primaryid`, so the result does not depend on row order.
    */
  def latestVersions(demo: Dataset[FaersDemo]): Dataset[FaersDemo] = {
    import demo.sparkSession.implicits._
    val newestFirst = Window
      .partitionBy(col("caseid"))
      .orderBy(col("caseversion").desc, col("quarter").desc, col("primaryid").desc)
    demo.withColumn("rn", row_number().over(newestFirst)).where(col("rn") === 1).drop("rn").as[FaersDemo]
  }

  /** A `caseid` on any deleted list is removed, whatever quarter the list came from. */
  def dropDeleted(demo: Dataset[FaersDemo], deleted: Dataset[FaersDeleted]): Dataset[FaersDemo] = {
    import demo.sparkSession.implicits._
    demo.join(deleted.select(col("caseid")).distinct(), Seq("caseid"), "left_anti").as[FaersDemo]
  }

  def toCase(demo: Dataset[FaersDemo]): Dataset[Case] = {
    import demo.sparkSession.implicits._
    demo.map(caseOf)
  }

  def build(demo: Dataset[FaersDemo], deleted: Dataset[FaersDeleted]): Dataset[Case] =
    toCase(dropDeleted(latestVersions(demo), deleted))

  /** One raw DEMO row as a case. Pure. */
  def caseOf(demo: FaersDemo): Case = {
    val received = CaseDates.parse(demo.fda_dt)
    Case(
      caseid = demo.caseid,
      primaryid = demo.primaryid,
      caseversion = demo.caseversion,
      quarter = quarterOf(demo),
      receivedDate = received.map(_.date),
      dateIsPartial = received.exists(_.isPartial),
      ageYears = ageYears(demo.age, demo.age_cod),
      sex = demo.sex.map(_.trim.toUpperCase(Locale.ROOT)).filter(s => s == "M" || s == "F"),
      country = text(demo.occr_country),
      reporterType = text(demo.occp_cod)
    )
  }

  /** The quarter the case was first received: of `init_fda_dt` when that is a date, otherwise of `fda_dt`,
    * otherwise the quarter of the file.
    */
  def quarterOf(demo: FaersDemo): String =
    CaseDates
      .parse(demo.init_fda_dt)
      .orElse(CaseDates.parse(demo.fda_dt))
      .map(parsed => CaseDates.quarterOf(parsed.date))
      .getOrElse(demo.quarter)

  /** The age in years from the age and its unit code: `YR` as is, `DEC` times 10, `MON`, `WK`, `DY` and `HR`
    * divided down. An unknown or missing code, or a result outside 0 to 120, gives nothing.
    */
  def ageYears(age: Option[Double], code: Option[String]): Option[Double] =
    for {
      value <- age
      unit <- code.map(_.trim.toUpperCase(Locale.ROOT))
      years <- unit match {
        case "YR"  => Some(value)
        case "DEC" => Some(value * 10.0)
        case "MON" => Some(value / 12.0)
        case "WK"  => Some(value / 52.18)
        case "DY"  => Some(value / 365.25)
        case "HR"  => Some(value / 8766.0)
        case _     => None
      }
      if years >= 0.0 && years <= MaxAgeYears
    } yield years

  private def text(value: Option[String]): Option[String] = value.map(_.trim).filter(_.nonEmpty)
}
