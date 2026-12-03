package medsignal.download.faers

/** A calendar quarter of FAERS data. */
final case class FaersQuarter(year: Int, q: Int) {

  /** The project's quarter format, for example `2024Q3`. */
  def label: String = s"${year}Q$q"
}

object FaersQuarter {

  private val Pattern = """(?i)(\d{4})q([1-4])""".r

  /** Accepts `2024Q3` and `2024q3`. */
  def parse(s: String): Either[String, FaersQuarter] = s.trim match {
    case Pattern(year, q) => Right(FaersQuarter(year.toInt, q.toInt))
    case other            => Left(s"not a quarter: '$other' (expected the form 2024Q3)")
  }

  implicit val ordering: Ordering[FaersQuarter] = Ordering.by(quarter => (quarter.year, quarter.q))
}
