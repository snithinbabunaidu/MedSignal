package medsignal.signals.group

import java.nio.file.Paths

import medsignal.clean.casedetail.CaseReaction
import medsignal.common.SparkTestSession
import medsignal.labeltext.labeled.LabeledReaction
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class TermGroupsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val groups = TermGroups.of(Seq("convulsion" -> "SEIZURE", "FIT" -> "SEIZURE"))

  behavior of "TermGroups"

  it should "count a case once for the terms of one group" in {
    val rows = Seq(
      CaseReaction(1, "CONVULSION"),
      CaseReaction(1, "SEIZURE"),
      CaseReaction(2, "FIT"),
      CaseReaction(2, "RASH")
    )
    groups.apply(rows.toDS()).collect().toSet shouldBe
      Set(CaseReaction(1, "SEIZURE"), CaseReaction(2, "SEIZURE"), CaseReaction(2, "RASH"))
  }

  it should "call a group listed when a label lists any of its terms" in {
    def row(term: String, negated: Boolean): LabeledReaction =
      LabeledReaction("s", 1, term, "v", "34084-4", term, 0, term.length, negated)
    val out = groups.labeled(Seq(row("SEIZURE", negated = true), row("CONVULSION", negated = false)).toDS())
    out.collect().map(r => (r.term, r.negated, r.passage)).toSeq shouldBe Seq(
      ("SEIZURE", false, "CONVULSION")
    )
  }

  it should "reject a term in two groups and a group inside a group" in {
    an[IllegalStateException] should be thrownBy TermGroups.of(Seq("A" -> "B", "A" -> "C"))
    an[IllegalStateException] should be thrownBy TermGroups.of(Seq("A" -> "B", "B" -> "C"))
  }

  it should "read the committed file" in {
    val file = Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve("data/reference").resolve(TermGroups.FileName))
      .find(java.nio.file.Files.exists(_))
      .get
    val source = scala.io.Source.fromFile(file.toFile, "UTF-8")
    val lines =
      try source.getLines().drop(1).toList
      finally source.close()
    val field = "\"((?:[^\"]|\"\")*)\"|([^,\"]+)".r
    val pairs =
      lines.map(l => field.findAllMatchIn(l).map(m => Option(m.group(1)).getOrElse(m.group(2))).toList)
    val read = TermGroups.of(pairs.map(p => p(0) -> p(1)))
    read.of("CONVULSION") shouldBe "SEIZURE"
    read.of("SLEEP DISORDER DUE TO GENERAL MEDICAL CONDITION, INSOMNIA TYPE") shouldBe
      "SLEEP DISORDER DUE TO A GENERAL MEDICAL CONDITION"
  }
}
