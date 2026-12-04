package medsignal.identity

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ResolverSpec extends AnyFlatSpec with should.Matchers {

  private val metformin = "6809"
  private val empagliflozin = "1545653"
  private val linagliptin = "1100699"
  private val sitagliptin = "593411"

  /** Hand-made names, each with the ingredients of one concept that carries it. */
  private val built = NameIndex.fromPairs(
    Seq(
      "METFORMIN" -> Seq(metformin),
      "METFORMIN HYDROCHLORIDE" -> Seq(metformin), // a salt, mapped to its ingredient
      "GLUCOPHAGE" -> Seq(metformin), // a brand, mapped to its ingredient
      "EMPAGLIFLOZIN" -> Seq(empagliflozin),
      "LINAGLIPTIN" -> Seq(linagliptin),
      "GLYXAMBI" -> Seq(linagliptin, empagliflozin), // a combination brand
      "SITAGLIPTIN" -> Seq(sitagliptin),
      "MYSTERY" -> Seq(metformin), // the same name on two concepts with different ingredients
      "MYSTERY" -> Seq(sitagliptin),
      "SAME TWICE" -> Seq(metformin), // the same name on two concepts with the same ingredient
      "SAME TWICE" -> Seq(metformin)
    )
  )
  private val index = built.index
  private val none = Map.empty[String, Seq[String]]

  private def resolve(
      name: String,
      prodAi: Option[String] = None,
      overrides: Map[String, Seq[String]] = none
  ) =
    Resolver.resolve(NameCandidate(name, prodAi), index, overrides)

  behavior of "Resolver.resolve"

  it should "let an override win over prod_ai and the name" in {
    resolve("METFORMIN", Some("METFORMIN HYDROCHLORIDE"), Map("METFORMIN" -> Seq(sitagliptin))) shouldBe
      Seq(DrugXref("METFORMIN", Some(sitagliptin), "override", 1.0))
  }

  it should "resolve a name that only the override file knows" in {
    resolve("Jardiance", overrides = Map("JARDIANCE" -> Seq(empagliflozin))) shouldBe
      Seq(DrugXref("JARDIANCE", Some(empagliflozin), "override", 1.0))
  }

  it should "resolve a brand name through the ingredient map" in {
    resolve("Glucophage") shouldBe Seq(DrugXref("GLUCOPHAGE", Some(metformin), "exact", 0.90))
  }

  it should "let prod_ai win over the name" in {
    resolve("GLUCOPHAG", Some("METFORMIN HYDROCHLORIDE")) shouldBe
      Seq(DrugXref("GLUCOPHAG", Some(metformin), "prod_ai", 0.95))
    resolve("GLUCOPHAGE", Some("SITAGLIPTIN")) shouldBe
      Seq(DrugXref("GLUCOPHAGE", Some(sitagliptin), "prod_ai", 0.95))
  }

  it should "use prod_ai with salt words removed when the text as written is unknown" in {
    resolve("SOMETHING", Some("SITAGLIPTIN PHOSPHATE")) shouldBe
      Seq(DrugXref("SOMETHING", Some(sitagliptin), "prod_ai", 0.95))
  }

  it should "fall back to the name when prod_ai does not resolve" in {
    resolve("METFORMIN", Some("XYZZY")) shouldBe Seq(DrugXref("METFORMIN", Some(metformin), "exact", 0.90))
    resolve("METFORMIN", Some("  ")) shouldBe Seq(DrugXref("METFORMIN", Some(metformin), "exact", 0.90))
  }

  it should "match the whole normalized name exactly" in {
    resolve(" metformin ") shouldBe Seq(DrugXref("METFORMIN", Some(metformin), "exact", 0.90))
    resolve("Metformin-Hydrochloride") shouldBe
      Seq(DrugXref("METFORMIN-HYDROCHLORIDE", Some(metformin), "exact", 0.90))
  }

  it should "match after stripping dose and form" in {
    resolve("METFORMIN 500MG TAB") shouldBe
      Seq(DrugXref("METFORMIN 500MG TAB", Some(metformin), "stripped", 0.70))
  }

  it should "give one row with no rxcui for a name it cannot resolve" in {
    resolve("XYZZY") shouldBe Seq(DrugXref("XYZZY", None, "none", 0.0))
  }

  it should "yield two rows for a combination product" in {
    resolve("EMPAGLIFLOZIN\\LINAGLIPTIN").toSet shouldBe Set(
      DrugXref("EMPAGLIFLOZIN\\LINAGLIPTIN", Some(empagliflozin), "exact", 0.90),
      DrugXref("EMPAGLIFLOZIN\\LINAGLIPTIN", Some(linagliptin), "exact", 0.90)
    )
    resolve("Glyxambi").map(_.rxcui).toSet shouldBe Set(Some(empagliflozin), Some(linagliptin))
    resolve("X", Some("METFORMIN HYDROCHLORIDE\\SITAGLIPTIN PHOSPHATE"))
      .map(x => (x.rxcui, x.method))
      .toSet shouldBe
      Set((Some(metformin), "prod_ai"), (Some(sitagliptin), "prod_ai"))
  }

  it should "give one row when both parts of a combination are the same ingredient" in {
    resolve("X", Some("METFORMIN\\METFORMIN HYDROCHLORIDE")) shouldBe
      Seq(DrugXref("X", Some(metformin), "prod_ai", 0.95))
  }

  it should "leave a half-resolved combination unmatched" in {
    resolve("METFORMIN / XYZZY") shouldBe Seq(DrugXref("METFORMIN / XYZZY", None, "none", 0.0))
  }

  it should "not match an ambiguous name" in {
    built.ambiguous shouldBe 1L
    index.lookup("MYSTERY") shouldBe None
    index.lookup("SAME TWICE") shouldBe Some(Seq(metformin))
    resolve("Mystery") shouldBe Seq(DrugXref("MYSTERY", None, "none", 0.0))
  }

  it should "never return an empty sequence, and store every name under its key" in {
    Seq("", "  ", "metformin", "a\\b", "XYZZY 5 MG").foreach { name =>
      val rows = resolve(name)
      rows should not be empty
      rows.map(_.rawName).distinct shouldBe Seq(DrugNames.key(name))
    }
  }

  it should "use the fixed confidence of each method" in {
    Resolver.confidence shouldBe
      Map("override" -> 1.0, "prod_ai" -> 0.95, "exact" -> 0.90, "stripped" -> 0.70, "none" -> 0.0)
  }

  behavior of "Overrides"

  private val header = "rawName,rxcui,note"

  it should "read one row per ingredient and key the names" in {
    val rows =
      Overrides.parse(Seq(header, "Jardiance,1545653,brand", "", "glyxambi,1545653,", "GLYXAMBI,1100699,"))
    rows shouldBe Right(
      Seq(
        OverrideRow("Jardiance", "1545653", "brand"),
        OverrideRow("glyxambi", "1545653", ""),
        OverrideRow("GLYXAMBI", "1100699", "")
      )
    )
    rows.map(Overrides.byName) shouldBe
      Right(Map("JARDIANCE" -> Seq("1545653"), "GLYXAMBI" -> Seq("1545653", "1100699")))
  }

  it should "read a name with a comma when it is in double quotes" in {
    Overrides.parse(Seq(header, "\"VITAMIN A, D\",11246,two words")).map(_.map(_.rawName)) shouldBe
      Right(Seq("VITAMIN A, D"))
  }

  it should "report every bad line with its line number" in {
    Overrides.parse(Seq(header, "JARDIANCE,1545653,ok", ",abc,", "ONLYNAME", "X,,")) shouldBe
      Left(
        "line 3: missing rawName; bad rxcui: abc; line 4: expected 3 fields, found 1; line 5: missing rxcui"
      )
  }

  it should "refuse a file without a header or without a column it needs" in {
    Overrides.parse(Seq.empty) shouldBe Left("the file is empty: it must have a header line")
    Overrides.parse(Seq("rawName,note", "X,y")) shouldBe Left("missing column rxcui")
  }

  it should "accept a file with a header only, and treat a missing file as no overrides" in {
    Overrides.parse(Seq(header)) shouldBe Right(Seq.empty)
    val folder = Files.createTempDirectory("overrides")
    Overrides.read(folder.resolve("absent.csv")) shouldBe Right(Map.empty)
    val file =
      Files.write(folder.resolve("drug_overrides.csv"), s"$header\nJardiance,1545653,brand\n".getBytes(UTF_8))
    Overrides.read(file) shouldBe Right(Map("JARDIANCE" -> Seq("1545653")))
  }
}
