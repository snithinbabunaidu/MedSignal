package medsignal.api.insights

import java.sql.Timestamp

import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.{Columns, Database, SignalRow}
import medsignal.api.recalls.RecallsRoutes

/** The read-only aggregates behind the Insights page. Every number is counted in the serving database. */
object InsightsQueries:

  val Bands: Int = 10

  private def whenPublished[A](table: String)(query: ConnectionIO[A]): ConnectionIO[Option[A]] =
    Database.tablesExist(table).flatMap {
      case false => Option.empty[A].pure[ConnectionIO]
      case true  => query.map(Some(_))
    }

  /** Signals by labeled status and current triage status, with the flagged ones counted in each cell. */
  private val statusCells: ConnectionIO[List[(String, String, Long, Long, Long)]] =
    (fr"SELECT s.labeled_status," ++ Columns.currentStatus ++
      fr""", COUNT(*),
           COALESCE(SUM(CASE WHEN s.spike_flag THEN 1 ELSE 0 END), 0),
           COALESCE(SUM(CASE WHEN s.indication_flag THEN 1 ELSE 0 END), 0)
           FROM signal s""" ++ Columns.latestTriage ++
      fr"GROUP BY s.labeled_status," ++ Columns.currentStatus)
      .query[(String, String, Long, Long, Long)]
      .to[List]

  private val drugCounts: ConnectionIO[(Long, Long)] =
    sql"SELECT COUNT(*), COUNT(DISTINCT drug_class) FROM drug".query[(Long, Long)].unique

  private val signalCounts: ConnectionIO[(Long, Long)] =
    sql"SELECT COUNT(DISTINCT rxcui), COUNT(DISTINCT term) FROM signal".query[(Long, Long)].unique

  private val openRecalls: ConnectionIO[List[RecallClassCount]] =
    (fr"SELECT r.classification, COUNT(*) FROM recall r WHERE r.on_formulary = TRUE AND LOWER(r.status) NOT IN (" ++
      Fragment.const(RecallsRoutes.Closed.map(c => s"'$c'").mkString(", ")) ++
      fr") GROUP BY r.classification ORDER BY r.classification")
      .query[RecallClassCount]
      .to[List]

  private val recalls: ConnectionIO[Option[(Long, List[RecallClassCount])]] =
    whenPublished("recall")((sql"SELECT COUNT(*) FROM recall".query[Long].unique, openRecalls).tupled)

  private val exposure: ConnectionIO[Option[ExposureCoverage]] =
    whenPublished("signal_exposure")(
      sql"""SELECT COUNT(*), COUNT(reports_per_100k_claims), MIN(data_year), MAX(data_year)
            FROM signal_exposure""".query[ExposureCoverage].unique
    )

  private val trials: ConnectionIO[Option[TrialCoverage]] =
    whenPublished("trial_evidence")(
      (
        sql"SELECT COUNT(*), COUNT(DISTINCT rxcui) FROM trial_evidence".query[(Long, Long)].unique,
        sql"""SELECT COUNT(*) FROM signal s
              JOIN trial_evidence t ON t.rxcui = s.rxcui AND t.term = s.term""".query[Long].unique
      ).mapN { case ((pairs, drugs), matched) => TrialCoverage(pairs, drugs, matched) }
    )

  private val publishedAt: ConnectionIO[Option[String]] =
    whenPublished("publish_state")(
      sql"SELECT MAX(published_at) FROM publish_state".query[Option[Timestamp]].unique
    ).map(_.flatten.map(Columns.text))

  private def totals(pairs: List[(String, Long)]): List[StatusCount] =
    pairs.groupMapReduce(_._1)(_._2)(_ + _).toList.map(StatusCount.apply).sortBy(c => (-c.signals, c.status))

  val overview: ConnectionIO[Overview] =
    (statusCells, drugCounts, signalCounts, recalls, exposure, trials, publishedAt).mapN {
      case (cells, (drugs, classes), (drugsWithSignals, reactions), recall, rates, evidence, published) =>
        Overview(
          drugs = drugs,
          drugClasses = classes,
          drugsWithSignals = drugsWithSignals,
          signals = cells.map(_._3).sum,
          reactions = reactions,
          spikeFlagged = cells.map(_._4).sum,
          indicationFlagged = cells.map(_._5).sum,
          labeled = totals(cells.map(c => (c._1, c._3))),
          triage = totals(cells.map(c => (c._2, c._3))),
          recallsPublished = recall.map(_._1),
          openRecalls = recall.toList.flatMap(_._2),
          exposure = rates,
          trials = evidence,
          publishedAt = published
        )
    }

  /** Every drug class, the one with the most signals first. A class without a signal is listed with 0. */
  val classes: ConnectionIO[List[ClassInsight]] =
    (fr"""SELECT d.drug_class, COUNT(DISTINCT d.rxcui), COUNT(s.rxcui),
               COALESCE(SUM(CASE WHEN s.labeled_status = 'unlabeled' THEN 1 ELSE 0 END), 0),
               COALESCE(SUM(CASE WHEN""" ++ Columns.currentStatus ++ fr"""IN ('open', 'reopened') THEN 1 ELSE 0 END), 0),
               COALESCE(SUM(CASE WHEN s.spike_flag THEN 1 ELSE 0 END), 0)
          FROM drug d LEFT JOIN signal s ON s.rxcui = d.rxcui""" ++ Columns.latestTriage ++
      fr"GROUP BY d.drug_class ORDER BY 3 DESC, 1")
      .query[ClassInsight]
      .to[List]

  /** The drugs with the most signals. */
  def drugs(limit: Int): ConnectionIO[List[DrugInsight]] =
    sql"""SELECT d.rxcui, d.name, d.drug_class, COUNT(*),
                 COALESCE(SUM(CASE WHEN s.labeled_status = 'unlabeled' THEN 1 ELSE 0 END), 0), MAX(s.score)
          FROM signal s JOIN drug d ON d.rxcui = s.rxcui
          GROUP BY d.rxcui, d.name, d.drug_class ORDER BY 4 DESC, d.name, d.rxcui LIMIT $limit"""
      .query[DrugInsight]
      .to[List]

  /** The reaction terms that are a signal for the most drugs. */
  def reactions(limit: Int): ConnectionIO[List[ReactionInsight]] =
    (fr"SELECT s.term, COUNT(*), COALESCE(SUM(s.a), 0) FROM signal s" ++ Columns.notes ++
      fr"WHERE tc.category IS NULL AND f.rxcui IS NULL GROUP BY s.term ORDER BY 2 DESC, 3 DESC, s.term LIMIT $limit")
      .query[ReactionInsight]
      .to[List]

  /** Signals by the quarter they were first flagged in, oldest first. */
  val firstFlagged: ConnectionIO[List[QuarterSignals]] =
    sql"""SELECT first_flagged_quarter, COUNT(*) FROM signal WHERE first_flagged_quarter IS NOT NULL
          GROUP BY first_flagged_quarter ORDER BY first_flagged_quarter"""
      .query[QuarterSignals]
      .to[List]

  /** The cases behind the signals by quarter, oldest first. */
  val quarters: ConnectionIO[List[QuarterCases]] =
    sql"""SELECT quarter, COALESCE(SUM(cases), 0), COALESCE(SUM(serious_cases), 0),
                 COALESCE(SUM(death_cases), 0)
          FROM adverse_event_stat GROUP BY quarter ORDER BY quarter"""
      .query[QuarterCases]
      .to[List]

  /** The signals that grew most over the last four quarters, among those with at least `minCases` cases. */
  def growing(minCases: Long, limit: Int): ConnectionIO[List[SignalRow]] =
    (fr"SELECT" ++ Columns.signal ++ fr"," ++ Columns.currentStatus ++ fr"," ++ Columns.noteColumns ++ fr", d.name, d.drug_class" ++
      fr"FROM signal s JOIN drug d ON d.rxcui = s.rxcui" ++ Columns.latestTriage ++ Columns.notes ++
      fr"WHERE s.a >= $minCases AND s.growth4q IS NOT NULL AND tc.category IS NULL AND f.rxcui IS NULL" ++
      fr"ORDER BY s.growth4q DESC, s.score DESC NULLS LAST, s.rxcui, s.term LIMIT $limit")
      .query[(Columns.SignalColumns, String, Option[String])]
      .map((s, name, drugClass) => SignalRow(Columns.toSignal(s), name, drugClass))
      .to[List]

  /** Signals in ten bands of the share of serious reports; a band without a signal is listed with 0. */
  val seriousness: ConnectionIO[List[SeriousBand]] =
    sql"""SELECT CAST(FLOOR(serious_share * 10) AS INT), COUNT(*) FROM signal
          WHERE serious_share IS NOT NULL GROUP BY 1"""
      .query[(Int, Long)]
      .to[List]
      .map(bands)

  /** Ten bands from counts by tenth; a share of exactly 1 belongs to the last band. */
  def bands(counted: List[(Int, Long)]): List[SeriousBand] =
    val byBand = counted.groupMapReduce((tenth, _) => tenth.max(0).min(Bands - 1))(_._2)(_ + _)
    List.tabulate(Bands)(i => SeriousBand(i * 10, (i + 1) * 10, byBand.getOrElse(i, 0L)))
