package medsignal.signals.flags

import medsignal.clean.casedetail.{CaseDrug, CaseReaction}
import medsignal.clean.caseprofile.CaseProfile
import medsignal.common.SparkTestSession
import medsignal.signals.signal.Signal
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class PairFlagSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val settings =
    FlagSettings(
      minCases = 4,
      senderShare = 0.9,
      minReactions = 5,
      similarity = 0.6,
      copyShare = 0.5,
      sample = 100
    )

  private def list(prefix: String, n: Int): Set[String] = (1 to n).map(i => s"$prefix$i").toSet

  behavior of "NearCopies"

  it should "measure the shared terms over all terms" in {
    NearCopies.similarity(Set("a", "b", "c"), Set("b", "c", "d")) shouldBe 0.5
    NearCopies.similarity(Set.empty, Set.empty) shouldBe 0.0
  }

  it should "find the largest group of near copies whatever the order" in {
    val copies = Seq(list("x", 10), list("x", 9), list("x", 8))
    val others = Seq(list("y", 10), list("z", 10))
    NearCopies.largestGroup(copies ++ others, 0.6) shouldBe 3
    NearCopies.largestGroup((copies ++ others).reverse, 0.6) shouldBe 3
    NearCopies.largestGroup(Nil, 0.6) shouldBe 0
  }

  behavior of "PairFlagStage.build"

  private def signal(term: String, a: Long): Signal =
    Signal(
      "1",
      term,
      a,
      1,
      1,
      1,
      1,
      1,
      1,
      1,
      1,
      0,
      0,
      0,
      None,
      false,
      false,
      "no_label",
      None,
      None,
      None,
      Nil,
      "open"
    )

  // cases 1 to 5 copy one long list and come from five senders; 11 to 15 are short and from one sender
  private val reactions =
    (1L to 5L).flatMap(c => ("COPIED" +: (1 to 8).map(i => s"T$i")).map(CaseReaction(c, _))) ++
      (11L to 15L).map(CaseReaction(_, "ONE SENDER")) ++
      (21L to 25L).map(CaseReaction(_, "ORDINARY"))
  private val caseids = reactions.map(_.caseid).distinct
  private val drugs = caseids.map(CaseDrug(_, "1", "PS"))
  private def profiles(manyDrugs: Set[Long]) = caseids.map { c =>
    val sender = if (c >= 11 && c <= 15) "TEVA" else s"S$c"
    CaseProfile(c, Some(sender), if (manyDrugs(c)) 30L else 2L)
  }

  private def flags(manyDrugs: Set[Long]): Set[PairFlag] =
    PairFlagStage
      .build(
        Seq(signal("COPIED", 5), signal("ONE SENDER", 5), signal("ORDINARY", 5)).toDS(),
        drugs.toDS(),
        reactions.toDS(),
        profiles(manyDrugs).toDS(),
        30L,
        settings
      )
      .collect()
      .toSet

  it should "flag copied reports and a single sender, and nothing else" in {
    flags(Set.empty) shouldBe Set(
      PairFlag("1", "COPIED", None, Some(1.0)),
      PairFlag("1", "ONE SENDER", Some("TEVA"), None)
    )
  }

  it should "leave set-aside cases out" in {
    flags(Set(1L, 2L)).map(_.term) shouldBe Set("ONE SENDER")
  }
}
