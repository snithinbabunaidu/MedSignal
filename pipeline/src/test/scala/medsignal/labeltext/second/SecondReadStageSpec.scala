package medsignal.labeltext.second

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.sql.{Date, ResultSet}

import scala.util.Using

import com.typesafe.config.ConfigFactory
import medsignal.clean.casedetail.CaseReaction
import medsignal.clean.labels.LabelVersion
import medsignal.common.{Cadence, Delta, SparkTestSession, StageResult, StageRunner, Tables}
import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.labeltext.labeled.L5Fixture
import medsignal.publish.{
  AiFindingPublisher,
  AiLabelReadPublisher,
  AiScorePublisher,
  Publisher,
  PublisherRegistry,
  PublishStage,
  ServingDb
}
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.run.StageRegistry
import medsignal.signals.signal.Signal
import org.scalatest.BeforeAndAfterEach
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** The stage and its publishers on a small formulary. Each test has its own data folder. */
class SecondReadStageSpec
    extends AnyFlatSpec
    with should.Matchers
    with SparkTestSession
    with BeforeAndAfterEach {

  import spark.implicits._

  private val Adr = "34084-4"
  private val Warnings = "43685-7"

  private val adverse =
    "The most common adverse reactions were nausea and diarrhea. Rash was reported. " +
      "Headache was reported. No cases of pancreatitis were observed. Patients ate less."
  private val warnings = "Lactic acidosis has been reported."
  private val other = "Vomiting was reported."

  private def section(setId: String, version: Int, loinc: String, text: String) =
    LabelSection(setId, version, "20250101", s"Label $setId", Seq("X"), isBrand = true, loinc, None, text)

  private val day = Date.valueOf("2025-01-01")

  private def version(setId: String, n: Int, rxcui: String, reference: Boolean) =
    LabelVersion(setId, n, rxcui, day, isBrand = true, isSingleIngredient = true, reference)

  private val terms = Seq(
    "NAUSEA",
    "DIARRHOEA",
    "RASH",
    "RASH ERYTHEMATOUS",
    "HEADACHE",
    "PANCREATITIS",
    "DECREASED APPETITE",
    "LACTIC ACIDOSIS",
    "CONSTIPATION",
    "VOMITING"
  )

  private val signals: Seq[Signal] =
    Seq(
      "NAUSEA",
      "DIARRHOEA",
      "RASH",
      "HEADACHE",
      "PANCREATITIS",
      "DECREASED APPETITE",
      "LACTIC ACIDOSIS"
    ).map(L5Fixture.signal("1", _)) :+ L5Fixture.signal("2", "VOMITING")

  private def passage(quote: String, reactions: (String, Boolean)*): String = {
    val named = reactions.map { case (t, n) => s"""{"term":"$t","negated":$n}""" }.mkString(",")
    s"""{"quote":"$quote","reactions":[$named]}"""
  }

  private def answer(passages: String*): String = passages.mkString("""{"passages":[""", ",", "]}")

  private val adverseAnswer = answer(
    passage(
      "The most common adverse reactions were nausea and diarrhea.",
      "NAUSEA" -> false,
      "DIARRHOEA" -> false
    ),
    passage("Rash was reported.", "RASH ERYTHEMATOUS" -> false),
    passage("No cases of pancreatitis were observed.", "PANCREATITIS" -> false),
    passage("Patients ate less.", "DECREASED APPETITE" -> false, "CONSTIPATION" -> false, "SULKING" -> false),
    passage("Vomiting was very common.", "VOMITING" -> false)
  )

  private val emptyAnswer = answer()

  private final class Fake(reply: String => Reply) extends ModelClient {
    var asked: Vector[String] = Vector.empty
    def ask(request: Request): Reply = {
      asked :+= request.user
      reply(request.user)
    }
  }

  private def billed(text: String, stop: String = "end_turn") = Reply(text, stop, 1000, 200)

  private def answering(): Fake = new Fake(user =>
    if (user.contains("most common")) billed(adverseAnswer)
    else if (user.contains("Lactic")) billed(emptyAnswer, "max_tokens")
    else billed(emptyAnswer)
  )

  private def failing(): Fake = new Fake(_ => throw new RuntimeException("connection lost"))

  private var folder: Path = _

  private def set(key: String, value: String): Unit = {
    System.setProperty(s"medsignal.secondreader.$key", value)
    ConfigFactory.invalidateCaches()
  }

  private def enable(): Unit = set("enabled", "true")

  override protected def beforeEach(): Unit = {
    super.beforeEach()
    folder = Files.createTempDirectory(dataDir, "test")
    System.setProperty("medsignal.dataDir", folder.toString)
    // never a real folder of saved answers, whatever the environment says
    set("dir", folder.resolve("second_reader").toString)
    seed()
  }

  override protected def afterEach(): Unit = {
    Seq("dir", "enabled", "budgetUsd", "maxFailuresInARow")
      .foreach(k => System.clearProperty(s"medsignal.secondreader.$k"))
    ConfigFactory.invalidateCaches()
    super.afterEach()
  }

  private def seed(): Unit = {
    Delta.overwrite(
      Seq(
        FormularyDrug("1", "metformin", "Antidiabetic", "test"),
        FormularyDrug("2", "warfarin", "Anticoagulant", "test")
      ).toDS(),
      Tables.raw("formulary")
    )
    Delta.overwrite(
      Seq(
        version("ref", 2, "1", reference = true),
        version("ref", 1, "1", reference = true),
        version("generic", 1, "1", reference = false),
        version("two", 1, "2", reference = true),
        version("off", 1, "3", reference = true)
      ).toDS(),
      Tables.clean("label_version")
    )
    Delta.overwrite(
      Seq(
        section("ref", 2, Adr, adverse),
        section("ref", 2, Warnings, warnings),
        section("ref", 2, "34067-9", "Indicated for nausea."),
        section("ref", 1, Adr, "An older text."),
        section("generic", 1, Adr, "A generic text."),
        section("two", 1, Adr, other),
        section("off", 1, Adr, "Not on the formulary.")
      ).toDS(),
      Tables.raw("label_section")
    )
    Delta.overwrite(
      terms.zipWithIndex.map { case (t, i) => CaseReaction(i.toLong, t) }.toDS(),
      Tables.clean("case_reaction")
    )
    Delta.overwrite(signals.toDS(), Tables.results("Signal"))
    Files.createDirectories(DictionaryLoader.synonymPath.getParent)
    Files.write(DictionaryLoader.synonymPath, "synonym,term\nfeeling sick,NAUSEA\n".getBytes(UTF_8))
    ()
  }

  private def run(client: ModelClient, key: Boolean = true): StageResult =
    new SecondReadStage(() => client, () => key).run(testContext(Cadence.Daily))

  private def rules(): Unit = {
    val ctx = testContext(Cadence.Daily)
    Seq("labeltext.extract", "labeltext.status").foreach(name =>
      StageRunner.load(name).map(_.run(ctx)).fold(m => fail(m), identity)
    )
  }

  private def reads: Map[(String, String), AiSectionRead] =
    Delta.read[AiSectionRead](AiTables.reads).collect().map(r => (r.setId, r.loinc) -> r).toMap

  private def findings: Seq[AiFinding] = Delta.read[AiFinding](AiTables.findings).collect().toSeq

  private def statuses: Map[(String, String), (String, Option[String], Option[String], String)] =
    Delta
      .read[Signal](Tables.results("Signal"))
      .collect()
      .map(s => (s.rxcui, s.term) -> ((s.labeledStatus, s.decidingSetId, s.passage, s.triageStatus)))
      .toMap

  behavior of "SecondReadStage"

  it should "be registered after the rules and before the publish job and the checks" in {
    val stages = StageRegistry.load().fold(m => fail(m), identity).map(r => r.stage.name -> r).toMap
    stages("labeltext.second_read").after should contain("labeltext.extract")
    stages("labeltext.second_read").always shouldBe true
    stages("publish.serving").after should contain("labeltext.second_read")
    stages("quality.checks").after should contain("labeltext.second_read")
  }

  it should "send nothing by default and record every section as unread" in {
    ReaderSettings.load().enabled shouldBe false
    val client = answering()

    run(client) shouldBe StageResult(3L, 0L, 0L)

    client.asked shouldBe empty
    reads.keySet shouldBe Set(("ref", Adr), ("ref", Warnings), ("two", Adr))
    reads.values.map(r => r.status -> r.reason).toSet shouldBe
      Set(AiSectionRead.Unread -> Some("calls are off"))
    findings shouldBe empty
  }

  it should "send nothing without a key" in {
    enable()
    val client = answering()
    run(client, key = false)
    client.asked shouldBe empty
    reads.values.map(_.reason).toSet shouldBe Set(Some("no API key"))
  }

  it should "ask each section of a reference label once and never again" in {
    enable()
    val client = answering()

    run(client)
    client.asked should have size 3
    val first = findings.toSet
    run(client)

    client.asked should have size 3
    findings.toSet shouldBe first
    first.map(_.term) shouldBe
      Set(
        "NAUSEA",
        "DIARRHOEA",
        "RASH ERYTHEMATOUS",
        "PANCREATITIS",
        "DECREASED APPETITE",
        "CONSTIPATION"
      )
    first.foreach(f => adverse.substring(f.startOffset, f.endOffset) shouldBe f.passage)
  }

  it should "reject a quote that is not in the label and count it" in {
    enable()
    run(answering())
    val read = reads(("ref", Adr))
    (read.status, read.claims, read.quotesMissing) shouldBe ((AiSectionRead.Read, 8, 1))
    read.unknownNames shouldBe Seq("SULKING")
    read.costUsd shouldBe (1000 * 2.0 + 200 * 10.0) / 1e6 +- 1e-12
    findings.map(_.term) should not contain "VOMITING"
  }

  it should "record a cut off or refused answer as failed, without asking it again" in {
    enable()
    val client = new Fake(user => billed(emptyAnswer, if (user.contains("Lactic")) "refusal" else "end_turn"))
    run(client)
    run(client)
    client.asked should have size 3
    val failed = reads(("ref", Warnings))
    (failed.status, failed.reason) shouldBe ((AiSectionRead.Failed, Some("refusal")))

    val cut = answering()
    set("dir", folder.resolve("other_answers").toString)
    run(cut)
    reads(("ref", Warnings)).reason shouldBe Some("max_tokens")
  }

  it should "use saved answers when calls are off again" in {
    enable()
    run(answering())
    val saved = findings.toSet
    set("enabled", "false")
    val client = answering()

    run(client)

    client.asked shouldBe empty
    findings.toSet shouldBe saved
    reads(("ref", Adr)).status shouldBe AiSectionRead.Read
  }

  it should "stop asking at the budget and still succeed" in {
    enable()
    // room for the worst case of one request, not for a second after it
    set("budgetUsd", "0.325")
    val client = answering()

    run(client) shouldBe a[StageResult]

    client.asked should have size 1
    reads.values.count(_.status == AiSectionRead.Read) shouldBe 1
    reads.values.filter(_.status == AiSectionRead.Unread).map(_.reason).toSeq shouldBe
      Seq.fill(2)(Some("budget reached"))
  }

  it should "stop after failures in a row and give a section up after three" in {
    enable()
    set("maxFailuresInARow", "2")
    val client = failing()

    run(client)
    client.asked should have size 2
    reads.values.count(_.status == AiSectionRead.Failed) shouldBe 2
    reads.values.filter(_.status == AiSectionRead.Unread).map(_.reason).toSeq shouldBe
      Seq(Some("requests are failing"))

    // the section not tried yet goes first, then those that failed least
    (1 to 6).foreach(_ => run(client))
    client.asked should have size 9
    reads.values.map(_.attempts).toSet shouldBe Set(3)
    reads.values.map(r => r.status -> r.reason).toSet shouldBe
      Set(AiSectionRead.Failed -> Some("given up: RuntimeException: connection lost"))
  }

  it should "change no signal" in {
    rules()
    val before = statuses
    enable()
    run(answering())
    statuses shouldBe before
    before(("1", "DECREASED APPETITE"))._1 shouldBe "unlabeled"
  }

  it should "score a checked set from saved answers only, and keep the date of an unchanged score" in {
    val reference = folder.resolve("reference").resolve("fresh_labels")
    Files.createDirectories(reference)
    Files.write(
      reference.resolve("two_v1_AI.json"),
      s"""{"setId":"two","version":1,"annotator":"AI","sectionsAnnotated":["$Adr"],
         |"reactions":[{"term":"VOMITING","loinc":"$Adr","negated":false},
         |{"term":"NAUSEA","loinc":"$Adr","negated":false}]}""".stripMargin.getBytes(UTF_8)
    )
    val client = new Fake(user =>
      billed(
        if (user.contains("Vomiting")) answer(passage(other, "VOMITING" -> false)) else emptyAnswer
      )
    )

    run(client)
    Delta.exists(AiTables.scores) shouldBe false

    enable()
    run(client)
    set("enabled", "false")
    val Array(score) = Delta.read[AiScore](AiTables.scores).collect(): @unchecked
    (score.model, score.promptVersion, score.checkedSet, score.labels) shouldBe
      ((ReaderModel.Sonnet.id, Prompt.Version, "fresh_labels", 1))
    (score.precision, score.recall, score.quotesMissing) shouldBe ((1.0, 0.5, 0))

    run(client)
    Delta.read[AiScore](AiTables.scores).collect().map(_.scoredAt) shouldBe Array(score.scoredAt)
    client.asked should have size 3
  }

  // ---- publishers

  private def publishers: Seq[Publisher] =
    Seq(new AiFindingPublisher, new AiLabelReadPublisher, new AiScorePublisher)

  private def publish(name: String): ServingDb = {
    val db = ServingDb(
      s"jdbc:h2:mem:$name;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
      "sa",
      ""
    )
    new PublishStage(() => Right(publishers), () => db, () => ()).run(testContext(Cadence.Daily))
    db
  }

  private def query[A](db: ServingDb, sql: String)(read: ResultSet => A): Seq[A] =
    Using.resource(db.connect()) { c =>
      Using.resource(c.createStatement()) { s =>
        Using.resource(s.executeQuery(sql))(rows =>
          Iterator.continually(rows).takeWhile(_.next()).map(read).toList
        )
      }
    }

  "The AI publishers" should "be registered" in {
    PublisherRegistry.load().map(_.map(_.table).filter(_.startsWith("ai_"))) shouldBe
      Right(Seq("ai_finding", "ai_label_read", "ai_score"))
  }

  it should "publish each comparison for the pairs that are signals" in {
    rules()
    enable()
    run(answering())

    val db = publish("ai_findings")

    query(db, "SELECT rxcui, term, comparison, negated, loinc FROM ai_finding ORDER BY rxcui, term")(r =>
      (r.getString(1), r.getString(2), r.getString(3), r.getBoolean(4), r.getString(5))
    ) shouldBe Seq(
      ("1", "DECREASED APPETITE", "ai_only", false, Adr),
      ("1", "DIARRHOEA", "both", false, Adr),
      ("1", "HEADACHE", "rules_only", false, Adr),
      ("1", "NAUSEA", "both", false, Adr),
      ("1", "PANCREATITIS", "negation_differs", false, Adr),
      // the model's RASH ERYTHEMATOUS and the rules' RASH: ungrouped here, so the two disagree
      ("1", "RASH", "rules_only", false, Adr),
      // the model's saved answer for drug 2 names nothing
      ("2", "VOMITING", "rules_only", false, Adr)
    )
    query(
      db,
      "SELECT passage, model, prompt_version, set_id, version FROM ai_finding WHERE term = 'HEADACHE'"
    )(r => (r.getString(1), r.getString(2), r.getInt(3), r.getString(4), r.getInt(5))) shouldBe Seq(
      ("Headache was reported.", ReaderModel.Sonnet.id, Prompt.Version, "ref", 2)
    )
  }

  it should "show no disagreement between the terms of one group" in {
    Files.write(
      Paths.get(folder.toString, "reference", "term_groups.csv"),
      "term,group\nRASH ERYTHEMATOUS,RASH\n".getBytes(UTF_8)
    )
    rules()
    enable()
    run(answering())

    query(publish("ai_groups"), "SELECT comparison FROM ai_finding WHERE term = 'RASH'")(
      _.getString(1)
    ) shouldBe Seq("both")
  }

  it should "publish one read row per formulary drug with a reference label, read or not" in {
    rules()
    val before = publish("ai_reads_before")
    val row = "SELECT rxcui, set_id, version, sections_total, sections_read, sections_failed, claims, " +
      "quotes_missing, model, cost_usd FROM ai_label_read ORDER BY rxcui"
    def rows(db: ServingDb) = query(db, row)(r =>
      (
        (r.getString(1), r.getString(2), r.getInt(3)),
        (r.getInt(4), r.getInt(5), r.getInt(6), r.getInt(7), r.getInt(8)),
        Option(r.getString(9)),
        Option(r.getObject(10)).isDefined
      )
    )
    rows(before) shouldBe Seq(
      (("1", "ref", 2), (2, 0, 0, 0, 0), None, false),
      (("2", "two", 1), (1, 0, 0, 0, 0), None, false)
    )

    enable()
    run(answering())

    rows(publish("ai_reads_after")) shouldBe Seq(
      (("1", "ref", 2), (2, 1, 1, 8, 1), Some(ReaderModel.Sonnet.id), true),
      (("2", "two", 1), (1, 1, 0, 0, 0), Some(ReaderModel.Sonnet.id), true)
    )
  }

  it should "publish empty tables before the second reader has run" in {
    val db = publish("ai_empty")
    query(db, "SELECT COUNT(*) FROM ai_finding")(_.getInt(1)) shouldBe Seq(0)
    query(db, "SELECT COUNT(*) FROM ai_score")(_.getInt(1)) shouldBe Seq(0)
    query(db, "SELECT COUNT(*) FROM ai_label_read")(_.getInt(1)) shouldBe Seq(2)
  }
}
