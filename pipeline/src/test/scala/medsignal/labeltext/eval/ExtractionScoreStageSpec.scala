package medsignal.labeltext.eval

import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.sql.{Date, Timestamp}

import scala.jdk.CollectionConverters._
import scala.util.Using

import com.typesafe.config.ConfigFactory
import medsignal.clean.casedetail.CaseReaction
import medsignal.clean.labels.LabelVersion
import medsignal.common.{Cadence, Delta, Reject, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.labeltext.labeled.ExtractorVersion
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** The tests run in order and share one data folder. */
class ExtractionScoreStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def checkedDir: Path = Paths.get(ExtractionScoreStage.checkedDir)

  private lazy val seeded: Unit = {
    Delta.overwrite(
      spark.read
        .schema(Encoders.product[LabelSection].schema)
        .json(resource("L7/label_section.jsonl"))
        .as[LabelSection],
      Tables.raw("label_section")
    )
    Delta.overwrite(
      Seq("test-set-1", "test-set-2")
        .map(s => LabelVersion(s, 1, "6809", Date.valueOf("2024-01-01"), true, true, true))
        .toDS(),
      Tables.clean("label_version")
    )
    Delta.overwrite(
      spark.read
        .schema(Encoders.product[CaseReaction].schema)
        .json(resource("L7/case_reaction.jsonl"))
        .as[CaseReaction],
      Tables.clean("case_reaction")
    )
    Files.createDirectories(checkedDir)
    Files.copy(
      Paths.get(resource("L7/reaction_synonyms.csv")),
      DictionaryLoader.synonymPath,
      StandardCopyOption.REPLACE_EXISTING
    )
    Using.resource(Files.list(Paths.get(resource("L7/checked_labels"))))(_.iterator.asScala.toList).foreach {
      f =>
        Files.copy(f, checkedDir.resolve(f.getFileName), StandardCopyOption.REPLACE_EXISTING)
    }
    ()
  }

  private def run(): StageResult =
    StageRunner.load("labeltext.eval").map(_.run(testContext(Cadence.Daily))).fold(m => fail(m), identity)

  private def scores: Array[ExtractionScore] =
    Delta.read[ExtractionScore](ExtractionScoreStage.scorePath).collect()

  private lazy val first: StageResult = {
    seeded
    run()
  }

  behavior of "ExtractionScoreStage"

  it should "write one score row for the checked set" in {
    first shouldBe StageResult(6L, 1L, 1L)
    val s = scores.toSeq
    s should have length 1
    val row = s.head
    row.extractorVersion shouldBe ExtractorVersion.current()
    row.labels shouldBe 2
    (row.truePositives, row.falsePositives, row.falseNegatives) shouldBe ((5L, 2L, 1L))
    row.precision shouldBe 5.0 / 7.0
    row.recall shouldBe 5.0 / 6.0
    (row.negatedChecked, row.negatedCorrect, row.negationAccuracy) shouldBe ((1L, 1L, 1.0))
    row.regressed shouldBe false
    row.checkedSetChecksum should have length 8
  }

  it should "score only annotated sections" in {
    first
    val extracted = ExtractionScoreStage.extractedItems(
      CheckedSet.read(checkedDir.toString)._1.collect().toSeq,
      "r"
    )
    extracted.map(_.loinc) should not contain "43685-7"
    extracted.map(_.term) should not contain "HYPOGLYCAEMIA"
  }

  it should "reject a checked file for an unknown label" in {
    first
    val rejects = Delta.read[Reject](Tables.ops("rejects")).filter($"source" === "checked_labels").collect()
    rejects.map(r => (r.file, r.reason)).toSet shouldBe Set(("test-set-9_v1.json", CheckedSet.UnknownLabel))
  }

  it should "not score the same version twice" in {
    first
    run().rowsOut shouldBe 0L
    scores should have length 1
  }

  it should "fail on regression when configured, after writing the row" in {
    first
    val current = scores.head
    val better = current.copy(
      extractorVersion = "s0.older",
      recall = 0.99,
      scoredAt = new Timestamp(current.scoredAt.getTime - 60000L)
    )
    Delta.overwrite(Seq(better).toDS(), ExtractionScoreStage.scorePath)
    System.setProperty("medsignal.extraction.failOnRegression", "true")
    ConfigFactory.invalidateCaches()
    try {
      val thrown = the[IllegalStateException] thrownBy run()
      thrown.getMessage should include("regressed")
      val now = scores.find(_.extractorVersion == ExtractorVersion.current())
      now.map(_.regressed) shouldBe Some(true)
    } finally {
      System.clearProperty("medsignal.extraction.failOnRegression")
      ConfigFactory.invalidateCaches()
    }
  }

  it should "parse a checked file and report what is wrong with a bad one" in {
    CheckedSet.parse(
      """{"setId":"s","version":2,"annotator":"T","sectionsAnnotated":["34084-4"],"reactions":[]}""".getBytes
    ) shouldBe
      Right(CheckedLabel("s", 2, "T", Seq("34084-4"), Nil))
    CheckedSet.parse("""{"setId":"s","version":2}""".getBytes) shouldBe Left("missing field annotator")
    CheckedSet.parse("not json".getBytes).isLeft shouldBe true
    CheckedSet.parse(
      """{"setId":"s","version":2,"annotator":"T","sectionsAnnotated":[],"reactions":[{"term":"X","loinc":"1"}]}""".getBytes
    ) shouldBe Left("missing field negated")
  }
}
