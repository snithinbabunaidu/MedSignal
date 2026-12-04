package medsignal.raw.faers

import scala.io.Source
import scala.util.Using

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class FaersLineParsersSpec extends AnyFlatSpec with should.Matchers {

  private val demoHeader =
    "primaryid$caseid$caseversion$i_f_code$event_dt$mfr_dt$init_fda_dt$fda_dt$rept_cod$auth_num$mfr_num$mfr_sndr$lit_ref$age$age_cod$age_grp$sex$e_sub$wt$wt_cod$rept_dt$to_mfr$occp_cod$reporter_country$occr_country"

  private val drugHeader =
    "primaryid$caseid$drug_seq$role_cod$drugname$prod_ai$val_vbm$route$dose_vbm$cum_dose_chr$cum_dose_unit$dechal$rechal$lot_num$exp_dt$nda_num$dose_amt$dose_unit$dose_form$dose_freq"

  private val reacHeader = "primaryid$caseid$pt$drug_rec_act"
  private val outcHeader = "primaryid$caseid$outc_cod"
  private val indiHeader = "primaryid$caseid$indi_drug_seq$indi_pt"

  /** A DRUG line with the six columns this task reads and the other fourteen empty. */
  private def drugLine(
      primaryid: String = "7001",
      caseid: String = "77",
      seq: String = "2",
      role: String = "SS",
      name: String = "ASPIRIN",
      ingredient: String = "ACETYLSALICYLIC ACID"
  ): String = Seq(primaryid, caseid, seq, role, name, ingredient).mkString("$") + "$" * 14

  /** A DEMO line with the given age and everything else fixed. */
  private def demoLine(primaryid: String = "9001", version: String = "1", age: String = "44"): String =
    s"$primaryid$$90$$$version$$F$$20240102$$20240201$$20240105$$20240301$$EXP$$$$M-1$$ACME$$$$$age$$YR$$$$F$$Y$$$$$$20240301$$$$MD$$US$$CA"

  /** The lines of a fixture as they are in the file, including any carriage return. */
  private def fixture(path: String): List[String] = {
    val url = Option(getClass.getClassLoader.getResource(s"I2/raw/faers/$path"))
      .getOrElse(fail(s"no test resource $path"))
    Using.resource(Source.fromURL(url, "UTF-8"))(_.mkString.split("\n").toList)
  }

  behavior of "FaersLineParsers.demo"

  it should "parse a DEMO line from 2014Q3 and from 2024Q3 by header name" in {
    val early = fixture("2014Q3/DEMO.txt")
    FaersLineParsers.demo(early.head, "2014Q3")(early(1)) shouldBe Right(
      FaersDemo(
        primaryid = 100035243L,
        caseid = 10003524L,
        caseversion = 3,
        fda_dt = Some("20140709"),
        init_fda_dt = Some("20140312"),
        event_dt = None,
        age = Some(73.0),
        age_cod = Some("YR"),
        sex = Some("F"),
        occr_country = Some("US"),
        occp_cod = Some("CN"),
        quarter = "2014Q3"
      )
    )
    val late = fixture("2024Q3/DEMO.txt")
    FaersLineParsers.demo(late.head, "2024Q3")(late(1)) shouldBe Right(
      FaersDemo(
        100138392L,
        10013839L,
        2,
        Some("20240726"),
        Some("20140316"),
        None,
        Some(37.0),
        Some("YR"),
        Some("M"),
        Some("FI"),
        Some("HP"),
        "2024Q3"
      )
    )
  }

  it should "parse every line of both DEMO samples, long literature references included" in {
    Seq("2014Q3", "2024Q3").foreach { quarter =>
      val lines = fixture(s"$quarter/DEMO.txt")
      val results = lines.tail.map(FaersLineParsers.demo(lines.head, quarter))
      results should have length 7
      withClue(s"$quarter: ${results.collect { case Left(reason) => reason }}")(
        results.forall(_.isRight) shouldBe true
      )
    }
  }

  it should "keep a partial date as text" in {
    val lines = fixture("2014Q3/DEMO.txt")
    FaersLineParsers.demo(lines.head, "2014Q3")(lines(4)).map(_.event_dt) shouldBe Right(Some("2013"))
  }

  it should "give None for a non-numeric age and for an empty one" in {
    val parse = FaersLineParsers.demo(demoHeader, "2024Q1")
    parse(demoLine(age = "44")).map(_.age) shouldBe Right(Some(44.0))
    parse(demoLine(age = "7.5")).map(_.age) shouldBe Right(Some(7.5))
    parse(demoLine(age = "UNK")).map(_.age) shouldBe Right(None)
    parse(demoLine(age = "NaN")).map(_.age) shouldBe Right(None)
    parse(demoLine(age = "")).map(_.age) shouldBe Right(None)
  }

  it should "reject a non-numeric primaryid" in {
    FaersLineParsers.demo(demoHeader, "2024Q1")(demoLine(primaryid = "abc")) shouldBe
      Left("bad primaryid: abc")
  }

  it should "reject a caseversion that does not fit a whole number" in {
    val parse = FaersLineParsers.demo(demoHeader, "2024Q1")
    parse(demoLine(version = "1.5")) shouldBe Left("bad caseversion: 1.5")
    parse(demoLine(version = "99999999999")) shouldBe Left("bad caseversion: 99999999999")
    parse(demoLine(version = "")) shouldBe Left("missing caseversion")
  }

  behavior of "FaersLineParsers.drug"

  it should "parse a DRUG line from 2014Q3 and from 2024Q3" in {
    val early = fixture("2014Q3/DRUG.txt")
    FaersLineParsers.drug(early.head, "2014Q3")(early(1)) shouldBe
      Right(FaersDrug(100035243L, 10003524L, 1, "PS", "LETAIRIS", Some("AMBRISENTAN"), "2014Q3"))
    val late = fixture("2024Q3/DRUG.txt")
    FaersLineParsers.drug(late.head, "2024Q3")(late(1)) shouldBe
      Right(FaersDrug(100138392L, 10013839L, 1, "PS", "EMEND", Some("APREPITANT"), "2024Q3"))
  }

  it should "give None for an empty prod_ai" in {
    FaersLineParsers.drug(drugHeader, "2024Q1")(drugLine(ingredient = "")) shouldBe
      Right(FaersDrug(7001L, 77L, 2, "SS", "ASPIRIN", None, "2024Q1"))
  }

  it should "reject an empty drugname with reason missing drugname" in {
    FaersLineParsers.drug(drugHeader, "2024Q1")(drugLine(name = "")) shouldBe Left("missing drugname")
    FaersLineParsers.drug(drugHeader, "2024Q1")(drugLine(name = "  ")) shouldBe Left("missing drugname")
  }

  it should "reject a short line with the expected and found counts" in {
    val lines = fixture("2024Q3/DRUG.txt")
    FaersLineParsers.drug(lines.head, "2024Q3")(lines(4)) shouldBe Left("expected 20 fields, found 3")
  }

  it should "report only the field count for a short line, whatever its fields hold" in {
    FaersLineParsers.drug(drugHeader, "2024Q1")("abc$$") shouldBe Left("expected 20 fields, found 3")
  }

  it should "reject a line with too many fields" in {
    FaersLineParsers.drug(drugHeader, "2024Q1")(drugLine() + "$extra") shouldBe
      Left("expected 20 fields, found 21")
  }

  it should "reject a line that breaks two field rules once, with both reasons in field order" in {
    FaersLineParsers.drug(drugHeader, "2024Q1")(drugLine(primaryid = "abc", name = "")) shouldBe
      Left("bad primaryid: abc; missing drugname")
    FaersLineParsers.drug(drugHeader, "2024Q1")(drugLine(caseid = "", seq = "x", role = "")) shouldBe
      Left("missing caseid; bad drug_seq: x; missing role_cod")
  }

  it should "keep a double quote inside drugname" in {
    FaersLineParsers.drug(drugHeader, "2024Q1")(drugLine(name = "\"ASPIRIN 81")).map(_.drugname) shouldBe
      Right("\"ASPIRIN 81")
  }

  it should "keep braces, bars and commas inside drugname" in {
    FaersLineParsers.drug(drugHeader, "2024Q1")(drugLine(name = "{VITAMIN A|D, E}")).map(_.drugname) shouldBe
      Right("{VITAMIN A|D, E}")
  }

  it should "keep the letter case and inner spaces of a name as received" in {
    FaersLineParsers.drug(drugHeader, "2024Q1")(drugLine(name = "Vitamin  d3")).map(_.drugname) shouldBe
      Right("Vitamin  d3")
  }

  it should "keep spaces at the start and end of a name" in {
    FaersLineParsers.drug(drugHeader, "2024Q1")(drugLine(name = " ASPIRIN ")).map(_.drugname) shouldBe
      Right(" ASPIRIN ")
  }

  it should "parse the same row from a header in a different column order" in {
    val reordered = "drugname$prod_ai$role_cod$drug_seq$caseid$primaryid"
    FaersLineParsers.drug(reordered, "2024Q1")("ASPIRIN$$SS$2$77$7001") shouldBe
      Right(FaersDrug(7001L, 77L, 2, "SS", "ASPIRIN", None, "2024Q1"))
  }

  it should "read a header written in upper case or with spaces around the names" in {
    val shouting = " PRIMARYID $CASEID$Drug_Seq$ROLE_COD$DRUGNAME$PROD_AI"
    FaersLineParsers.drug(shouting, "2024Q1")("7001$77$2$SS$ASPIRIN$") shouldBe
      Right(FaersDrug(7001L, 77L, 2, "SS", "ASPIRIN", None, "2024Q1"))
  }

  it should "ignore a carriage return at the end of the header and of a line" in {
    FaersLineParsers.drug(drugHeader + "\r", "2024Q1")(drugLine() + "\r") shouldBe
      Right(FaersDrug(7001L, 77L, 2, "SS", "ASPIRIN", Some("ACETYLSALICYLIC ACID"), "2024Q1"))
  }

  it should "reject a blank line" in {
    FaersLineParsers.drug(drugHeader, "2024Q1")("") shouldBe Left("blank line")
    FaersLineParsers.drug(drugHeader, "2024Q1")("  \r") shouldBe Left("blank line")
  }

  it should "refuse every line when the header lacks a column it needs" in {
    val withoutIngredient = "primaryid$caseid$drug_seq$role_cod$drugname"
    FaersLineParsers.drug(withoutIngredient, "2024Q1")("7001$77$2$SS$ASPIRIN") shouldBe
      Left("header: missing column prod_ai")
    FaersLineParsers.missingColumns(withoutIngredient, FaersLineParsers.DrugColumns) shouldBe
      Right(Seq("prod_ai"))
    FaersLineParsers.missingColumns(drugHeader, FaersLineParsers.DrugColumns) shouldBe Right(Seq.empty)
  }

  behavior of "FaersLineParsers for REAC, OUTC and INDI"

  it should "parse a REAC line and reject one without a term" in {
    val lines = fixture("2024Q3/REAC.txt")
    val parse = FaersLineParsers.reac(lines.head, "2024Q3")
    parse(lines(1)) shouldBe Right(FaersReac(100138392L, 10013839L, "Drug interaction", "2024Q3"))
    FaersLineParsers.reac(reacHeader, "2024Q3")("1$2$$") shouldBe Left("missing pt")
  }

  it should "parse an OUTC line, also when the column is spelled outc_code" in {
    val lines = fixture("2014Q3/OUTC.txt")
    FaersLineParsers.outc(lines.head, "2014Q3")(lines(1)) shouldBe
      Right(FaersOutc(100035914L, 10003591L, "OT", "2014Q3"))
    FaersLineParsers.outc("primaryid$caseid$outc_code", "2014Q3")("5$6$DE") shouldBe
      Right(FaersOutc(5L, 6L, "DE", "2014Q3"))
    FaersLineParsers.outc(outcHeader, "2014Q3")("5$6$") shouldBe Left("missing outc_cod")
  }

  it should "parse an INDI line and reject a sequence that is not a number" in {
    val lines = fixture("2014Q3/INDI.txt")
    FaersLineParsers.indi(lines.head, "2014Q3")(lines(1)) shouldBe
      Right(FaersIndi(100035243L, 10003524L, 1, "Pulmonary hypertension", "2014Q3"))
    FaersLineParsers.indi(indiHeader, "2014Q3")("5$6$first$Asthma") shouldBe Left("bad indi_drug_seq: first")
  }

  it should "parse every line of the ten table samples except the one short line" in {
    val parsers: Seq[(String, (String, String) => String => Either[String, Product])] = Seq(
      "DEMO.txt" -> (FaersLineParsers.demo _),
      "DRUG.txt" -> (FaersLineParsers.drug _),
      "REAC.txt" -> (FaersLineParsers.reac _),
      "OUTC.txt" -> (FaersLineParsers.outc _),
      "INDI.txt" -> (FaersLineParsers.indi _)
    )
    val failures = for {
      quarter <- Seq("2014Q3", "2024Q3")
      (file, mk) <- parsers
      lines = fixture(s"$quarter/$file")
      (line, i) <- lines.tail.zipWithIndex
      reason <- mk(lines.head, quarter)(line).left.toOption
    } yield (s"$quarter/$file", i + 2, reason)
    failures shouldBe Seq(("2024Q3/DRUG.txt", 5, "expected 20 fields, found 3"))
  }

  behavior of "FaersLineParsers.deleted"

  it should "parse a case id, ignoring whitespace around it" in {
    val parse = FaersLineParsers.deleted("", "2024Q3")
    parse("10644750") shouldBe Right(FaersDeleted(10644750L, "2024Q3"))
    parse("5948555\t\r") shouldBe Right(FaersDeleted(5948555L, "2024Q3"))
  }

  it should "reject a line that is not a case id" in {
    val parse = FaersLineParsers.deleted("", "2024Q3")
    parse("12ab") shouldBe Left("bad caseid: 12ab")
    parse("1$2") shouldBe Left("expected 1 fields, found 2")
    parse(" ") shouldBe Left("blank line")
  }

  behavior of "FaersLineParsers field rules"

  it should "read a number with spaces around it" in {
    FaersLineParsers.wholeLong("caseid", " 42 ").toEither shouldBe Right(42L)
    FaersLineParsers.wholeInt("drug_seq", "7").toEither shouldBe Right(7)
    FaersLineParsers.number(" 73 ") shouldBe Some(73.0)
    FaersLineParsers.number("Infinity") shouldBe None
  }
}
