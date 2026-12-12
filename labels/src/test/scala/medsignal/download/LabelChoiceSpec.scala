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

  it should "keep the generics it already holds when newer ones are published" in {
    val held = Set("g2", "g4", "g6")
    LabelChoice.choose("gabapentin", Set.empty, generics(9), 3, held = held).map(_.setId) shouldBe
      Seq("g6", "g4", "g2")
  }

  it should "fill the free places with new labels when too few are held" in {
    LabelChoice.choose("gabapentin", Set.empty, generics(9), 3, held = Set("g2")).map(_.setId) shouldBe
      Seq("g2", "g9", "g8")
  }

  it should "keep the held brand labels, and still take a new first trade-named label" in {
    val trade =
      (1 to 9).map(i => ref(s"t$i", "NEURONTIN (GABAPENTIN) CAPSULE [Y]", 1, f"Mar $i%02d, 2025"))
    val held = Set("t1", "t2", "t3", "t4", "t5", "t6", "t7", "g1", "g2", "g3")
    LabelChoice
      .choose("gabapentin", trade.map(_.setId).toSet, trade ++ generics(5), 10, held = held)
      .map(_.setId) shouldBe Seq("t9", "t7", "t6", "t5", "t4", "t3", "t2", "g3", "g2", "g1")
  }

  it should "choose the same labels on a later day once they are held" in {
    val day1 = generics(5)
    val first = LabelChoice.choose("gabapentin", Set.empty, day1, 3).map(_.setId)
    val day2 = day1 ++ (6 to 8).map(i => ref(s"g$i", "GABAPENTIN CAPSULE [X]", date = f"Feb $i%02d, 2024"))
    LabelChoice.choose("gabapentin", Set.empty, day2, 3, held = first.toSet).map(_.setId) shouldBe first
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
      "adalimumab" -> "AMJEVITA (ADALIMUMAB-ATTO) INJECTION [AMGEN, INC]",
      // the trade name ends with the salt, as the generic name does
      "clindamycin" -> "CLEOCIN HYDROCHLORIDE (CLINDAMYCIN HYDROCHLORIDE) CAPSULE [PHARMACIA & UPJOHN COMPANY LLC]",
      "clindamycin" -> "CLEOCIN PHOSPHATE (CLINDAMYCIN PHOSPHATE) INJECTION, SOLUTION [HENRY SCHEIN, INC.]"
    )
    val generic = Seq(
      "furosemide" -> "FUROSEMIDE INJECTION, SOLUTION [HOSPIRA, INC.]",
      "valproate" -> "VALPROIC (VALPROIC ACID) CAPSULE, LIQUID FILLED [ACTAVIS PHARMA, INC.]",
      "adalimumab" -> "ADALIMUMAB (ADALIMUMAB-FKJP) KIT [BIOCON BIOLOGICS INC]",
      "adalimumab" -> "ADALIMUMAB-AACF (ADALIMUMAB) KIT [FRESENIUS KABI USA, LLC]",
      "adalimumab" -> "ADALIMUMAB-RYVK KIT [TEVA PHARMACEUTICALS USA, INC.]",
      "sertraline" -> "SERTRALINE HCL (SERTRALINE HYDROCHLORIDE) CAPSULE [ALMATICA PHARMA LLC]",
      "prednisone" -> "PREDNISONE TABLETS, USP, 5 MG (PREDNISONE) TABLET [APHENA PHARMA SOLUTIONS - TENNESSEE, LLC]"
    )
    trade.filterNot((name, title) => LabelChoice.tradeNamed(name, title)) shouldBe empty
    generic.filter((name, title) => LabelChoice.tradeNamed(name, title)) shouldBe empty
  }

  it should "tell a product of local use from one that is swallowed or injected" in {
    val local = Seq(
      "VIGAMOX (MOXIFLOXACIN HYDROCHLORIDE) SOLUTION/ DROPS [HARROW EYE, LLC]",
      "CLEOCIN T (CLINDAMYCIN PHOSPHATE) SOLUTION CLEOCIN T (CLINDAMYCIN PHOSPHATE) LOTION " +
        "CLEOCIN T (CLINDAMYCIN PHOSPHATE) GEL [PHARMACIA & UPJOHN COMPANY LLC]",
      "OFLOXACIN (OFLOXACIN OTIC) SOLUTION [REMEDYREPACK INC.]",
      "CLINDAMYCIN PHOSPHATE GEL [A]"
    )
    val other = Seq(
      // as in the reference choice of the pipeline: a suppository and an inhaler are not local
      "CLEOCIN (CLINDAMYCIN PHOSPHATE) SUPPOSITORY [PHARMACIA & UPJOHN COMPANY LLC]",
      "AVELOX (MOXIFLOXACIN HYDROCHLORIDE) TABLET, FILM COATED [PHYSICIANS TOTAL CARE, INC.]",
      "CLEOCIN PHOSPHATE (CLINDAMYCIN PHOSPHATE) INJECTION, SOLUTION [HENRY SCHEIN, INC.]",
      "GABAPENTIN CAPSULE, GELATIN COATED [A]",
      // forms that can be either decide nothing
      "VALPROIC ACID SOLUTION [REMEDYREPACK INC.]",
      "PULMICORT FLEXHALER (BUDESONIDE) AEROSOL, POWDER [RUBICON HOLDINGS INC.]",
      // one product of the label is swallowed
      "X (Y) TABLET X (Y) CREAM [A]"
    )
    local.filterNot(LabelChoice.localUse) shouldBe empty
    other.filter(LabelChoice.localUse) shouldBe empty
  }

  // from the NDA list of clindamycin on 2026-12-10
  private val clindamycinNda = Seq(
    (
      "4a3901a4",
      31,
      "Nov 16, 2026",
      "CLEOCIN T (CLINDAMYCIN PHOSPHATE) SOLUTION CLEOCIN T (CLINDAMYCIN PHOSPHATE) LOTION " +
        "CLEOCIN T (CLINDAMYCIN PHOSPHATE) GEL [PHARMACIA & UPJOHN COMPANY LLC]"
    ),
    (
      "f9be442d",
      24,
      "Nov 16, 2026",
      "CLEOCIN (CLINDAMYCIN PHOSPHATE) CREAM [PHARMACIA & UPJOHN COMPANY LLC]"
    ),
    (
      "184acaee",
      6,
      "Oct 29, 2026",
      "CLEOCIN PHOSPHATE (CLINDAMYCIN PHOSPHATE) INJECTION, SOLUTION [HENRY SCHEIN, INC.]"
    ),
    (
      "df9a2a41",
      41,
      "Sep 16, 2026",
      "CLEOCIN HYDROCHLORIDE (CLINDAMYCIN HYDROCHLORIDE) CAPSULE [PHARMACIA & UPJOHN COMPANY LLC]"
    ),
    (
      "05a75685",
      60,
      "Jul 31, 2026",
      "CLEOCIN PHOSPHATE (CLINDAMYCIN PHOSPHATE) INJECTION, SOLUTION CLEOCIN PHOSPHATE (0009-6582) " +
        "(STANDALONE) (CLINDAMYCIN PHOSPHATE) INJECTION, SOLUTION [PHARMACIA & UPJOHN COMPANY LLC]"
    ),
    ("44fa506b", 19, "May 11, 2026", "CLINDAMYCIN PHOSPHATE INJECTION, SOLUTION [BAXTER HEALTHCARE COMPANY]"),
    (
      "78c329f9",
      10,
      "May 11, 2026",
      "ZIANA (CLINDAMYCIN PHOSPHATE AND TRETINOIN) GEL [BAUSCH HEALTH US, LLC]"
    ),
    (
      "3db26227",
      32,
      "Mar 11, 2026",
      "CLEOCIN (CLINDAMYCIN PHOSPHATE) SUPPOSITORY [PHARMACIA & UPJOHN COMPANY LLC]"
    ),
    ("0423007f", 13, "Feb 23, 2026", "XACIATO (CLINDAMYCIN PHOSPHATE) GEL [ORGANON LLC]"),
    (
      "fe8bb204",
      12,
      "Jan 08, 2026",
      "CLINDESSE (CLINDAMYCIN PHOSPHATE) CREAM [PADAGIS ISRAEL PHARMACEUTICALS LTD]"
    ),
    (
      "697e760a",
      20,
      "Aug 21, 2025",
      "ONEXTON (CLINDAMYCIN PHOSPHATE AND BENZOYL PEROXIDE) GEL [BAUSCH HEALTH US, LLC]"
    ),
    (
      "b33736bc",
      3,
      "Jul 29, 2024",
      "CLEOCIN HYDROCHLORIDE (CLINDAMYCIN HYDROCHLORIDE) CAPSULE [REDPHARM DRUG, INC.]"
    )
  ).map { case (id, version, date, title) => ref(id, title, version, date) }

  it should "take the Cleocin capsules and injections of clindamycin before its topical products" in {
    val capsules =
      (1 to 3).map(i =>
        ref(s"c$i", "CLINDAMYCIN HYDROCHLORIDE CAPSULE [GENERIC MAKER]", date = f"Jan $i%02d, 2026")
      )
    val gels =
      (1 to 2).map(i => ref(s"t$i", "CLINDAMYCIN PHOSPHATE GEL [GENERIC MAKER]", date = f"Nov $i%02d, 2026"))
    val chosen = LabelChoice
      .choose("clindamycin", clindamycinNda.map(_.setId).toSet, clindamycinNda ++ gels ++ capsules, 10, true)
      .map(_.setId)
    // the injections, the capsules and the suppository, newest first; then Cleocin T and the cream; then the
    // generic capsules. Both Cleocin HCl capsule labels are within the limit.
    chosen shouldBe
      Seq(
        "184acaee",
        "df9a2a41",
        "05a75685",
        "3db26227",
        "b33736bc",
        "4a3901a4",
        "f9be442d",
        "c3",
        "c2",
        "c1"
      )
  }

  // the NDA list of moxifloxacin on 2026-12-10
  private val moxifloxacinNda = Seq(
    ("12053b08", 4, "Jan 26, 2026", "VIGAMOX (MOXIFLOXACIN HYDROCHLORIDE) SOLUTION/ DROPS [HARROW EYE, LLC]"),
    (
      "6067b2ee",
      4,
      "Jul 19, 2024",
      "MOXIFLOXACIN (MOXIFLOXACIN HYDROCHLORIDE) INJECTION, SOLUTION [HP HALDEN PHARMA AS]"
    ),
    (
      "a4e28b09",
      7,
      "May 09, 2024",
      "MOXIFLOXACIN (MOXIFLOXACIN HYDROCHLORIDE) INJECTION, SOLUTION [FRESENIUS KABI USA, LLC]"
    ),
    (
      "ad783689",
      3,
      "Apr 21, 2023",
      "VIGAMOX (MOXIFLOXACIN HYDROCHLORIDE) SOLUTION/ DROPS [NOVARTIS PHARMACEUTICALS CORPORATION]"
    ),
    (
      "5c14c87a",
      1,
      "Jan 03, 2012",
      "VIGAMOX (MOXIFLOXACIN HYDROCHLORIDE) SOLUTION [PHYSICIANS TOTAL CARE, INC.]"
    ),
    (
      "222e661d",
      6,
      "Dec 15, 2011",
      "AVELOX (MOXIFLOXACIN HYDROCHLORIDE) TABLET, FILM COATED [PHYSICIANS TOTAL CARE, INC.]"
    ),
    (
      "68cca7e1",
      1,
      "Sep 14, 2011",
      "VIGAMOX (MOXIFLOXACIN HYDROCHLORIDE) SOLUTION [REBEL DISTRIBUTORS CORP]"
    ),
    (
      "fe9226f8",
      2,
      "Aug 15, 2011",
      "AVELOX (MOXIFLOXACIN HYDROCHLORIDE) TABLET, FILM COATED [REDPHARM DRUG INC.]"
    ),
    (
      "7d74dfa6",
      1,
      "Feb 26, 2010",
      "AVELOX ABC PACK (MOXIFLOXACIN HYDROCHLORIDE) TABLET, FILM COATED [STAT RX USA]"
    )
  ).map { case (id, version, date, title) => ref(id, title, version, date) }

  it should "put the Avelox tablets of moxifloxacin before the newer Vigamox eye drops" in {
    val tablets = (1 to 5).map(i =>
      ref(s"m$i", "MOXIFLOXACIN TABLET, FILM COATED [GENERIC MAKER]", date = f"Jan $i%02d, 2026")
    )
    val chosen = LabelChoice
      .choose("moxifloxacin", moxifloxacinNda.map(_.setId).toSet, moxifloxacinNda ++ tablets, 10, true)
      .map(_.setId)
    val avelox = Seq("222e661d", "fe9226f8", "7d74dfa6").map(chosen.indexOf)
    val drops = Seq("12053b08", "ad783689").map(chosen.indexOf)
    avelox.min should be >= 0
    avelox.max should be < drops.min
  }

  it should "take the tablets of ofloxacin before the newer eye and ear solutions" in {
    val brand = ref("7aab4449", "OCUFLOX (OFLOXACIN) SOLUTION/ DROPS [ALLERGAN, INC.]", 13, "Jan 09, 2025")
    val tablets = Seq(
      ref("93ed9f70", "OFLOXACIN TABLET, FILM COATED [MODAVAR PHARMACEUTICALS LLC]", 3, "Jun 23, 2026"),
      ref("c677b35c", "OFLOXACIN TABLET, FILM COATED [CADILA PHARMACEUTICALS LIMITED]", 15, "Sep 20, 2024")
    )
    val solutions =
      (1 to 6).map(i => ref(s"s$i", "OFLOXACIN SOLUTION [REPACKAGER]", date = f"Nov $i%02d, 2026"))
    val otic =
      (1 to 6).map(i => ref(s"o$i", "OFLOXACIN (OFLOXACIN OTIC) SOLUTION [X]", date = f"Dec $i%02d, 2026"))
    val chosen =
      LabelChoice
        .choose("ofloxacin", Set(brand.setId), otic ++ solutions ++ tablets :+ brand, 10, true)
        .map(_.setId)
    // the only trade name, then the tablets, then the titles that do not say, then the ear solutions
    chosen shouldBe Seq("7aab4449", "93ed9f70", "c677b35c", "s6", "s5", "s4", "s3", "s2", "s1", "o6")
  }

  it should "still fetch the tablets of ofloxacin when only eye and ear solutions are held" in {
    val brand = ref("7aab4449", "OCUFLOX (OFLOXACIN) SOLUTION/ DROPS [ALLERGAN, INC.]", 13, "Jan 09, 2025")
    val tablets = Seq(
      ref("93ed9f70", "OFLOXACIN TABLET, FILM COATED [MODAVAR PHARMACEUTICALS LLC]", 3, "Jun 23, 2026"),
      ref("c677b35c", "OFLOXACIN TABLET, FILM COATED [CADILA PHARMACEUTICALS LIMITED]", 15, "Sep 20, 2024")
    )
    val solutions =
      (1 to 6).map(i => ref(s"s$i", "OFLOXACIN SOLUTION [REPACKAGER]", date = f"Nov $i%02d, 2026"))
    val otic =
      (1 to 6).map(i => ref(s"o$i", "OFLOXACIN (OFLOXACIN OTIC) SOLUTION [X]", date = f"Dec $i%02d, 2026"))
    // what a data folder held before the route was looked at: the brand and nine solutions, no tablet
    val held = Set("7aab4449", "s4", "s5", "s6") ++ otic.map(_.setId)
    val chosen =
      LabelChoice
        .choose("ofloxacin", Set(brand.setId), otic ++ solutions ++ tablets :+ brand, 10, true, held)
        .map(_.setId)
    // being held does not outrank the route: the tablets come in, and held solutions lead their own group
    chosen shouldBe Seq("7aab4449", "93ed9f70", "c677b35c", "s6", "s5", "s4", "s3", "s2", "s1", "o6")
  }

  it should "put a held label before a newer one of the same route, and not before a better route" in {
    val tablets =
      (1 to 4).map(i => ref(s"t$i", "OFLOXACIN TABLET [X]", date = f"Mar $i%02d, 2026"))
    val drops =
      (1 to 4).map(i => ref(s"d$i", "OFLOXACIN (OFLOXACIN OTIC) SOLUTION [X]", date = f"Apr $i%02d, 2026"))
    LabelChoice
      .choose("ofloxacin", Set.empty, drops ++ tablets, 3, true, Set("t1", "d1", "d2", "d3"))
      .map(_.setId) shouldBe Seq("t1", "t4", "t3")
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
