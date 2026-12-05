package medsignal.labeltext.dictionary

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths, StandardCopyOption}

import medsignal.clean.casedetail.CaseReaction
import medsignal.common.{Reject, SparkTestSession}
import org.apache.spark.sql.Dataset
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class DictionaryLoaderSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def reactions: Dataset[CaseReaction] = {
    val terms = Files.readAllLines(Paths.get(resource("L2/terms.txt")), UTF_8).toArray.map(_.toString)
    terms.zipWithIndex.map { case (t, i) => CaseReaction(i.toLong, t) }.toSeq.toDS()
  }

  private def installSynonyms(): Unit = {
    Files.createDirectories(DictionaryLoader.synonymPath.getParent)
    Files.copy(
      Paths.get(resource("L2/reaction_synonyms.csv")),
      DictionaryLoader.synonymPath,
      StandardCopyOption.REPLACE_EXISTING
    )
    ()
  }

  private lazy val loaded: (BuiltDictionary, Seq[Reject]) = {
    installSynonyms()
    DictionaryLoader.loadCounted(reactions, "run-1")
  }

  behavior of "DictionaryLoader"

  it should "reject a synonym with an unknown term" in {
    val unknown = loaded._2.filter(_.reason == DictionaryLoader.UnknownTerm)
    unknown should have length 1
    unknown.head.line shouldBe 5L
    unknown.head.raw shouldBe "trouble breathing,DYSPNEA"
    unknown.head.source shouldBe "reaction_synonyms"
    unknown.head.file shouldBe DictionaryLoader.synonymPath.toString
  }

  it should "reject blank and redundant synonym rows" in {
    loaded._2.map(r => (r.line, r.reason)).toSet shouldBe Set(
      (5L, DictionaryLoader.UnknownTerm),
      (6L, DictionaryLoader.Redundant),
      (7L, DictionaryLoader.BlankField)
    )
  }

  it should "build the dictionary from FAERS terms and the usable synonyms, without stop terms" in {
    val d = loaded._1.dictionary
    d.entries.map(_.term) should not contain "DRUG INEFFECTIVE"
    d.entries.find(_.key == Normalizer.key("low blood sugar")).map(_.term) shouldBe Some("HYPOGLYCAEMIA")
    d.entries.filter(_.source == ReactionDictionary.Synonym) should have length 4
    d.rulesVersion should startWith("d1-")
    d.rulesVersion shouldBe DictionaryLoader.rulesVersion()
  }

  it should "change the rules version when the synonym file changes" in {
    installSynonyms()
    val before = DictionaryLoader.rulesVersion()
    Files.write(
      DictionaryLoader.synonymPath,
      "feeling sick,NAUSEA\n".getBytes(UTF_8),
      java.nio.file.StandardOpenOption.APPEND
    )
    DictionaryLoader.rulesVersion() should not be before
    installSynonyms()
    DictionaryLoader.rulesVersion() shouldBe before
  }

  it should "read the stop list from the classpath" in {
    DictionaryLoader.stopTerms() should contain allOf (
      "DRUG INEFFECTIVE",
      "OFF LABEL USE",
      "NO ADVERSE EVENT"
    )
  }

  it should "stop when the synonym file is missing" in {
    installSynonyms()
    Files.delete(DictionaryLoader.synonymPath)
    an[IllegalStateException] should be thrownBy DictionaryLoader.rulesVersion()
    installSynonyms()
  }
}
