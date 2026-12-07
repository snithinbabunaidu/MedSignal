package medsignal.api

import io.circe.syntax.*
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ModelSpec extends AnyFlatSpec with should.Matchers:

  behavior of "the JSON model"

  it should "use camelCase field names" in {
    val signal = Signal(
      "6809",
      "RASH",
      1,
      2,
      3,
      4,
      Some(1.0),
      None,
      None,
      Some(0.5),
      None,
      None,
      None,
      Some(2.0),
      Some("2024Q1"),
      false,
      false,
      "unlabeled",
      None,
      None,
      None,
      List("34084-4"),
      "open"
    )
    val keys = signal.asJson.asObject.map(_.keys.toSet).getOrElse(Set.empty)
    keys should contain allOf ("rorLower", "firstFlaggedQuarter", "sectionsSearched", "labeledStatus")
  }

  it should "split stored sections on commas" in {
    Signal.splitSections("34066-1, 34084-4,") shouldBe List("34066-1", "34084-4")
    Signal.splitSections("") shouldBe Nil
  }
