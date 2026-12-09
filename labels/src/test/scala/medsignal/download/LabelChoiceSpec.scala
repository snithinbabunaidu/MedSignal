package medsignal.download

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LabelChoiceSpec extends AnyFlatSpec with Matchers:

  private def ref(id: String, title: String, version: Int = 1, date: String = "Jan 01, 2020"): SplRef =
    SplRef(id, version, title, date)
  private def generics(n: Int): Seq[SplRef] =
    (1 to n).map(i => ref(s"g$i", "GABAPENTIN CAPSULE [X]", date = f"Jan $i%02d, 2024"))
  private def ids(limit: Int, brands: Set[String], refs: Seq[SplRef], name: String = "gabapentin") =
    LabelChoice.choose(name, brands, refs, limit).map(_.setId)

  behavior of "LabelChoice"

  it should "keep everything without a limit" in {
    ids(0, Set.empty, generics(20)) should have size 20
  }

  it should "take the newest generics after the brand label" in {
    ids(3, Set("b"), generics(9) :+ ref("b", "NEURONTIN (GABAPENTIN) CAPSULE [Y]")) shouldBe
      Seq("b", "g9", "g8")
  }

  it should "keep places for generics when there are many brand labels, longest history first" in {
    val brands = (1 to 20).map(i => ref(s"b$i", "GABAPENTIN CAPSULE [Y]", i))
    ids(10, brands.map(_.setId).toSet, brands ++ generics(5)) shouldBe
      Seq("b20", "b19", "b18", "b17", "b16", "b15", "b14", "g5", "g4", "g3")
  }

  it should "take trade-named brand labels newest first, whatever their version number" in {
    val trade =
      (1 to 9).map(i => ref(s"t$i", "NEURONTIN (GABAPENTIN) CAPSULE [Y]", 10 - i, f"Mar $i%02d, 2025"))
    ids(10, trade.map(_.setId).toSet, trade ++ generics(5)) shouldBe
      Seq("t9", "t8", "t7", "t6", "t5", "t4", "t3", "g5", "g4", "g3")
  }

  it should "put a trade-named brand label before a generic-named NDA label with a longer history" in {
    val plain = (1 to 8).map(i => ref(s"n$i", "GABAPENTIN TABLET [REPACKAGER]", 30 + i, "Jun 01, 2026"))
    val brand = ref("b", "NEURONTIN (GABAPENTIN) TABLET, FILM COATED [VIATRIS]", 2, "Jan 01, 2019")
    ids(10, (plain :+ brand).map(_.setId).toSet, plain ++ generics(5) :+ brand) shouldBe
      Seq("b", "n8", "n7", "n6", "n5", "n4", "n3", "g5", "g4", "g3")
  }

  // the NDA list of furosemide on 2026-12-08, the 16 labels with the most versions and the three trade names
  private val furosemideNda = Seq(
    ("39fd32f2", 33, "May 20, 2026", "FUROSEMIDE INJECTION, SOLUTION [HOSPIRA, INC.]"),
    (
      "eac958dd",
      20,
      "Aug 03, 2026",
      "FUROSCIX (FUROSEMIDE) INJECTION FUROSCIX (FUROSEMIDE INJECTION 80 MG/ 10 ML) INJECTION " +
        "[SCPHARMACEUTICALS INC., A WHOLLY OWNED SUBSIDIARY OF MANNKIND CORPORATION]"
    ),
    ("71b48f4d", 18, "May 25, 2026", "FUROSEMIDE INJECTION, SOLUTION [CARDINAL HEALTH 107, LLC]"),
    (
      "9e493331",
      18,
      "Feb 23, 2026",
      "FUROSEMIDE TABLET FUROSEMIDE SOLUTION [HIKMA PHARMACEUTICALS USA INC.]"
    ),
    ("a2e46e16", 17, "Nov 01, 2023", "FUROSEMIDE TABLET [A-S MEDICATION SOLUTIONS]"),
    ("aaced7a8", 16, "May 20, 2026", "FUROSEMIDE INJECTION, SOLUTION [HOSPIRA, INC.]"),
    ("8e0bac29", 16, "May 13, 2026", "FUROSEMIDE INJECTION, SOLUTION [CARDINAL HEALTH 107, LLC]"),
    ("0a9a73b7", 14, "Jun 15, 2021", "FUROSEMIDE TABLET [A-S MEDICATION SOLUTIONS]"),
    ("869c9eeb", 14, "Sep 04, 2019", "FUROSEMIDE INJECTION, SOLUTION [GENERAL INJECTABLES & VACCINES, INC]"),
    ("b0115c7b", 13, "Mar 29, 2019", "FUROSEMIDE TABLET [A-S MEDICATION SOLUTIONS]"),
    ("42478c55", 8, "Jun 10, 2026", "FUROSEMIDE INJECTION, SOLUTION [CARDINAL HEALTH 107, LLC]"),
    ("2c9b4d8f", 7, "Oct 02, 2025", "LASIX (FUROSEMIDE) TABLET [VALIDUS PHARMACEUTICALS LLC]"),
    (
      "75d5611a",
      7,
      "Jun 25, 2026",
      "FUROSEMIDE INJECTION, SOLUTION [HF ACQUISITION CO LLC, DBA HEALTHFIRST]"
    ),
    ("ddfc41a9", 7, "Mar 12, 2025", "FUROSEMIDE INJECTION [HIKMA PHARMACEUTICALS USA INC.]"),
    ("d75ba8bd", 6, "Nov 02, 2026", "FUROSEMIDE INJECTION, SOLUTION [CARDINAL HEALTH 107, LLC]"),
    ("cb27654f", 3, "Dec 02, 2025", "LASIX ONYU (FUROSEMIDE) INJECTION [SQ INNOVATION, INC.]")
  ).map { case (id, version, date, title) => ref(id, title, version, date) }

  it should "keep both Lasix labels of furosemide" in {
    val anda = (1 to 9).map(i => ref(s"a$i", "FUROSEMIDE TABLET [GENERIC MAKER]", date = f"Nov $i%02d, 2026"))
    val chosen = ids(10, furosemideNda.map(_.setId).toSet, furosemideNda ++ anda, "furosemide")
    // Furoscix, Lasix Onyu and Lasix; then the generic-named NDA labels by version; then the newest generics
    chosen shouldBe
      Seq(
        "eac958dd",
        "cb27654f",
        "2c9b4d8f",
        "39fd32f2",
        "71b48f4d",
        "9e493331",
        "a2e46e16",
        "a9",
        "a8",
        "a7"
      )
  }

  it should "tell a trade name from a generic name in a title" in {
    val trade = Seq(
      "furosemide" -> "LASIX (FUROSEMIDE) TABLET [VALIDUS PHARMACEUTICALS LLC]",
      "valproate" -> "DEPAKOTE ER (DIVALPROEX SODIUM) TABLET, EXTENDED RELEASE [ABBVIE INC.]",
      "levothyroxine" -> "LEVO-T (LEVOTHYROXINE SODIUM) TABLET [CEDIPROF, INC.]",
      "adalimumab" -> "AMJEVITA (ADALIMUMAB-ATTO) INJECTION [AMGEN, INC]"
    )
    val generic = Seq(
      "furosemide" -> "FUROSEMIDE INJECTION, SOLUTION [HOSPIRA, INC.]",
      "valproate" -> "VALPROIC (VALPROIC ACID) CAPSULE, LIQUID FILLED [ACTAVIS PHARMA, INC.]",
      "adalimumab" -> "ADALIMUMAB (ADALIMUMAB-FKJP) KIT [BIOCON BIOLOGICS INC]",
      "adalimumab" -> "ADALIMUMAB-AACF (ADALIMUMAB) KIT [FRESENIUS KABI USA, LLC]",
      "adalimumab" -> "ADALIMUMAB-RYVK KIT [TEVA PHARMACEUTICALS USA, INC.]"
    )
    trade.filterNot((name, title) => LabelChoice.tradeNamed(name, title)) shouldBe empty
    generic.filter((name, title) => LabelChoice.tradeNamed(name, title)) shouldBe empty
  }

  it should "keep the first biological product among many later ones" in {
    val later =
      (1 to 12).map(i => ref(s"l$i", "AMJEVITA (ADALIMUMAB-ATTO) INJECTION [AMGEN]", 5, f"Nov $i%02d, 2026"))
    val first = ref("h", "HUMIRA (ADALIMUMAB) KIT [ABBVIE INC.]", 2154, "Feb 06, 2026")
    ids(10, (later :+ first).map(_.setId).toSet, later ++ generics(5) :+ first, "adalimumab").take(3) shouldBe
      Seq("h", "l12", "l11")
  }

  it should "not put a label last for its name when the labels were found by the RxNorm id" in {
    val combination =
      ref("c", "DEPAKOTE PLUS (DIVALPROEX SODIUM AND OTHER) TABLET [X]", date = "Jan 02, 2026")
    val single = ref("s", "DEPAKOTE (DIVALPROEX SODIUM) TABLET, DELAYED RELEASE [ABBVIE INC.]")
    val chosen =
      LabelChoice.choose("valproate", Set("c", "s"), Seq(combination, single), 1, sameIngredient = true)
    chosen.map(_.setId) shouldBe Seq("s")
  }

  it should "prefer a single ingredient to a combination" in {
    val combination = ref("c", "JANUMET (SITAGLIPTIN AND METFORMIN) TABLET [M]", 61)
    val single = ref("s", "JANUVIA (SITAGLIPTIN) TABLET, FILM COATED [M]", 5)
    val generic = ref("g", "SITAGLIPTIN AND METFORMIN HCL TABLET [A AND B]", date = "Jan 02, 2026")
    val plain = ref("p", "SITAGLIPTIN TABLET, FILM COATED [A, B AND C]")
    ids(1, Set("c", "s"), Seq(combination, single), "sitagliptin") shouldBe Seq("s")
    ids(1, Set.empty, Seq(generic, plain), "sitagliptin") shouldBe Seq("p")
  }

  it should "put a longer name that contains the ingredient last" in {
    val other = ref("o", "NEXIUM (ESOMEPRAZOLE MAGNESIUM) CAPSULE [A]", 90)
    val own = ref("w", "PRILOSEC (OMEPRAZOLE MAGNESIUM) GRANULE [A]", 3)
    ids(1, Set("o", "w"), Seq(other, own), "omeprazole") shouldBe Seq("w")
  }
