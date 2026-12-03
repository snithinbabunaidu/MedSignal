package medsignal.run

import medsignal.common.{Cadence, RunContext, SparkSessions}
import org.apache.spark.sql.SparkSession

/** The command line entry point of the pipeline.
  *
  * {{{
  * sbt "pipeline/runMain medsignal.run.Main run daily"
  * spark-submit --class medsignal.run.Main <jar> run quarterly --as-of 2024Q3
  * }}}
  *
  * Exit code 0 on success (including nothing to do), 1 for a usage or registration error, 2 when a stage or
  * hook failed.
  */
object Main {

  val usage: String = "usage: run <daily|weekly|quarterly|full> [--as-of <quarter>] [--force] [--dry-run]"

  final case class Arguments(cadence: Cadence, asOfQuarter: Option[String], force: Boolean, dryRun: Boolean)

  /** Where a run finds its stages, its session and its console. The defaults are the real ones; tests replace
    * them.
    */
  final case class Environment(
      stagesFolder: String = "stages",
      hooksFolder: String = "hooks",
      print: String => Unit = line => println(line),
      session: String => SparkSession = SparkSessions.create,
      stopSessionWhenDone: Boolean = true
  )

  def main(args: Array[String]): Unit = sys.exit(execute(args.toSeq))

  def parseArguments(args: Seq[String]): Either[String, Arguments] = {
    def options(rest: Seq[String], parsed: Arguments): Either[String, Arguments] = rest match {
      case Seq()                            => Right(parsed)
      case Seq("--as-of", value, tail @ _*) => options(tail, parsed.copy(asOfQuarter = Some(value)))
      case Seq("--force", tail @ _*)        => options(tail, parsed.copy(force = true))
      case Seq("--dry-run", tail @ _*)      => options(tail, parsed.copy(dryRun = true))
      case Seq(other, _*)                   => Left(s"unexpected argument '$other'")
    }
    args match {
      case Seq("run", cadence, rest @ _*) =>
        Cadence.parse(cadence).flatMap(c => options(rest, Arguments(c, None, force = false, dryRun = false)))
      case _ => Left("expected: run <cadence>")
    }
  }

  /** Everything `main` does except exiting. Returns the exit code. */
  def execute(args: Seq[String], env: Environment = Environment()): Int = {
    val prepared = for {
      arguments <- parseArguments(args).left.map(message => s"$message\n$usage")
      stages <- StageRegistry.load(env.stagesFolder)
      hooks <- StageRegistry.loadHooks(env.hooksFolder)
      ordered <- StagePlan.order(stages, arguments.cadence)
    } yield (arguments, hooks, ordered)

    prepared match {
      case Left(message) =>
        env.print(message)
        1
      case Right((arguments, _, (plan, warnings))) if arguments.dryRun =>
        env.print(s"plan for a ${Cadence.name(arguments.cadence)} run (dry run, nothing is executed):")
        plan.zipWithIndex.foreach { case (registered, index) =>
          env.print(s"  ${index + 1}. ${describe(registered, plan)}")
        }
        warnings.foreach(w => env.print(s"warning: $w"))
        0
      case Right((arguments, hooks, (plan, warnings))) =>
        val spark = env.session(s"medsignal run ${Cadence.name(arguments.cadence)}")
        try {
          val ctx = RunContext.start(spark, arguments.cadence, arguments.asOfQuarter)
          env.print(s"run ${ctx.runId}: ${Cadence.name(arguments.cadence)}, ${plan.length} stages")
          val report = Orchestrator.run(plan, ctx, hooks, arguments.force, warnings)
          summary(report).foreach(env.print)
          if (report.failure.isDefined) 2 else 0
        } finally if (env.stopSessionWhenDone) spark.stop()
    }
  }

  /** One line per stage, then warnings, then the totals or the idle message. */
  def summary(report: RunReport): Seq[String] = {
    val lines = report.outcomes.map {
      case (name, Ran(result, durationMs)) =>
        f"$name%-28s ran      in=${result.rowsIn}%d out=${result.rowsOut}%d rejected=${result.rowsRejected}%d ${durationMs / 1000.0}%.1fs"
      case (name, Skipped)         => f"$name%-28s skipped"
      case (name, Failed(message)) => f"$name%-28s failed   $message"
    }
    val closing =
      if (report.failure.isDefined)
        report.failure.map { case (name, _) => s"Run stopped at $name. Later stages were not run." }.toSeq
      else if (!report.didWork) Seq(IdleMessage)
      else {
        val totals = report.totals
        Seq(s"total: in=${totals.rowsIn} out=${totals.rowsOut} rejected=${totals.rowsRejected}")
      }
    lines ++ report.warnings.map(w => s"warning: $w") ++ closing
  }

  val IdleMessage: String = "No new data: nothing to do."

  private def describe(registered: Registered, plan: Seq[Registered]): String = {
    val upstream = StagePlan.upstream(registered, plan)
    val after = if (upstream.isEmpty) "" else s" (after ${upstream.mkString(", ")})"
    val always = if (registered.always) " [always]" else ""
    s"${registered.stage.name}$after$always"
  }
}
