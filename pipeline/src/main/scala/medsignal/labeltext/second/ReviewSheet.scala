package medsignal.labeltext.second

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

import medsignal.clean.casedetail.CaseReaction
import medsignal.common.{Delta, Settings, SparkSessions, Tables}
import medsignal.labeltext.dictionary.DictionaryLoader
import medsignal.labeltext.eval.CheckedSet
import medsignal.labeltext.labeled.LabelExtractor
import medsignal.labeltext.matcher.Trie
import org.apache.spark.sql.SparkSession

/** The material for a person to check a set of labels (task L2).
  *
  * `ReviewSheet make fresh_labels` writes `<dataDir>/review/fresh_labels/`: one `review.csv` pooling the
  * candidates of the checked files, the rules and the second reader's cached answers, and the section texts.
  * It sends nothing to any model and stops if an answer is not cached.
  *
  * `ReviewSheet import fresh_labels <filled.csv> <letter>` turns a filled sheet into checked files under
  * `<referenceDir>/fresh_labels_checked/`, which `SecondReaderEval` then scores.
  */
object ReviewSheet {

  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal review sheet")
    import spark.implicits._
    try {
      val (checked, rejects, _) = CheckedSet.read(s"${Settings.referenceDir}/${args(1)}")
      val labels = checked.collect().toSeq
      require(labels.nonEmpty && rejects.isEmpty, s"${args(1)}: ${labels.size} labels")
      args(0) match {
        case "make" =>
          val sections = SecondReaderEval.sections(labels)
          val (dictionary, _) =
            DictionaryLoader.load(Delta.read[CaseReaction](Tables.clean("case_reaction")), "review")
          val trie = Trie.build(dictionary.entries)
          val reader = new SecondReader(
            ReaderModel.Sonnet,
            "low",
            () => throw new IllegalStateException("the review sheet sends nothing"),
            new ResponseCache(SecondReaderEval.dir),
            new SpendLedger(SecondReaderEval.dir, 0.0),
            trie
          )
          require(sections.forall(reader.isCached), "run SecondReaderEval on this set first")
          val drugs = sections
            .map(s => (s.setId, s.version) -> s.activeIngredients.mkString(" + ").toLowerCase)
            .toMap
          val fromRules = sections
            .flatMap(LabelExtractor.mentionsOf(_, trie))
            .map(m => (m.setId, m.version, m.loinc, m.term) -> m.passage)
          val fromModel = sections
            .flatMap(reader.read(_).accepted)
            .map(a => (a.setId, a.version, a.loinc, a.term) -> a.passage)
          val fromFiles =
            labels.flatMap(l => l.reactions.map(r => (l.setId, l.version, r.loinc, r.term) -> ""))
          // the first passage found stands for the candidate, the rules' before the model's
          val pooled = (fromRules ++ fromModel ++ fromFiles).groupBy(_._1).map { case (key, rows) =>
            key -> rows.map(_._2).find(_.nonEmpty).getOrElse("")
          }
          val candidates = pooled.toSeq.map { case ((setId, version, loinc, term), passage) =>
            Candidate(setId, version, loinc, drugs((setId, version)), term, passage)
          }
          val out = Paths.get(Settings.dataDir, "review", args(1))
          Files.createDirectories(out.resolve("sections"))
          sections.foreach { s =>
            Files.write(
              out
                .resolve("sections")
                .resolve(s"${drugs((s.setId, s.version))}_${s.setId.take(8)}_${s.loinc}.txt"),
              s.text.getBytes(UTF_8)
            )
          }
          Files.write(out.resolve("review.csv"), Review.sheet(candidates).getBytes(UTF_8))
          println(s"review ${candidates.size} rows, ${sections.size} sections, ${labels.size} labels: $out")
        case "import" =>
          Review.answers(new String(Files.readAllBytes(Paths.get(args(2))), UTF_8)) match {
            case Left(errors) =>
              errors.take(20).foreach(println)
              println(s"review ${errors.size} problems, nothing written")
            case Right(answers) =>
              val out = Paths.get(Settings.referenceDir, s"${args(1)}_checked")
              Files.createDirectories(out)
              val sections = labels.map(l => (l.setId, l.version) -> l.sectionsAnnotated).toMap
              Review.checkedFiles(answers, sections, args(3)).foreach { case (name, body) =>
                Files.write(out.resolve(name), body.getBytes(UTF_8))
              }
              println(s"review ${answers.size} rows read, ${sections.size} files written to $out")
          }
        case other => throw new IllegalArgumentException(s"make or import, not $other")
      }
    } finally spark.stop()
  }
}
