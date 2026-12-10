package medsignal.backtest.asof

import java.sql.Date
import java.time.YearMonth

/** Arithmetic on quarter names such as `2024Q3`. The names sort correctly as text, so `quarter <= q` on a
  * column is a valid filter.
  */
object Quarters {

  private val Name = """(\d{4})Q([1-4])""".r

  /** `2024Q3` gives `(2024, 3)`; anything else, `2024Q5` included, gives `None`. */
  def parse(q: String): Option[(Int, Int)] = q match {
    case Name(year, n) => Some((year.toInt, n.toInt))
    case _             => None
  }

  /** A number that grows by one per quarter: `year * 4 + (n - 1)`. */
  def index(q: String): Option[Int] = parse(q).map { case (year, n) => year * 4 + (n - 1) }

  def fromIndex(i: Int): String = f"${Math.floorDiv(i, 4)}%04dQ${Math.floorMod(i, 4) + 1}"

  /** The last day of the quarter: `2024Q3` gives 2024-09-30. */
  def endDate(q: String): Option[Date] = parse(q).map { case (year, n) =>
    Date.valueOf(YearMonth.of(year, n * 3).atEndOfMonth())
  }

  /** The quarter a date falls in: 2024-08-15 gives `2024Q3`. */
  def of(d: Date): String = {
    val day = d.toLocalDate
    f"${day.getYear}%04dQ${(day.getMonthValue - 1) / 3 + 1}"
  }

  /** Every quarter from `from` to `to`, both included, in ascending order. Empty when either name is not a
    * quarter or `from` is after `to`.
    */
  def range(from: String, to: String): Seq[String] =
    (for {
      first <- index(from)
      last <- index(to)
    } yield (first to last).map(fromIndex)).getOrElse(Seq.empty)
}
