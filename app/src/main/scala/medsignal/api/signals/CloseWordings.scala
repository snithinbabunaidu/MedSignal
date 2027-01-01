package medsignal.api.signals

import java.nio.charset.StandardCharsets.UTF_8

import scala.util.Using

import cats.data.NonEmptyList
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.{Database, Signal, SignalRow}
import medsignal.api.home.HomeRules

/** What a label names that is close to a reaction the rules did not find there, for example an anaphylactic
  * reaction for a reported anaphylactic shock. It is a note beside the signal: it changes no status, no count
  * and no order.
  *
  * The groups are a list made by hand, `close_wordings.csv`, because shared words mislead: myocardial
  * depression is not depression. A reaction in no group gets no note. No pharmacist has checked the list.
  */
object CloseWordings:

  /** For each term, the others of its group in the order of the file. */
  type Groups = Map[String, List[String]]

  /** Reads `group,term` lines after a header. Fails on a malformed line, a term given twice and a group of
    * one.
    */
  def parse(text: String): Either[String, Groups] =
    val lines = text.linesIterator.drop(1).filter(_.nonEmpty).toList
    for
      rows <- lines.traverse(line =>
        line.split(",", -1).map(_.trim) match
          case Array(group, term) if group.nonEmpty && term.nonEmpty && term == term.toUpperCase =>
            Right(group -> term)
          case _ => Left(s"not a group and a term in capitals: $line")
      )
      twice = rows.map(_._2).diff(rows.map(_._2).distinct)
      _ <- Either.cond(twice.isEmpty, (), s"given twice: ${twice.mkString(", ")}")
      groups = rows.groupMap(_._1)(_._2)
      alone = groups.collect { case (group, List(_)) => group }
      _ <- Either.cond(alone.isEmpty, (), s"groups of one term: ${alone.mkString(", ")}")
    yield groups.values.flatMap(terms => terms.map(t => t -> terms.filterNot(_ == t))).toMap

  val groups: Groups =
    val text = Using.resource(getClass.getResourceAsStream("/close_wordings.csv"))(in =>
      new String(in.readAllBytes(), UTF_8)
    )
    parse(text).fold(problem => throw new IllegalStateException(s"close_wordings.csv: $problem"), identity)

  private type Label = (String, Int)

  /** The terms each label states, among `terms`. A reaction the label only denies is not one. */
  private def stated(
      drugs: NonEmptyList[String],
      terms: NonEmptyList[String]
  ): ConnectionIO[Map[Label, Set[String]]] =
    (fr"SELECT DISTINCT set_id, version, term FROM labeled_reaction WHERE negated = FALSE AND" ++
      Fragments.in(fr"rxcui", drugs) ++ fr"AND" ++ Fragments.in(fr"term", terms))
      .query[(String, Int, String)]
      .to[List]
      .map(_.groupMap((set, version, _) => (set, version))(_._3).view.mapValues(_.toSet).toMap)

  /** The signals with `closeOnLabel` filled in for those not found on the label they were compared with. */
  def note(signals: List[Signal]): ConnectionIO[List[Signal]] =
    val asked = signals.filter(s => s.labeledStatus == "unlabeled" && groups.contains(s.term))
    val terms = asked.flatMap(s => groups(s.term)).distinct
    (asked.map(_.rxcui).distinct.toNel, terms.toNel).tupled match
      case None                    => signals.pure[ConnectionIO]
      case Some((drugs, possible)) =>
        Database.tablesExist("labeled_reaction").flatMap {
          case false => signals.pure[ConnectionIO]
          case true  =>
            stated(drugs, possible).map { onLabel =>
              signals.map { s =>
                val named = (s.decidingSetId, s.decidingVersion).tupled
                  .filter(_ => s.labeledStatus == "unlabeled")
                  .flatMap(onLabel.get)
                  .getOrElse(Set.empty)
                s.copy(closeOnLabel = groups.getOrElse(s.term, Nil).filter(named).map(HomeRules.inSentence))
              }
            }
        }

  def noteRows(rows: List[SignalRow]): ConnectionIO[List[SignalRow]] =
    note(rows.map(_.signal)).map(_.zip(rows).map((signal, row) => row.copy(signal = signal)))
