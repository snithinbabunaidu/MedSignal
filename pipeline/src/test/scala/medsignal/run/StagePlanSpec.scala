package medsignal.run

import medsignal.common.Cadence
import medsignal.run.FakeStage.registered
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class StagePlanSpec extends AnyFlatSpec with should.Matchers with EitherValues {

  private def names(plan: Seq[Registered]): Seq[String] = plan.map(_.stage.name)

  behavior of "StagePlan.order"

  it should "order by after" in {
    val all = Seq(
      registered(new FakeStage("c"), after = Seq("b")),
      registered(new FakeStage("b"), after = Seq("a")),
      registered(new FakeStage("a"))
    )
    val (plan, warnings) = StagePlan.order(all, Cadence.Full).value
    names(plan) shouldBe Seq("a", "b", "c")
    warnings shouldBe empty
  }

  it should "break ties by name" in {
    val all = Seq("delta", "alpha", "charlie", "bravo").map(name => registered(new FakeStage(name)))
    names(StagePlan.order(all, Cadence.Full).value._1) shouldBe Seq("alpha", "bravo", "charlie", "delta")
  }

  it should "put a stage as early as its after allows, in name order" in {
    val all = Seq(
      registered(new FakeStage("a.late"), after = Seq("z.first")),
      registered(new FakeStage("m.free")),
      registered(new FakeStage("z.first"))
    )
    names(StagePlan.order(all, Cadence.Full).value._1) shouldBe Seq("m.free", "z.first", "a.late")
  }

  it should "keep only stages of the cadence" in {
    val all = Seq(
      registered(new FakeStage("everyday")),
      registered(new FakeStage("fullonly", cadences = Set(Cadence.Full)))
    )
    names(StagePlan.order(all, Cadence.Daily).value._1) shouldBe Seq("everyday")
    names(StagePlan.order(all, Cadence.Full).value._1) shouldBe Seq("everyday", "fullonly")
  }

  it should "ignore after for a stage outside the cadence, without a warning" in {
    val all = Seq(
      registered(new FakeStage("a.daily"), after = Seq("z.fullonly")),
      registered(new FakeStage("z.fullonly", cadences = Set(Cadence.Full)))
    )
    val (plan, warnings) = StagePlan.order(all, Cadence.Daily).value
    names(plan) shouldBe Seq("a.daily")
    warnings shouldBe empty
    StagePlan.upstream(plan.head, plan) shouldBe empty
  }

  it should "warn about an unknown after name and still return a plan" in {
    val all = Seq(
      registered(new FakeStage("a"), after = Seq("not.there")),
      registered(new FakeStage("b"), after = Seq("a"))
    )
    val (plan, warnings) = StagePlan.order(all, Cadence.Full).value
    names(plan) shouldBe Seq("a", "b")
    warnings should have length 1
    warnings.head should (include("a") and include("not.there"))
  }

  it should "report a cycle naming both stages, and not the stages that only wait on it" in {
    val all = Seq(
      registered(new FakeStage("one"), after = Seq("two")),
      registered(new FakeStage("two"), after = Seq("one")),
      registered(new FakeStage("waits"), after = Seq("one")),
      registered(new FakeStage("free"))
    )
    val message = StagePlan.order(all, Cadence.Full).left.value
    message should (include("one") and include("two"))
    message should not include "waits"
    message should not include "free"
  }

  it should "give an empty plan when nothing is registered" in {
    StagePlan.order(Nil, Cadence.Daily).value shouldBe ((Seq.empty, Seq.empty))
  }
}
