package medsignal.publish

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PublisherRegistrySpec extends AnyFlatSpec with should.Matchers {

  behavior of "PublisherRegistry"

  it should "find the nine publishers this task ships, ordered by table" in {
    val shipped = Seq(
      "adverse_event_stat",
      "change_event",
      "check_result",
      "drug",
      "extraction_score",
      "labeled_reaction",
      "recall",
      "run_metrics",
      "signal"
    )
    // later tasks register publishers of their own; they are not this task's
    PublisherRegistry.load().map(_.map(_.table).filter(shipped.contains)) shouldBe Right(shipped)
  }

  it should "find a publisher in a sub-folder" in {
    val found = PublisherRegistry.load("A1/publishers")
    found.map(_.map(_.table)) shouldBe Right(Seq("test_nested", "test_top"))
    found.map(_.map(_.getClass.getSimpleName)) shouldBe Right(Seq("NestedTestPublisher", "TopTestPublisher"))
  }

  it should "reject duplicate table names, naming the table and both classes" in {
    PublisherRegistry.load("A1/duplicates") shouldBe Left(
      "more than one publisher is registered for: test_top " +
        "(medsignal.publish.SameTableTestPublisher, medsignal.publish.TopTestPublisher)"
    )
  }

  it should "name the file whose class is not a publisher" in {
    PublisherRegistry.load("A1/broken") shouldBe Left("wrong.conf: java.lang.Object is not a Publisher")
  }

  it should "find nothing in a folder that does not exist" in {
    PublisherRegistry.load("A1/no-such-folder") shouldBe Right(Seq.empty)
  }
}
