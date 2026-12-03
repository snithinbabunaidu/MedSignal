package medsignal.run

import cats.syntax.all._
import medsignal.common.{Cadence, RunContext, StageError, StageResult, Step}

/** What happened to one stage in a run. */
sealed trait Outcome
final case class Ran(result: StageResult, durationMs: Long) extends Outcome
case object Skipped extends Outcome
final case class Failed(message: String) extends Outcome

/** A run: one outcome per stage reached, in the order they were reached. */
final case class RunReport(cadence: Cadence, outcomes: Seq[(String, Outcome)], warnings: Seq[String]) {

  /** The stage that stopped the run, with its message. */
  def failure: Option[(String, String)] = outcomes.collectFirst { case (name, Failed(message)) =>
    (name, message)
  }

  /** The sum of the results of every stage that ran. */
  def totals: StageResult = outcomes.collect { case (_, Ran(result, _)) => result }.toList.combineAll

  /** False when no stage read, wrote or rejected anything. */
  def didWork: Boolean = outcomes.exists { case (_, outcome) => Orchestrator.didWork(outcome) }
}

/** Runs a plan.
  *
  * The run is one `Step`, built by folding over the plan: each stage is `Step.of(stage)`, which goes through
  * `StageRunner` (so each stage's metrics are recorded once, there), and the stages are joined with
  * `flatMap`. When a stage fails, `attempt` turns the failure into a value, it is put in the report, and the
  * rest of the plan is simply never composed. There is no flag to check.
  */
object Orchestrator {

  private type Outcomes = Vector[(String, Outcome)]

  def run(
      plan: Seq[Registered],
      ctx: RunContext,
      hooks: Seq[StageHook] = Nil,
      force: Boolean = false,
      warnings: Seq[String] = Nil
  ): RunReport = {
    val outcomes = program(plan, hooks, force)
      .run(ctx)
      .fold(error => Vector(error.stage -> (Failed(error.message): Outcome)), identity)
    RunReport(ctx.cadence, outcomes, warnings)
  }

  /** The whole run as one step. Nothing happens until it is given a run context. */
  def program(
      plan: Seq[Registered],
      hooks: Seq[StageHook],
      force: Boolean
  ): Step[Vector[(String, Outcome)]] = {
    val finished: Outcomes => Step[Outcomes] = done => Step.pure(done)

    val wholeRun = plan.foldRight(finished) { (registered, rest) => done =>
      val name = registered.stage.name
      if (!shouldRun(registered, plan, done, force)) rest(done :+ (name -> Skipped))
      else
        stageStep(registered, hooks).attempt.flatMap {
          case Right(ran)  => rest(done :+ (name -> ran))
          case Left(error) => Step.pure(done :+ (name -> Failed(error.message)))
        }
    }
    wholeRun(Vector.empty)
  }

  /** Read, wrote or rejected at least one row. */
  def didWork(outcome: Outcome): Boolean = outcome match {
    case Ran(result, _) => result.rowsIn > 0 || result.rowsOut > 0 || result.rowsRejected > 0
    case _              => false
  }

  /** A stage runs when the run is forced, when it is marked `always`, when it has no upstream stage in the
    * plan, or when at least one of its upstream stages ran and did work.
    */
  private def shouldRun(
      registered: Registered,
      plan: Seq[Registered],
      done: Outcomes,
      force: Boolean
  ): Boolean = {
    val upstream = StagePlan.upstream(registered, plan).toSet
    force || registered.always || upstream.isEmpty || done.exists { case (name, outcome) =>
      upstream(name) && didWork(outcome)
    }
  }

  /** The stage, then every hook; timed for the console line. A hook's `Left` fails the stage. */
  private def stageStep(registered: Registered, hooks: Seq[StageHook]): Step[Outcome] = {
    val stage = registered.stage
    val checked = Step.of(stage).flatMap { result =>
      Step[StageResult] { ctx =>
        hooks.toList
          .traverse_(hook =>
            hook
              .afterStage(stage.name, result, ctx)
              .leftMap(message => StageError(stage.name, s"hook ${hook.name}: $message"))
          )
          .map(_ => result)
      }
    }
    Step { ctx =>
      val started = System.nanoTime()
      checked.run(ctx).map(result => Ran(result, (System.nanoTime() - started) / 1000000L))
    }
  }
}
