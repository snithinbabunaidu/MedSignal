package medsignal.raw.trials

import java.nio.file.Files

import medsignal.common.SparkTestSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class TrialJsonReaderSpec extends AnyFlatSpec with Matchers with SparkTestSession {

  private val formulary = Seq("40575" -> "zileuton", "88249" -> "montelukast")
  private lazy val load = TrialJsonReader.read(resource("I9/raw"), formulary, testContext())
  private lazy val rows = load.rows.collect().toSeq

  behavior of "TrialJsonReader"

  it should "give one row per trial, arm and term with the arm title as intervention" in {
    rows
      .filter(r => r.nctId == "NCT00493974" && r.term == "Dyspnea")
      .map(r => (r.intervention, r.affected, r.atRisk))
      .toSet shouldBe Set(("Zileuton", 9L, 60L), ("Placebo", 6L, 59L))
  }

  it should "give rows for serious and other events, with serious true and false" in {
    rows.filter(_.nctId == "NCT00493974").map(r => (r.term, r.serious)).toSet shouldBe Set(
      ("Allergic Reaction( to amiodarone)", true),
      ("COPD Exacerbation", true),
      ("Dyspnea", false),
      ("COPD worsening", false)
    )
  }

  it should "carry the rxcui of the ingredient the arm title names" in {
    rows.filter(_.intervention.startsWith("Zileuton")).map(_.rxcui).distinct shouldBe Seq(Some("40575"))
  }

  it should "give a placebo arm rxcui None" in {
    rows.filter(_.intervention == "Placebo").map(_.rxcui).distinct shouldBe Seq(None)
  }

  it should "give None when the named ingredient's query did not return the trial" in {
    rows.filter(_.nctId == "NCT02348203").map(_.rxcui).distinct shouldBe Seq(None)
  }

  it should "reject a stat without numAtRisk and one with an unknown groupId" in {
    val rejects = load.rejects.collect()
    rejects.map(_.reason).toSet shouldBe Set("missing numAtRisk", "unknown groupId")
    rejects.map(r => (r.source, r.file, r.line)).distinct shouldBe Array(("trials", "88249/page-1.json", 0L))
    rejects.foreach(_.raw should include("\"nctId\":\"NCT02348203\""))
  }

  it should "load a trial found under two ingredients once" in {
    rows.count(_.nctId == "NCT00493974") shouldBe 8
  }

  it should "account for every stat" in {
    load.counts shouldBe TrialCounts(30L, 28L, 2L, 4L, 1L, 0L)
  }

  it should "take the smallest rxcui, as a number, for an arm of several ingredients" in {
    val dir = Files.createTempDirectory("i9")
    val page =
      """{"studies":[{"protocolSection":{"identificationModule":{"nctId":"N1"}},"resultsSection":{"adverseEventsModule":{
        |"eventGroups":[{"id":"EG000","title":"Alfa + BETA 5 mg"}],
        |"otherEvents":[{"term":"Rash","stats":[{"groupId":"EG000","numAffected":1,"numAtRisk":2}]}]}}}]}""".stripMargin
    Seq("9", "10", "11").foreach { folder =>
      Files.createDirectories(dir.resolve(folder))
      Files.writeString(dir.resolve(folder).resolve("page-1.json"), if (folder == "11") "{ broken" else page)
    }
    // two names of the same length, so the rxcui decides
    val several =
      TrialJsonReader.read(dir.toString, Seq("10" -> "alfa", "9" -> "beta", "11" -> "gamma"), testContext())
    several.rows.collect().toSeq shouldBe Seq(
      TrialAdverseEvent("N1", "Alfa + BETA 5 mg", Some("9"), "Rash", false, 1L, 2L)
    )
    several.rejects.collect().map(r => (r.file, r.reason)) shouldBe Array(
      ("11/page-1.json", "unparseable page")
    )
    several.counts shouldBe TrialCounts(2L, 1L, 1L, 1L, 0L, 1L)
    // a drug that has left the formulary
    TrialJsonReader
      .read(dir.toString, Seq("10" -> "alfa"), testContext())
      .rows
      .collect()
      .map(_.rxcui) shouldBe
      Array(Some("10"))
  }

  // the drug whose name is inside the other's, and the other: both are in the formulary
  private val citalopram = "2556" -> "citalopram"
  private val escitalopram = "321988" -> "escitalopram"
  private val omeprazole = "7646" -> "omeprazole"
  private val esomeprazole = "283742" -> "esomeprazole"
  private val ofloxacin = "7623" -> "ofloxacin"
  private val levofloxacin = "82122" -> "levofloxacin"
  private val pairs = Seq((citalopram, escitalopram), (omeprazole, esomeprazole), (ofloxacin, levofloxacin))

  behavior of "TrialJsonReader.matching"

  it should "give an escitalopram arm to escitalopram and not to citalopram" in {
    TrialJsonReader.matching("Escitalopram 10 mg", Seq(citalopram, escitalopram)) shouldBe Seq("321988")
    TrialJsonReader.matching("Citalopram 20 mg", Seq(citalopram, escitalopram)) shouldBe Seq("2556")
  }

  it should "give an esomeprazole arm to esomeprazole and not to omeprazole" in {
    TrialJsonReader.matching("Esomeprazole 40 mg bid", Seq(omeprazole, esomeprazole)) shouldBe Seq("283742")
    TrialJsonReader.matching("Omeprazole (20 mg)", Seq(omeprazole, esomeprazole)) shouldBe Seq("7646")
  }

  it should "give a levofloxacin arm to levofloxacin and not to ofloxacin" in {
    TrialJsonReader.matching("Levofloxacin/Placebo", Seq(ofloxacin, levofloxacin)) shouldBe Seq("82122")
    TrialJsonReader.matching("Ofloxacin 0.3% ear drops", Seq(ofloxacin, levofloxacin)) shouldBe Seq("7623")
  }

  it should "name no ingredient when only the shorter name's query returned the trial" in {
    pairs.foreach { case (short, long) =>
      TrialJsonReader.matching(s"${long._2.capitalize} 10 mg", Seq(short)) shouldBe empty
    }
  }

  it should "put the longest name first when an arm names several ingredients" in {
    val names = Seq("1" -> "insulin", "20" -> "insulin glargine", "3" -> "metformin")
    TrialJsonReader.matching("Insulin Glargine + Metformin", names) shouldBe Seq("20", "3", "1")
  }

  it should "accept a name next to a digit or punctuation, but not inside a word" in {
    TrialJsonReader.namesWhole("citalopram20mg", "citalopram") shouldBe true
    TrialJsonReader.namesWhole("placebo,citalopram", "citalopram") shouldBe true
    TrialJsonReader.namesWhole("escitalopram, then citalopram", "citalopram") shouldBe true
    TrialJsonReader.namesWhole("escitalopram", "citalopram") shouldBe false
    TrialJsonReader.namesWhole("citalopramine", "citalopram") shouldBe false
  }

  it should "load the arms of the three pairs under the right drug" in {
    val dir = Files.createTempDirectory("i9")
    def study(nctId: String, arms: Seq[String]): String = {
      val groups = arms.zipWithIndex.map { case (title, i) => s"""{"id":"EG00$i","title":"$title"}""" }
      val stats = arms.indices.map(i => s"""{"groupId":"EG00$i","numAffected":1,"numAtRisk":9}""")
      s"""{"protocolSection":{"identificationModule":{"nctId":"$nctId"}},"resultsSection":{"adverseEventsModule":{
         |"eventGroups":[${groups.mkString(",")}],
         |"otherEvents":[{"term":"Nausea","stats":[${stats.mkString(",")}]}]}}}""".stripMargin
    }
    // each trial is returned by the query of both drugs of its pair, as the registry's search does
    pairs.zipWithIndex.foreach { case ((short, long), i) =>
      val arms = Seq(s"${long._2.capitalize} 10 mg", s"${short._2.capitalize} 20 mg", "Placebo")
      val page = s"""{"studies":[${study(s"N$i", arms)}]}"""
      Seq(short._1, long._1).foreach { folder =>
        Files.createDirectories(dir.resolve(folder))
        Files.writeString(dir.resolve(folder).resolve("page-1.json"), page)
      }
    }
    val formulary = pairs.flatMap { case (short, long) => Seq(short, long) }
    val loaded = TrialJsonReader.read(dir.toString, formulary, testContext())
    loaded.rows.collect().map(r => r.intervention -> r.rxcui).toSet shouldBe Set(
      "Escitalopram 10 mg" -> Some("321988"),
      "Citalopram 20 mg" -> Some("2556"),
      "Esomeprazole 10 mg" -> Some("283742"),
      "Omeprazole 20 mg" -> Some("7646"),
      "Levofloxacin 10 mg" -> Some("82122"),
      "Ofloxacin 20 mg" -> Some("7623"),
      "Placebo" -> None
    )
    loaded.counts.armsOfSeveralIngredients shouldBe 0L
  }
}
