package medsignal.run

import medsignal.run.FakeStage.registered
import org.scalatest.EitherValues
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class StageRegistrySpec extends AnyFlatSpec with should.Matchers with EitherValues {

  behavior of "StageRegistry.load"

  it should "load objects and classes" in {
    val stages = StageRegistry.load("C1/stages-basic").value
    stages.map(_.stage.name) shouldBe Seq("basic.alpha", "basic.beta", "basic.gamma")
    stages.map(_.after) shouldBe Seq(Nil, Seq("basic.alpha"), Seq("basic.beta", "not.registered"))
    stages.map(_.always) shouldBe Seq(false, false, true)
    stages(1).stage shouldBe theSameInstanceAs(BetaStage)
  }

  it should "find the stages registered in the main resources" in {
    StageRegistry.load().value.map(_.stage.name) should contain("raw.formulary")
  }

  it should "fail when the class does not exist, naming the file" in {
    val message = StageRegistry.load("C1/stages-badclass").left.value
    message should (include("bad.missing.conf") and include("medsignal.run.DoesNotExist"))
  }

  it should "fail when file name and stage name differ" in {
    val message = StageRegistry.load("C1/stages-wrongname").left.value
    message should (include("other.name.conf") and include("basic.alpha"))
  }

  it should "fail when the class is not a Stage" in {
    StageRegistry.load("C1/stages-notastage").left.value should (include("not.stage.conf") and include(
      "is not a Stage"
    ))
  }

  it should "fail when the file has no class" in {
    StageRegistry.load("C1/stages-noclass").left.value should (include("no.class.conf") and include(
      "missing key 'class'"
    ))
  }

  it should "give no stages for a folder that does not exist" in {
    StageRegistry.load("C1/no-such-folder").value shouldBe empty
  }

  it should "refuse two stages with one name" in {
    val twice = Seq(
      registered(new FakeStage("same")),
      registered(new FakeStage("same")),
      registered(new FakeStage("other"))
    )
    StageRegistry.checkUnique(twice).left.value should include("same")
    StageRegistry.checkUnique(twice.tail).value should have length 2
  }

  behavior of "StageRegistry.loadHooks"

  it should "load a hook" in {
    StageRegistry.loadHooks("C1/hooks-basic").value.map(_.name) shouldBe Seq("test.refuse")
  }

  it should "give no hooks when the folder is absent" in {
    StageRegistry.loadHooks().value shouldBe empty
  }

  it should "fail when the class is not a hook" in {
    StageRegistry.loadHooks("C1/hooks-notahook").left.value should (include("not.hook.conf") and include(
      "is not a StageHook"
    ))
  }
}
