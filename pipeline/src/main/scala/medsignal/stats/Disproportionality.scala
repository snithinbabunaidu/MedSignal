package medsignal.stats

/**
 * Disproportionality statistics for one 2x2 table. Pure functions with no Spark import, so they run
 * unchanged inside executors and in plain unit tests.
 *
 * Cells are converted to `Double` before any multiplication: products of marginal totals overflow
 * `Long` at FAERS scale. A statistic that is not defined for a table is `None`; nothing throws.
 */
object Disproportionality {

  /** The lowest number of cases with both the drug and the reaction for a candidate signal. */
  val MinCases: Long = 3L

  /** The lowest proportional reporting ratio for a candidate signal. */
  val MinPrr: Double = 2.0

  /** The lowest chi-square for a candidate signal. */
  val MinChiSquare: Double = 4.0

  private val Z95 = 1.96
  private val Ln2 = math.log(2.0)

  /**
   * Proportional reporting ratio: `(a / (a + b)) / (c / (c + d))`.
   * `None` when `a + b`, `c + d` or `c` is zero. `Some(0.0)` when only `a` is zero.
   */
  def prr(t: TwoByTwo): Option[Double] =
    if (t.a + t.b == 0L || t.c + t.d == 0L || t.c == 0L) None
    else Some((t.a.toDouble / (t.a.toDouble + t.b.toDouble)) / (t.c.toDouble / (t.c.toDouble + t.d.toDouble)))

  /**
   * Chi-square with the Yates correction:
   * `N * max(0, |a*d - b*c| - N/2)^2 / ((a+b) * (c+d) * (a+c) * (b+d))`.
   * `None` when any of the four marginal totals is zero.
   */
  def chiSquare(t: TwoByTwo): Option[Double] = {
    val (a, b, c, d) = cells(t)
    val n = a + b + c + d
    val marginals = Seq(a + b, c + d, a + c, b + d)
    if (marginals.contains(0.0)) None
    else {
      val corrected = math.max(0.0, math.abs(a * d - b * c) - n / 2.0)
      Some(n * corrected * corrected / marginals.product)
    }
  }

  /** Reporting odds ratio: `(a * d) / (b * c)`. `None` when `b` or `c` is zero. */
  def ror(t: TwoByTwo): Option[Double] = {
    val (a, b, c, d) = cells(t)
    if (t.b == 0L || t.c == 0L) None else Some((a * d) / (b * c))
  }

  /**
   * The 95% interval of the reporting odds ratio, as `(lower, upper)`:
   * `exp(ln(ROR) ± 1.96 * sqrt(1/a + 1/b + 1/c + 1/d))`. `None` when any cell is zero.
   */
  def rorInterval(t: TwoByTwo): Option[(Double, Double)] = {
    val (a, b, c, d) = cells(t)
    if (t.a == 0L || t.b == 0L || t.c == 0L || t.d == 0L) None
    else {
      val logRor = math.log((a * d) / (b * c))
      val halfWidth = Z95 * math.sqrt(1.0 / a + 1.0 / b + 1.0 / c + 1.0 / d)
      Some((math.exp(logRor - halfWidth), math.exp(logRor + halfWidth)))
    }
  }

  /** Expected cases with both, if drug and reaction were unrelated: `(a+b) * (a+c) / N`. `0.0` when `N` is zero. */
  def expected(t: TwoByTwo): Double = {
    val (a, b, c, d) = cells(t)
    val n = a + b + c + d
    if (t.n == 0L) 0.0 else (a + b) * (a + c) / n
  }

  /**
   * Information component, the shrunk observed-to-expected ratio on a log scale:
   * `log2((a + 0.5) / (E + 0.5))` with `E = expected(t)`. Always defined.
   */
  def informationComponent(t: TwoByTwo): Double =
    math.log((t.a.toDouble + 0.5) / (expected(t) + 0.5)) / Ln2

  /**
   * The approximate lower end of the 95% interval of the information component:
   * `IC - 3.3 * (a + 0.5)^(-1/2) - 2 * (a + 0.5)^(-3/2)`.
   *
   * This is a closed-form stand-in for the exact value, `log2` of the 2.5% point of a gamma
   * distribution with shape `a + 0.5` and rate `E + 0.5`. For three or more cases it is within 0.05 of
   * the exact value and never above it; see `docs/results/G2.md`.
   */
  def ic025(t: TwoByTwo): Double = {
    val shrunk = t.a.toDouble + 0.5
    informationComponent(t) - 3.3 * math.pow(shrunk, -0.5) - 2.0 * math.pow(shrunk, -1.5)
  }

  /**
   * The screen for a candidate signal: at least three cases, a PRR of at least 2 and a chi-square of
   * at least 4. An undefined statistic gives `false`.
   */
  def isCandidate(t: TwoByTwo): Boolean =
    t.a >= MinCases && prr(t).exists(_ >= MinPrr) && chiSquare(t).exists(_ >= MinChiSquare)

  private def cells(t: TwoByTwo): (Double, Double, Double, Double) =
    (t.a.toDouble, t.b.toDouble, t.c.toDouble, t.d.toDouble)
}
