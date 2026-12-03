package medsignal.run

import medsignal.common.{RunContext, StageResult}

/** Something that looks at each stage's result as a run goes. A `Left` fails that stage with the message and
  * stops the run.
  *
  * A hook is registered like a stage: a file `hooks/<name>.conf` with `class = "..."`. No task registers one
  * at present; quality checks are an ordinary stage.
  */
trait StageHook {
  def name: String
  def afterStage(stageName: String, result: StageResult, ctx: RunContext): Either[String, Unit]
}
