package medsignal.common

import java.util.concurrent.atomic.AtomicInteger

import cats.syntax.all._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class StepSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  behavior of "Step"

  it should "turn a thrown exception into a Left with the stage name" in {
    Step.of(new BoomStage).run(testContext()) shouldBe Left(StageError("test.boom", "boom"))
  }

  it should "give the stage result and record its metrics on success" in {
    val ctx = testContext()
    Step.of(new EchoStage).run(ctx) shouldBe Right(StageResult(3L, 2L, 1L, Some("20240930")))
    Delta
      .read[RunMetric](Tables.ops("run_metrics"))
      .filter(_.runId == ctx.runId)
      .map(_.stage)
      .collect() shouldBe
      Array("test.echo")
  }

  it should "not run the second step after a Left" in {
    val calls = new AtomicInteger(0)
    val counted: Step[Int] = Step(_ => Right(calls.incrementAndGet()))
    val run = for {
      _ <- Step.of(new BoomStage)
      n <- counted
    } yield n
    run.run(testContext()) shouldBe Left(StageError("test.boom", "boom"))
    calls.get() shouldBe 0
  }

  it should "let a caller see a failure as a value with attempt" in {
    Step.of(new BoomStage).attempt.run(testContext()) shouldBe Right(Left(StageError("test.boom", "boom")))
    Step.pure(1).attempt.run(testContext()) shouldBe Right(Right(1))
  }

  it should "add up the results of a run with the StageResult monoid" in {
    val stages = List(new EchoStage, new EchoStage, new EchoStage)
    val total = stages.traverse(stage => Step.of(stage)).map(_.combineAll)
    total.run(testContext()) shouldBe Right(StageResult(9L, 6L, 3L, Some("20240930")))
  }

  it should "stop a composed run at the first failed stage" in {
    val stages: List[Stage] = List(new EchoStage, new BoomStage, new EchoStage)
    val ctx = testContext()
    stages.traverse(stage => Step.of(stage)).run(ctx) shouldBe Left(StageError("test.boom", "boom"))
    Delta.read[RunMetric](Tables.ops("run_metrics")).filter(_.runId == ctx.runId).count() shouldBe 1L
  }
}
