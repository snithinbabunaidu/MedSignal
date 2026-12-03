package medsignal.quality

/** Thrown by `quality.checks` after the results are written, when at least one check failed. The message has
  * one line per failed check: the check, its target, what was observed and what was allowed.
  */
final class QualityCheckFailed(val failures: Seq[CheckResult])
    extends RuntimeException(failures.map(_.line).mkString("\n"))
