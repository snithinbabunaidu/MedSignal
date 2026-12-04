package medsignal.labeltext.dictionary

import org.scalacheck.Gen
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should
import org.scalatestplus.scalacheck.ScalaCheckDrivenPropertyChecks

class NormalizerSpec extends AnyFlatSpec with should.Matchers with ScalaCheckDrivenPropertyChecks {

  import Normalizer.stem

  private def k(text: String): Seq[String] = Normalizer.key(text)

  behavior of "Normalizer"

  it should "map plural and singular to one stem" in {
    stem("HEADACHES") shouldBe "HEADACH"
    stem("HEADACHE") shouldBe "HEADACH"
    stem("RASHES") shouldBe "RASH"
    stem("RASH") shouldBe "RASH"
    stem("INJURIES") shouldBe "INJURY"
    stem("INJURY") shouldBe "INJURY"
    stem("DIARRHOEA") shouldBe "DIARRHEA"
    stem("DIARRHEA") shouldBe "DIARRHEA"
    k("FOURNIER'S") shouldBe Seq("FOURNIER")
    stem("PANCREATITIS") shouldBe "PANCREATITIS"
    stem("PRURITUS") shouldBe "PRURITUS"
    stem("DIZZINESS") shouldBe "DIZZINESS"
  }

  it should "leave words under four letters alone after folding" in {
    stem("IES") shouldBe "IES"
    stem("BUS") shouldBe "BUS"
    stem("AES") shouldBe "ES"
  }

  it should "fold British digraphs" in {
    k("Haemorrhage") shouldBe k("hemorrhage")
    k("HYPOGLYCAEMIA") shouldBe k("hypoglycemia")
    k("OEDEMA") shouldBe k("edema")
  }

  it should "split on hyphens and remove apostrophes" in {
    k("Stevens-Johnson syndrome") should have length 3
    k("Fournier's gangrene") shouldBe k("FOURNIERS GANGRENE")
    k("Fournier’s gangrene") shouldBe k("FOURNIERS GANGRENE")
    k("renal/hepatic, (severe)") shouldBe Seq("RENAL", "HEPATIC", "SEVER")
  }

  it should "give token offsets that reproduce the token" in {
    val text = "Severe  joint pain."
    Normalizer.tokenize(text).map(t => text.substring(t.start, t.end)) shouldBe Seq("Severe", "joint", "pain")
  }

  it should "give an empty key for text without words" in {
    k(" -- , ") shouldBe empty
    k("") shouldBe empty
  }

  it should "not depend on case" in {
    val letters = Gen.oneOf(
      Gen.alphaNumChar,
      Gen.oneOf(" -'/,.()’æœéÉö".toSeq)
    )
    forAll(Gen.listOf(letters).map(_.mkString)) { s =>
      k(s) shouldBe k(s.toLowerCase)
    }
  }
}
