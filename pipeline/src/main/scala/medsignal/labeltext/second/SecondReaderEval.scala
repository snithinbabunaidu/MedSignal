package medsignal.labeltext.second

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}

import medsignal.clean.casedetail.CaseReaction
import medsignal.clean.labels.LabelVersion
import medsignal.common.{Delta, Settings, SparkSessions, Tables}
import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.labeltext.eval.{CheckedLabel, CheckedSet, Counts, ExtractionScoreStage, Item}
import medsignal.labeltext.matcher.Trie
import medsignal.labeltext.sentences.Sentences
import medsignal.raw.labels.LabelSection
import org.apache.spark.sql.SparkSession

/** Scores the second reader and the rules on the same checked labels:
  *
  * `sbt "pipeline/runMain medsignal.labeltext.second.SecondReaderEval <haiku|sonnet> <checked_labels|fresh_labels> [effort] [--dry-run]"`
  *
  * A dry run sends nothing and prints what the requests not yet cached could cost at most.
  */
object SecondReaderEval {

  def dir: Path =
    Paths.get(Settings.string("medsignal.secondreader.dir", s"${Settings.dataDir}/second_reader"))

  def budgetUsd: Double = Settings.double("medsignal.secondreader.budgetUsd", 0.0)

  /** The annotated sections of the checked labels, selected as the rule-based reader selects them. */
  def sections(labels: Seq[CheckedLabel])(implicit spark: SparkSession): Seq[LabelSection] = {
    import spark.implicits._
    val annotated = labels
      .flatMap(l => l.sectionsAnnotated.map(c => (l.setId, l.version, c)))
      .toDF("setId", "version", "loinc")
    val rows = Delta
      .read[LabelSection](Tables.raw("label_section"))
      .join(annotated, Seq("setId", "version", "loinc"), "left_semi")
      .as[LabelSection]
    val (selected, _) =
      Sentences.select(rows, Delta.read[LabelVersion](Tables.clean("label_version")), "second")
    selected.collect().toSeq.sortBy(s => (s.setId, s.version, s.loinc))
  }

  def items(accepted: Seq[Accepted]): Set[Item] =
    accepted.map(a => Item(a.setId, a.version, a.loinc, a.term, a.negated)).toSet

  def main(args: Array[String]): Unit = {
    val words = args.toSeq.filterNot(_.startsWith("--"))
    val dryRun = args.contains("--dry-run")
    val model = words.headOption
      .flatMap(ReaderModel.byName)
      .getOrElse(throw new IllegalArgumentException("first argument: haiku or sonnet"))
    val set =
      words.lift(1).getOrElse(throw new IllegalArgumentException("second argument: the checked folder"))
    val effort = words.lift(2).getOrElse("low")

    implicit val spark: SparkSession = SparkSessions.create("medsignal second reader")
    import spark.implicits._
    try {
      val (checked, rejects, checksum) = CheckedSet.read(s"${Settings.referenceDir}/$set")
      val labels = checked.collect().toSeq
      require(labels.nonEmpty && rejects.isEmpty, s"$set: ${labels.size} labels, ${rejects.size} rejected")
      val todo = sections(labels)
      val (dictionary, _) =
        DictionaryLoader.load(Delta.read[CaseReaction](Tables.clean("case_reaction")), "second")
      val ledger = new SpendLedger(dir, budgetUsd)
      val reader = new SecondReader(
        model,
        effort,
        () => new AnthropicModelClient,
        new ResponseCache(dir),
        ledger,
        Trie.build(dictionary.entries)
      )
      val pending = todo.filterNot(reader.isCached)
      println(
        f"$set $checksum: ${labels.size} labels, ${todo.size} sections, ${pending.size} not cached, " +
          f"at most $$${pending.map(reader.worstCost).sum}%.2f; spent $$${ledger.spent}%.2f of $$${ledger.limitUsd}%.2f"
      )
      if (!dryRun) {
        val readings = todo.zipWithIndex.map { case (s, i) =>
          val r = reader.read(s)
          println(
            s"${i + 1}/${todo.size} ${s.setId} ${s.loinc}: ${r.accepted.size} accepted of ${r.claims}" +
              r.failure.fold("")(why => s", FAILED $why")
          )
          s -> r
        }
        val reference = ExtractionScoreStage.checkedItems(labels)
        val rules = ExtractionScoreStage.extractedItems(labels, "second")
        val found = items(readings.flatMap(_._2.accepted))
        val result = Comparison.of(reference, rules, found)
        val report = render(set, checksum, model, effort, readings.map(_._2), result)
        println(report)
        val out = dir.resolve("scores")
        Files.createDirectories(out)
        Files.write(
          out.resolve(s"${set}_${model.id}_p${Prompt.Version}-$effort.txt"),
          report.getBytes(UTF_8)
        )
        println(f"spent $$${ledger.spent}%.2f of $$${ledger.limitUsd}%.2f")
      }
    } finally spark.stop()
  }

  private def line(name: String, c: Counts): String =
    f"$name%-9s tp ${c.truePositives} fp ${c.falsePositives} fn ${c.falseNegatives} " +
      f"precision ${100 * c.precision}%.2f recall ${100 * c.recall}%.2f " +
      f"negation ${c.negatedCorrect}/${c.negatedChecked}"

  private def render(
      set: String,
      checksum: String,
      model: ReaderModel,
      effort: String,
      readings: Seq[SectionReading],
      r: Comparison
  ): String = {
    val failed = readings.flatMap(_.failure)
    Seq(
      s"$set $checksum, ${model.id}, effort $effort, prompt ${Prompt.Version}",
      line("rules", r.rules),
      line("model", r.model),
      line("combined", r.combined),
      f"rules missed ${r.rulesMissed}, model recovers ${r.recovered} (${100 * r.recoveredShare}%.2f%%)",
      f"model adds ${r.additions}, correct ${r.additionsCorrect} (${100 * r.additionPrecision}%.2f%%)",
      s"claims ${readings.map(_.claims).sum}, quote not in label ${readings.map(_.unsupported.size).sum}, " +
        s"no FAERS term ${readings.map(_.unknownNames.size).sum}",
      s"sections failed ${failed.size} ${failed.groupBy(identity).view.mapValues(_.size).toMap.mkString(", ")}",
      f"cost of these answers $$${readings.map(_.costUsd).sum}%.4f"
    ).mkString("\n")
  }
}
