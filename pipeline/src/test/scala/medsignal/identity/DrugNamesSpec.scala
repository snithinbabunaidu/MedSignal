package medsignal.identity

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class DrugNamesSpec extends AnyFlatSpec with should.Matchers {

  behavior of "DrugNames.key"

  it should "trim, upper-case and collapse whitespace, keeping punctuation" in {
    DrugNames.key("  Metformin-HCl \t 500 mg ") shouldBe "METFORMIN-HCL 500 MG"
    DrugNames.key("") shouldBe ""
  }

  behavior of "DrugNames.normalize"

  it should "normalize case, punctuation and spaces" in {
    DrugNames.normalize(" Metformin-HCl  ") shouldBe "METFORMIN HCL"
    DrugNames.normalize("canagliflozin / metformin") shouldBe "CANAGLIFLOZIN METFORMIN"
    DrugNames.normalize("CANAGLIFLOZIN/METFORMIN") shouldBe "CANAGLIFLOZIN METFORMIN"
    DrugNames.normalize("...") shouldBe ""
  }

  behavior of "DrugNames.strip"

  it should "strip dose and form" in {
    DrugNames.strip("METFORMIN HCL 500 MG TABLETS") shouldBe "METFORMIN"
    DrugNames.strip("METFORMIN 500MG TAB") shouldBe "METFORMIN"
    DrugNames.strip("Zolpidem Tartrate ER 12.5 mg") shouldBe "ZOLPIDEM"
    DrugNames.strip("CIPROFLOXACIN 0.3% SOLUTION") shouldBe "CIPROFLOXACIN"
  }

  it should "strip salt words and water of crystallisation" in {
    DrugNames.strip("CEPHALEXIN MONOHYDRATE") shouldBe "CEPHALEXIN"
    DrugNames.strip("Pantoprazole Sodium Anhydrous") shouldBe "PANTOPRAZOLE"
    DrugNames.strip("FORMOTEROL FUMARATE DIHYDRATE") shouldBe "FORMOTEROL"
  }

  it should "drop text in parentheses" in {
    DrugNames.strip("LASIX (FUROSEMIDE) 40MG") shouldBe "LASIX"
  }

  it should "keep a number joined to letters that are not a unit" in {
    DrugNames.strip("VITAMIN D3 1000 IU") shouldBe "VITAMIN D3"
    DrugNames.strip("COMPOUND 5X") shouldBe "COMPOUND 5X"
  }

  it should "keep the string when stripping empties it" in {
    DrugNames.strip("SODIUM 500 MG") shouldBe "SODIUM 500 MG"
    DrugNames.strip("Tablets") shouldBe "TABLETS"
  }

  behavior of "DrugNames.splitCombination"

  it should "split combinations on the separators FAERS and RxNorm use" in {
    DrugNames.splitCombination("A\\B") shouldBe Seq("A", "B")
    DrugNames.splitCombination("a / b") shouldBe Seq("A", "B")
    DrugNames.splitCombination("A AND B") shouldBe Seq("A", "B")
    DrugNames.splitCombination("a with b") shouldBe Seq("A", "B")
    DrugNames.splitCombination("A+B;C") shouldBe Seq("A", "B", "C")
    DrugNames.splitCombination("AMLODIPINE BESYLATE\\BENAZEPRIL HYDROCHLORIDE") shouldBe
      Seq("AMLODIPINE BESYLATE", "BENAZEPRIL HYDROCHLORIDE")
  }

  it should "give a name without a separator as itself, and not split inside a word" in {
    DrugNames.splitCombination("Metformin") shouldBe Seq("METFORMIN")
    DrugNames.splitCombination("ANDROGEL") shouldBe Seq("ANDROGEL")
    DrugNames.splitCombination("WITHANIA") shouldBe Seq("WITHANIA")
    DrugNames.splitCombination("  ") shouldBe Seq.empty
  }

  behavior of "DrugNames.stripWords"

  it should "hold the unit, form and salt words from the resource file, without comments" in {
    DrugNames.stripWords should contain allOf ("MG", "TABLETS", "HYDROCHLORIDE", "USP")
    DrugNames.stripWords.exists(_.startsWith("#")) shouldBe false
    DrugNames.stripWords should not contain "METFORMIN"
  }
}
