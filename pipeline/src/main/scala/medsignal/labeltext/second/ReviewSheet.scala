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
  * It also writes a shorter check: `review_short.csv` (every row the three sources do not agree on, and a
  * sample of 100 they do) and `assumed.csv` (the other agreed rows, not to be edited).
  *
  * `ReviewSheet import fresh_labels <filled.csv> <letter> [assumed.csv]` turns a filled sheet into checked
  * files under `<referenceDir>/fresh_labels_checked/` (a person, letter A or B) or `fresh_labels_ai_review/`,
  * which `SecondReaderEval` then scores. The filled short sheet needs `assumed.csv` with it.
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
            .map(m => (m.setId, m.version, m.loinc, m.term) -> (m.passage, m.negated))
          val fromModel = sections
            .flatMap(reader.read(_).accepted)
            .map(a => (a.setId, a.version, a.loinc, a.term) -> (a.passage, a.negated))
          val fromFiles =
            labels.flatMap(l =>
              l.reactions.map(r => (l.setId, l.version, r.loinc, r.term) -> ("", r.negated))
            )
          // the first passage found stands for the candidate, the rules' before the model's
          val pooled = (fromRules ++ fromModel ++ fromFiles).groupBy(_._1).map { case (key, rows) =>
            key -> rows.map(_._2._1).find(_.nonEmpty).getOrElse("")
          }
          val flags = Seq(fromRules, fromModel, fromFiles).map { source =>
            source.groupBy(_._1).map { case (key, rows) => key -> rows.forall(_._2._2) }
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
          val (agreed, differing) = candidates.partition { c =>
            val said = flags.map(_.get((c.setId, c.version, c.loinc, c.term)))
            said.forall(_.isDefined) && said.distinct.size == 1
          }
          val answered = agreed.map { c =>
            val negated = flags.head((c.setId, c.version, c.loinc, c.term))
            c.copy(reaction = "y", negated = if (negated) "y" else "n")
          }
          val (ask, trusted) = Review.shorter(differing, answered, 100)
          Files.write(out.resolve("review_short.csv"), Review.sheet(ask).getBytes(UTF_8))
          Files.write(out.resolve("assumed.csv"), Review.sheet(trusted).getBytes(UTF_8))
          println(s"review ${candidates.size} rows, ${sections.size} sections, ${labels.size} labels: $out")
          println(s"review short ${ask.size} rows, ${differing.size} differing, ${trusted.size} assumed")
        case "import" =>
          val files = args(2) +: args.toSeq.drop(4)
          val read = files.map(f => Review.answers(new String(Files.readAllBytes(Paths.get(f)), UTF_8)))
          val problems = read.flatMap(_.left.getOrElse(Nil))
          Either.cond(problems.isEmpty, read.flatMap(_.getOrElse(Nil)), problems) match {
            case Left(errors) =>
              errors.take(20).foreach(println)
              println(s"review ${errors.size} problems, nothing written")
            case Right(answers) =>
              // only a person's letter, A or B, makes a set "checked"
              val kind = if (Set("A", "B")(args(3))) "checked" else "ai_review"
              val out = Paths.get(Settings.referenceDir, s"${args(1)}_$kind")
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
