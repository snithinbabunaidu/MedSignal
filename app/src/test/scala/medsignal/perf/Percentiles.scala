package medsignal.perf

/** Nearest-rank percentiles, so every result is an observed value. */
object Percentiles:

  /** p in (0, 100]; returns None for an empty sample. */
  def percentile(sortedMs: Vector[Long], p: Double): Option[Long] =
    if sortedMs.isEmpty then None
    else Some(sortedMs(math.max(0, math.ceil(p / 100.0 * sortedMs.size).toInt - 1)))

  /** Share of the sample strictly below `limitMs`; 0 for an empty sample. */
  def shareUnder(ms: Vector[Long], limitMs: Long): Double =
    if ms.isEmpty then 0.0 else ms.count(_ < limitMs).toDouble / ms.size
