package medsignal.labeltext.eval

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class HoldoutReportSpec extends AnyFlatSpec with should.Matchers {

  private def file(lines: String*): Path = {
    val p = Files.createTempFile("challenge", ".jsonl")
    p.toFile.deleteOnExit()
    Files.write(p, lines.mkString("", "\n", "\n").getBytes(UTF_8))
    p
  }

  behavior of "HoldoutReport"

  it should "join each mention to its sentence and leave out a wording that is not in it" in {
    val sentences = file("""{"id": 2, "sentence": "No cases of pancreatitis were observed."}""")
    val annotations = file(
      """{"id": 2, "mentions": [{"wording": "pancreatitis", "negated": true}, {"wording": "rash", "negated": false}]}"""
    )
    HoldoutReport.mentions(sentences, annotations).map(_.wording) shouldBe Seq("pancreatitis")
  }

  it should "count negated and plain mentions separately" in {
    val s = "No cases of pancreatitis were observed, but nausea was common."
    HoldoutReport.score(
      Seq(ChallengeMention(2, s, "pancreatitis", true), ChallengeMention(2, s, "nausea", false))
    ) shouldBe NegationCounts(1, 1, 1, 1)
  }
}
