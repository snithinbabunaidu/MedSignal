package medsignal.api.signals

import medsignal.api.{ApiSpecBase, DrugDetail, SignalRow}
import org.http4s.Status
import org.scalatest.OneInstancePerTest

/** Each test has its own database. */
class CloseWordingsSpec extends ApiSpecBase with OneInstancePerTest:

  private def unlabeled(term: String, set: String = "set-can", status: String = "unlabeled"): Unit =
    sql(s"""INSERT INTO signal VALUES ('1373458', '$term', 20, 480, 300, 99200, 5.0, 40.0, 5.0, 3.0, 8.0,
          0.75, 0.1, 1.0, '2018Q1', FALSE, FALSE, '$status', '$set', 7, NULL, '34084-4', 'open')""")

  private def onLabel(
      term: String,
      version: Int = 7,
      negated: Boolean = false,
      extractor: String = "x1"
  ): Unit =
    sql(s"""INSERT INTO labeled_reaction VALUES ('1373458', 'set-can', $version, '$term', '$extractor',
          '43685-7', 'The label says $term.', 0, 10, $negated)""")

  private def rows: List[SignalRow] = as[List[SignalRow]](get("/api/signals")._2)

  private def notes: Map[String, List[String]] =
    rows.filter(_.signal.rxcui == "1373458").map(r => r.signal.term -> r.signal.closeOnLabel).toMap

  behavior of "the list of close wordings"

  it should "hold no reaction twice and pair only what was put together" in {
    val groups = CloseWordings.groups
    groups("ANAPHYLACTIC SHOCK") should contain("ANAPHYLACTIC REACTION")
    groups("ANAPHYLACTIC REACTION") should contain("ANAPHYLACTIC SHOCK")
    groups.foreach((term, others) => others should not contain term)
    // words in common are not enough
    List("VENTRICULAR FIBRILLATION", "MYOCARDIAL DEPRESSION", "HEPATIC INFARCTION").foreach { term =>
      groups.get(term) shouldBe None
    }
  }

  it should "refuse a file it cannot trust" in {
    CloseWordings.parse("group,term\na,ONE\na,TWO\n") shouldBe Right(
      Map("ONE" -> List("TWO"), "TWO" -> List("ONE"))
    )
    CloseWordings.parse("group,term\na,ONE\na,ONE\n").left.getOrElse("") should include("twice")
    CloseWordings.parse("group,term\na,ONE\n").left.getOrElse("") should include("one term")
    CloseWordings.parse("group,term\na,one\na,TWO\n").left.getOrElse("") should include("a,one")
    CloseWordings.parse("group,term\nONE\n").isLeft shouldBe true
  }

  behavior of "the note beside a signal"

  it should "name the close reaction the label states, once, and change nothing else" in {
    unlabeled("ANAPHYLACTIC SHOCK")
    val before = rows
    onLabel("ANAPHYLACTIC REACTION")
    onLabel("ANAPHYLACTIC REACTION", extractor = "x2")
    notes("ANAPHYLACTIC SHOCK") shouldBe List("anaphylactic reaction")
    notes("KETOACIDOSIS") shouldBe Nil
    rows.map(r => r.copy(signal = r.signal.copy(closeOnLabel = Nil))) shouldBe before
  }

  it should "say nothing for a denied reaction, another version, another label or another group" in {
    unlabeled("ANAPHYLACTIC SHOCK")
    onLabel("ANAPHYLACTIC REACTION", negated = true)
    onLabel("ANAPHYLACTOID REACTION", version = 6)
    onLabel("PANCREATITIS")
    sql(
      """INSERT INTO labeled_reaction VALUES ('6809', 'set-met', 12, 'TYPE I HYPERSENSITIVITY', 'x1', '43685-7',
          'Type I hypersensitivity.', 0, 10, FALSE)"""
    )
    notes("ANAPHYLACTIC SHOCK") shouldBe Nil
  }

  it should "be given only where the reaction was not found" in {
    unlabeled("RENAL FAILURE", status = "labeled")
    unlabeled("ACUTE KIDNEY INJURY")
    onLabel("RENAL IMPAIRMENT")
    notes("RENAL FAILURE") shouldBe Nil
    notes("ACUTE KIDNEY INJURY") shouldBe List("renal impairment")
  }

  it should "be on the drug page too, with a name written as a name" in {
    unlabeled("TOXIC EPIDERMAL NECROLYSIS")
    onLabel("STEVENS-JOHNSON SYNDROME")
    val (status, json) = get("/api/drugs/1373458")
    status shouldBe Status.Ok
    as[DrugDetail](json).signals.find(_.term == "TOXIC EPIDERMAL NECROLYSIS").map(_.closeOnLabel) shouldBe
      Some(List("Stevens-Johnson syndrome"))
  }

  it should "leave the list as it is when no label reading is published" in {
    unlabeled("ANAPHYLACTIC SHOCK")
    sql("DROP TABLE labeled_reaction")
    val (status, json) = get("/api/signals")
    status shouldBe Status.Ok
    as[List[SignalRow]](json).flatMap(_.signal.closeOnLabel) shouldBe Nil
  }
