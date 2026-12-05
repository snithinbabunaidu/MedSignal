package medsignal.labeltext.labeled

import scala.util.Random

import medsignal.common.{Cadence, Delta, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.signals.signal.Signal
import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

class LabeledStatusSpec
    extends AnyFlatSpec
    with should.Matchers
    with ScalaCheckDrivenPropertyChecks
    with SparkTestSession {

  import spark.implicits._

  private val ref = Some(("set-a", 3, Seq("34084-4", "34066-1")))

  private def reaction(negated: Boolean) =
    LabeledReaction("set-a", 3, "RASH", "e1", "34084-4", "Rash occurred.", 0, 14, negated)

  behavior of "LabeledStatus.decide"

  it should "give no_label when the drug has no reference label" in {
    LabeledStatus
      .decide(None, Some(reaction(false))) shouldBe StatusColumns("no_label", None, None, None, Nil)
  }

  it should "give labeled for a plain row" in {
    LabeledStatus.decide(ref, Some(reaction(false))) shouldBe
      StatusColumns("labeled", Some("set-a"), Some(3), Some("Rash occurred."), Seq("34066-1", "34084-4"))
  }

  it should "give negated_only for a negated row" in {
    LabeledStatus.decide(ref, Some(reaction(true))) shouldBe
      StatusColumns("negated_only", Some("set-a"), Some(3), Some("Rash occurred."), Seq("34066-1", "34084-4"))
  }

  it should "give unlabeled with the sections searched when there is no row" in {
    LabeledStatus.decide(ref, None) shouldBe
      StatusColumns("unlabeled", Some("set-a"), Some(3), None, Seq("34066-1", "34084-4"))
  }

  behavior of "LabelExtractor.choose"

  private val mention: Gen[LabelMention] = for {
    negated <- Gen.oneOf(true, false)
    loinc <- Gen.oneOf("34066-1", "43685-7", "34084-4", "34073-7")
    start <- Gen.choose(0, 50)
    sentenceIndex <- Gen.choose(0, 5)
    matchOffset <- Gen.choose(0, 10)
    passage <- Gen.oneOf("Rash occurred.", "No rash.", "Rash was not observed.")
  } yield LabelMention(
    "s",
    1,
    loinc,
    "RASH",
    sentenceIndex,
    passage,
    start,
    start + 20,
    start + matchOffset,
    start + matchOffset + 4,
    negated
  )

  it should "return the same mention for every ordering of the mentions" in {
    forAll(Gen.nonEmptyListOf(mention), Gen.long) { (ms, seed) =>
      val shuffled = new Random(seed).shuffle(ms)
      ms.reduce(LabelExtractor.better) shouldBe shuffled.reduce(LabelExtractor.better)
      ms.reduceRight(LabelExtractor.better) shouldBe ms.reduce(LabelExtractor.better)
    }
  }

  it should "change nothing when a mention is seen twice" in {
    forAll(Gen.nonEmptyListOf(mention)) { ms =>
      (ms ++ ms).reduce(LabelExtractor.better) shouldBe ms.reduce(LabelExtractor.better)
      ms.foreach(m => LabelExtractor.better(m, m) shouldBe m)
    }
  }

  it should "prefer a plain mention, then the higher-priority section" in {
    val plain = LabelMention("s", 1, "34084-4", "RASH", 3, "Rash.", 90, 95, 90, 94, negated = false)
    val negated = plain.copy(loinc = "34066-1", startOffset = 0, negated = true)
    LabelExtractor.better(negated, plain) shouldBe plain
    val boxed = plain.copy(loinc = "34066-1", startOffset = 500)
    LabelExtractor.better(plain, boxed) shouldBe boxed
  }

  behavior of "LabeledStatusStage"

  private def run(name: String): StageResult =
    StageRunner.load(name).map(_.run(testContext(Cadence.Daily))).fold(m => fail(m), identity)

  private def signals: Map[(String, String), Signal] =
    Delta.read[Signal](Tables.results("Signal")).collect().map(s => (s.rxcui, s.term) -> s).toMap

  private lazy val firstStatus: StageResult = {
    L5Fixture.seed(resource)
    run("labeltext.extract")
    run("labeltext.status")
  }

  it should "give every signal one of the four statuses with its evidence" in {
    firstStatus shouldBe StageResult(7L, 6L, 0L)
    val s = signals
    s.values.map(_.labeledStatus).toSet.subsetOf(LabeledStatus.values) shouldBe true
    s.values
      .filter(x => Set("labeled", "negated_only")(x.labeledStatus))
      .foreach(_.passage should not be empty)
    s.values.filter(_.labeledStatus == "unlabeled").foreach(_.sectionsSearched should not be empty)
    s(("6809", "DIARRHOEA")).labeledStatus shouldBe "labeled"
    s(("6809", "DIARRHOEA")).decidingSetId shouldBe Some("set-a")
    s(("6809", "PANCREATITIS")).labeledStatus shouldBe "negated_only"
    s(("6809", "PANCREATITIS")).passage shouldBe Some("No cases of pancreatitis were observed.")
    s(("6809", "KETOACIDOSIS")).labeledStatus shouldBe "unlabeled"
    s(("6809", "KETOACIDOSIS")).sectionsSearched shouldBe Seq("34066-1", "34084-4")
    s(("6809", "RASH")).labeledStatus shouldBe "unlabeled"
    s(("1373458", "KETOACIDOSIS")).labeledStatus shouldBe "labeled"
    s(("1373458", "KETOACIDOSIS")).sectionsSearched shouldBe Seq("34084-4", "43685-7")
    s(("593411", "NAUSEA")).labeledStatus shouldBe "unlabeled"
    s(("999", "NAUSEA")).labeledStatus shouldBe "no_label"
    s(("999", "NAUSEA")).sectionsSearched shouldBe empty
  }

  it should "be idempotent" in {
    firstStatus
    val before = signals
    run("labeltext.status") shouldBe StageResult(7L, 0L, 0L)
    signals shouldBe before
  }

  it should "restore the statuses after a signal rebuild" in {
    firstStatus
    val before = signals
    Delta.overwrite(L5Fixture.signals.toDS(), Tables.results("Signal"))
    run("labeltext.status") shouldBe StageResult(7L, 6L, 0L)
    signals shouldBe before
  }

  it should "leave a signal unchanged while its reference label waits for extraction" in {
    firstStatus
    val v = ExtractorVersion.current()
    LabeledStatus.update(
      L5Fixture.signal("6809", "RASH"),
      Some(ReferenceLabelRef("6809", "set-a", 1, Seq("34084-4"))),
      Map.empty,
      Set.empty
    ) shouldBe None
    LabeledReactionStage.extracted(v) should contain(("set-a", 1))
  }
}
