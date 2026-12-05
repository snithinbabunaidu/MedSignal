package medsignal.labeltext.labeled

import java.nio.file.{Files, Path, Paths, StandardCopyOption}

import medsignal.clean.casedetail.CaseReaction
import medsignal.clean.labels.LabelVersion
import medsignal.common.{Delta, Tables}
import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.raw.labels.LabelSection
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{Dataset, Encoders, SparkSession}

/** The L5 fixtures, written into a suite's data folder. */
object L5Fixture {

  def sections(resource: String => String)(implicit spark: SparkSession): Dataset[LabelSection] = {
    import spark.implicits._
    spark.read
      .schema(Encoders.product[LabelSection].schema)
      .json(resource("L5/label_section.jsonl"))
      .as[LabelSection]
  }

  def versions(resource: String => String)(implicit spark: SparkSession): Dataset[LabelVersion] = {
    import spark.implicits._
    spark.read
      .schema(Encoders.product[LabelVersion].schema)
      .json(resource("L5/label_version.jsonl"))
      .as[LabelVersion]
  }

  def reactions(resource: String => String)(implicit spark: SparkSession): Dataset[CaseReaction] = {
    import spark.implicits._
    spark.read
      .schema(Encoders.product[CaseReaction].schema)
      .json(resource("L5/case_reaction.jsonl"))
      .as[CaseReaction]
  }

  def signal(rxcui: String, term: String): Signal =
    Signal(
      rxcui,
      term,
      5L,
      10L,
      100L,
      10000L,
      3.0,
      9.0,
      3.5,
      1.5,
      7.0,
      0.2,
      0.1,
      1.0,
      Some("2024Q1"),
      false,
      false,
      Signal.NoLabel,
      None,
      None,
      None,
      Seq.empty,
      Signal.Open
    )

  val signals: Seq[Signal] = Seq(
    signal("6809", "DIARRHOEA"),
    signal("6809", "PANCREATITIS"),
    signal("6809", "KETOACIDOSIS"),
    signal("6809", "RASH"),
    signal("1373458", "KETOACIDOSIS"),
    signal("593411", "NAUSEA"),
    signal("999", "NAUSEA")
  )

  def installSynonyms(resource: String => String): Path = {
    Files.createDirectories(DictionaryLoader.synonymPath.getParent)
    Files.copy(
      Paths.get(resource("L5/reaction_synonyms.csv")),
      DictionaryLoader.synonymPath,
      StandardCopyOption.REPLACE_EXISTING
    )
  }

  /** Every input of the two stages. */
  def seed(resource: String => String)(implicit spark: SparkSession): Unit = {
    import spark.implicits._
    Delta.overwrite(sections(resource), Tables.raw("label_section"))
    Delta.overwrite(versions(resource), Tables.clean("label_version"))
    Delta.overwrite(reactions(resource), Tables.clean("case_reaction"))
    Delta.overwrite(signals.toDS(), Tables.results("Signal"))
    installSynonyms(resource)
    ()
  }
}
