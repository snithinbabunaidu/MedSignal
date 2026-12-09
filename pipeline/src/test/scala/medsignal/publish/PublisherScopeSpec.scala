package medsignal.publish

import medsignal.common.SparkTestSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** What each publisher keeps and how it names the columns. No database is involved. */
class PublisherScopeSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import PublishFixture._
  import spark.implicits._

  behavior of "the publishers"

  it should "drop off-formulary drugs" in {
    val rows = DrugPublisher.scoped(Drugs.toDS())
    rows.columns.toSeq shouldBe Seq("rxcui", "name", "drug_class", "on_formulary")
    rows.select("rxcui").as[String].collect().toSeq.sorted shouldBe Seq("1", "2")
  }

  it should "keep unresolved recalls and drop recalls of other drugs" in {
    val rows = RecallPublisher.scoped(Recalls.toDS())
    rows.columns.toSeq shouldBe (new RecallPublisher).columns
    rows.select("recall_number").as[String].collect().toSeq.sorted shouldBe
      Seq("D-001-2026", "D-002-2026", "D-004-2026")
  }

  it should "publish stats only for signal pairs" in {
    val rows = AdverseEventStatPublisher.scoped(Stats.toDS(), Signals.toDS())
    rows.columns.toSeq shouldBe (new AdverseEventStatPublisher).columns
    rows.count() shouldBe 8L
    rows.select("term").as[String].collect().toSet shouldBe Signals.map(_.term).toSet
  }

  it should "publish only reference-label reactions of the current extractor, with rxcui filled" in {
    val rows = LabeledReactionPublisher.scoped(
      reactions("v-current").toDS(),
      LabelVersions.toDS(),
      Formulary.toDS(),
      "v-current"
    )
    rows.columns.toSeq shouldBe (new LabeledReactionPublisher).columns
    rows
      .select("rxcui", "set_id", "version", "term", "extractor_version")
      .as[(String, String, Int, String, String)]
      .collect()
      .toSeq shouldBe Seq(("1", "s1", 2, "LACTIC ACIDOSIS", "v-current"))
  }

  it should "join sectionsSearched with commas" in {
    val rows = SignalPublisher.scoped(Signals.toDS())
    rows.columns.toSeq shouldBe (new SignalPublisher).columns
    rows.select("term", "sections_searched").as[(String, String)].collect().toMap shouldBe Map(
      "NAUSEA" -> "",
      "LACTIC ACIDOSIS" -> "34084-4,43685-7",
      "HAEMORRHAGE" -> "",
      "RASH" -> ""
    )
  }

  it should "name the drugs that have a signal but no formulary row" in {
    SignalPublisher.withoutDrug(Signals.toDS(), Drugs.toDS()) shouldBe Seq.empty
    SignalPublisher.withoutDrug(
      (Signals :+ signal("3", "BLEEDING") :+ signal("9", "RASH")).toDS(),
      Drugs.toDS()
    ) shouldBe
      Seq("3", "9")
  }

  it should "keep change events of formulary drugs and of no drug" in {
    val rows = ChangeEventPublisher.scoped(Events.toDS(), Formulary.toDS())
    rows.columns.toSeq shouldBe Seq("run_date", "kind", "object_key", "rxcui", "before_value", "after_value")
    rows.select("object_key").as[String].collect().toSeq.sorted shouldBe Seq("1|NAUSEA", "D-004-2026")
  }

  it should "rename the columns of the three operations tables" in {
    RunMetricsPublisher.scoped(Metrics.toDS()).columns.toSeq shouldBe
      Seq(
        "run_id",
        "stage",
        "rows_in",
        "rows_out",
        "rows_rejected",
        "duration_ms",
        "newest_source_date",
        "recorded_at"
      )
    ExtractionScorePublisher.scoped(Scores.toDS()).columns.toSeq shouldBe
      Seq("extractor_version", "precision_score", "recall_score", "negation_accuracy", "scored_at")
    CheckResultPublisher.scoped(Checks.toDS()).columns.toSeq shouldBe
      Seq("run_id", "check", "target", "status", "observed", "threshold", "message", "checked_at")
  }
}
