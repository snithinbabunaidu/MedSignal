package medsignal.labeltext.second

import medsignal.labeltext.eval.CheckedSet
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ReviewSpec extends AnyFlatSpec with should.Matchers {

  private val candidates = Seq(
    Candidate("set", 1, "34084-4", "testin", "RASH", "Rash, \"mild\",\nwas seen."),
    Candidate("set", 1, "34084-4", "testin", "NAUSEA", "- nausea")
  )

  "The review sheet" should "be ordered by term and keep quotes, commas and formulas harmless" in {
    val rows = Review.csv(Review.sheet(candidates))
    rows.head shouldBe Review.Header
    rows.tail.map(_(2)) shouldBe Seq("NAUSEA", "RASH")
    rows.tail.map(_(3)) shouldBe Seq("'- nausea", "Rash, \"mild\", was seen.")
  }

  it should "not be read back until every row is answered" in {
    Review.answers(Review.sheet(candidates)).left.map(_.size) shouldBe Left(2)
  }

  it should "ask every differing row and a fixed sample of the agreed ones, without their answers" in {
    def row(term: String) = Candidate("set", 1, "34084-4", "testin", term, "text")
    val agreed = Seq("A", "B", "C").map(row(_).copy(reaction = "y", negated = "n"))
    val (ask, trusted) = Review.shorter(Seq(row("D")), agreed, 2)
    ask.size shouldBe 3
    ask.map(_.reaction).distinct shouldBe Seq("")
    trusted.map(c => (c.reaction, c.note)) shouldBe Seq("y" -> "not checked")
    (ask ++ trusted).map(_.term).sorted shouldBe Seq("A", "B", "C", "D")
    Review.shorter(Seq(row("D")), agreed.reverse, 2) shouldBe ((ask, trusted))
    Review.answers(Review.sheet(trusted)).map(_.size) shouldBe Right(1)
  }

  it should "become checked files that the scorer can read" in {
    val filled = Review
      .sheet(candidates)
      .replace("\"- nausea\"", "\"- nausea\"")
      .replace("\"'- nausea\",\"\",\"\"", "\"'- nausea\",\"Y\",\"\"")
      .replace("was seen.\",\"\",\"\"", "was seen.\",\"n\",\"\"")
    val Right(answers) = Review.answers(filled): @unchecked
    val Seq((name, body)) = Review.checkedFiles(answers, Map(("set", 1) -> Seq("34084-4")), "A"): @unchecked
    name shouldBe "set_v1_A.json"
    val Right(label) = CheckedSet.parse(body.getBytes("UTF-8")): @unchecked
    label.annotator shouldBe "A"
    label.reactions.map(r => r.term -> r.negated) shouldBe Seq("NAUSEA" -> false)
  }
}
