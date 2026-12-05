package medsignal.clean.cases

import java.sql.Date
import java.time.LocalDate

import scala.util.Try
import scala.util.matching.Regex

/** A date read from FAERS text. `isPartial` is true when the text gave only a year, or a year and a month,
  * and the date is the earliest one consistent with it.
  */
final case class ParsedDate(date: Date, isPartial: Boolean)

/** Pure date functions for FAERS, whose dates are text: `YYYYMMDD`, `YYYYMM` or `YYYY`. */
object CaseDates {

  private val Full: Regex = """(\d{4})(\d{2})(\d{2})""".r
  private val YearMonth: Regex = """(\d{4})(\d{2})""".r
  private val Year: Regex = """(\d{4})""".r

  private val EarliestYear = 1900

  /** Eight digits are a full date. Six digits are a year and a month and give the first day of the month;
    * four digits are a year and give 1 January; both are partial. Anything else, an impossible date (month
    * 13, 30 February) or a year before 1900 gives nothing.
    */
  def parse(raw: Option[String]): Option[ParsedDate] =
    raw.map(_.trim).flatMap {
      case Full(y, m, d)   => dateOf(y.toInt, m.toInt, d.toInt).map(ParsedDate(_, isPartial = false))
      case YearMonth(y, m) => dateOf(y.toInt, m.toInt, 1).map(ParsedDate(_, isPartial = true))
      case Year(y)         => dateOf(y.toInt, 1, 1).map(ParsedDate(_, isPartial = true))
      case _               => None
    }

  /** 2024-08-15 gives `2024Q3`. */
  def quarterOf(d: Date): String = {
    val local = d.toLocalDate
    s"${local.getYear}Q${(local.getMonthValue - 1) / 3 + 1}"
  }

  private def dateOf(year: Int, month: Int, day: Int): Option[Date] =
    if (year < EarliestYear) None
    else Try(LocalDate.of(year, month, day)).toOption.map(Date.valueOf)
}
