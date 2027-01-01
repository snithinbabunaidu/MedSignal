package medsignal.api.recalllist

import java.time.LocalDate

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import medsignal.api.{Database, Respond, RouteGroup}
import medsignal.api.impact.Answer
import medsignal.api.purchases.{SiteImpact, SiteRecall}
import medsignal.api.recall.{CaseEvent, CaseRules}
import medsignal.api.site.WatchRoutes
import org.http4s.{HttpRoutes, Status}
import org.http4s.dsl.io.*

/** `GET /api/recall-list?class=&q=&status=open|all&page=1&size=50`: every recall of `recall_notice`, newest
  * first and paged in the database, with what `SiteImpact` says about the site and the state of each case.
  */
object RecallListRoutes extends RouteGroup:

  val ClosedNotCompared = "Closed recalls are not compared with your records."

  private val Batch = 1000

  private def contains(text: String): String =
    "%" + text.toLowerCase.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"

  /** Recall number, product, firm, reason, or an NDC or lot the recall names. */
  private def search(q: String): Fragment =
    val like = contains(q)
    def holds(column: Fragment) = fr"LOWER(" ++ column ++ fr") LIKE $like ESCAPE '!'"
    val byNdc = RecallListRules.ndcForms(q).map(n => fr"OR code = $n OR product = $n").combineAll
    val inCodes = fr"recall_number IN (SELECT recall_number FROM recall_code WHERE" ++ holds(fr"found") ++
      fr"OR LOWER(code) = ${q.toLowerCase}" ++ byNdc ++ fr")"
    Fragments.or(
      holds(fr"recall_number"),
      holds(fr"product_text"),
      holds(fr"firm"),
      holds(fr"reason"),
      inCodes
    )

  private def filters(query: RecallQuery): List[Fragment] =
    List(
      Option.when(query.openOnly)(WatchRoutes.Open),
      query.classification.map(c => fr"classification = $c"),
      query.q.map(search)
    ).flatten

  private def where(conditions: List[Fragment]): Fragment =
    conditions
      .map(c => fr"(" ++ c ++ fr")")
      .reduceOption((a, b) => a ++ fr"AND" ++ b)
      .fold(Fragment.empty)(all => fr"WHERE" ++ all)

  private type Row =
    (String, String, String, Option[String], Option[String], Option[String], LocalDate, Option[String])

  /** Which of the site's recalls pass the filters. */
  private def kept(numbers: List[String], conditions: List[Fragment]): ConnectionIO[Set[String]] =
    numbers
      .grouped(Batch)
      .toList
      .flatTraverse(NonEmptyList.fromList(_).fold(List.empty[String].pure[ConnectionIO]) { some =>
        (fr"SELECT recall_number FROM recall_notice" ++
          where(Fragments.in(fr"recall_number", some) :: conditions)).query[String].to[List]
      })
      .map(_.toSet)

  /** `open` or `closed` for each of these recalls that has a case. */
  private def caseStates(numbers: List[String]): ConnectionIO[Map[String, String]] =
    Database.tablesExist("recall_case_event").flatMap { there =>
      NonEmptyList.fromList(numbers).filter(_ => there) match
        case None       => Map.empty[String, String].pure[ConnectionIO]
        case Some(some) =>
          (fr"SELECT recall_number, step FROM recall_case_event WHERE" ++
            Fragments.in(fr"recall_number", some) ++ fr"ORDER BY event_no")
            .query[(String, String)]
            .to[List]
            .map(_.groupMap(_._1)(r => CaseEvent(r._2, None, None, "", "")).map { (number, events) =>
              number -> (if CaseRules.closed(events) then "closed" else "open")
            })
    }

  private def item(row: Row, ours: Option[SiteRecall], state: String): RecallItem =
    val (number, cls, status, firm, product, reason, date, url) = row
    val closed = Set("completed", "terminated").contains(status.toLowerCase)
    val why = ours.fold(if closed then ClosedNotCompared else "")(_.why)
    RecallItem(number, cls, status, firm, product, reason, date, url, ours.map(_.answer), why, state)

  def list(query: RecallQuery, impact: ConnectionIO[List[SiteRecall]]): ConnectionIO[RecallPage] =
    val conditions = filters(query)
    for
      site <- impact
      passing <- kept(site.map(_.recallNumber), conditions)
      total <- (fr"SELECT COUNT(*) FROM recall_notice" ++ where(conditions)).query[Int].unique
      rows <- (fr"""SELECT recall_number, classification, status, firm, product_text, reason, report_date,
        source_url FROM recall_notice""" ++ where(conditions) ++ fr"""ORDER BY report_date DESC,
        CASE classification WHEN 'Class I' THEN 1 WHEN 'Class II' THEN 2 WHEN 'Class III' THEN 3 ELSE 4 END,
        recall_number LIMIT ${query.size} OFFSET ${query.offset}""").query[Row].to[List]
      states <- caseStates(rows.map(_._1))
    yield
      val byNumber = site.map(r => r.recallNumber -> r).toMap
      val mine = site.filter(r => passing(r.recallNumber))
      RecallPage(
        total,
        query.page,
        query.size,
        RecallCounts(
          mine.count(_.answer == Answer.Affected),
          mine.count(_.answer == Answer.CannotTell),
          total
        ),
        rows.map(r => item(r, byNumber.get(r._1), states.getOrElse(r._1, "none")))
      )

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = routes(xa, SiteImpact.open)

  def routes(xa: Transactor[IO], impact: ConnectionIO[List[SiteRecall]]): HttpRoutes[IO] =
    HttpRoutes.of[IO] { case request @ GET -> Root / "api" / "recall-list" =>
      RecallListRules.query(request.uri.query.params) match
        case Left(message) => Respond.error(Status.BadRequest, message)
        case Right(query)  =>
          Respond.published(xa, "recall_notice", "recall_code")(
            list(query, impact).map(Respond.json(Status.Ok, _))
          )
    }
