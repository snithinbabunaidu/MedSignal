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
    val brands = (1 to 20).map(i => ref(s"b$i", "NEURONTIN (GABAPENTIN) CAPSULE [Y]", i))
    ids(10, brands.map(_.setId).toSet, brands ++ generics(5)) shouldBe
      Seq("b20", "b19", "b18", "b17", "b16", "b15", "b14", "g5", "g4", "g3")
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
