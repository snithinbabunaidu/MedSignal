package medsignal.run

import java.util.concurrent.atomic.AtomicReference

import medsignal.common.{Cadence, RunContext, Stage, StageResult}

/** The stages and hooks that were called, in order. Shared by the fakes; each test clears it first. */
object CallLog {
  private val entries = new AtomicReference(List.empty[String])
  def record(name: String): Unit = { entries.updateAndGet(names => names :+ name); () }
  def calls: List[String] = entries.get()
  def clear(): Unit = entries.set(Nil)
}

/** A stage that records its call, then fails or returns a fixed result. */
class FakeStage(
    val name: String,
    val cadences: Set[Cadence] = Cadence.all.toSet,
    result: StageResult = StageResult(1L, 1L, 0L),
    failure: Option[String] = None
) extends Stage {
  def run(ctx: RunContext): StageResult = {
    CallLog.record(name)
    failure.foreach(message => throw new IllegalStateException(message))
    result
  }
}

object FakeStage {
  val idle: StageResult = StageResult(0L, 0L, 0L)

  def registered(stage: Stage, after: Seq[String] = Nil, always: Boolean = false): Registered =
    Registered(stage, after, always)
}

/** A hook that records its call and refuses the named stage. */
class FakeHook(val name: String, refuse: Set[String] = Set.empty) extends StageHook {
  def afterStage(stageName: String, result: StageResult, ctx: RunContext): Either[String, Unit] = {
    CallLog.record(s"hook:$name:$stageName")
    if (refuse(stageName)) Left(s"refused $stageName") else Right(())
  }
}

// Stages named in the fixture files under C1/. Each has a no-argument constructor, or is an object.

/** A source with nothing new. */
class AlphaStage extends FakeStage("basic.alpha", result = FakeStage.idle)

/** Registered as a Scala object. */
object BetaStage extends FakeStage("basic.beta", result = StageResult(5L, 5L, 0L))

/** Registered with `always = true`; finds nothing to do. */
class GammaStage extends FakeStage("basic.gamma", result = FakeStage.idle)

class CycleOne extends FakeStage("cycle.one")
class CycleTwo extends FakeStage("cycle.two")

class FailFirst extends FakeStage("fail.first", failure = Some("boom"))
class FailSecond extends FakeStage("fail.second")

class RefusingHook extends FakeHook("test.refuse", refuse = Set("basic.alpha"))
