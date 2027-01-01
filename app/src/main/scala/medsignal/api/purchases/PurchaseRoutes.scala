package medsignal.api.purchases

import java.time.{Clock, LocalDate, LocalDateTime}

import cats.effect.IO
import cats.syntax.all.*
import doobie.{ConnectionIO, Transactor}
import doobie.implicits.*
import io.circe.Codec
import medsignal.api.{Respond, RouteGroup}
import medsignal.api.auth.Identity
import medsignal.api.impact.Answer
import medsignal.api.site.{LineError, UploadRefused, UploadRequest}
import org.http4s.{HttpRoutes, Response, Status}
import org.http4s.circe.CirceEntityDecoder.*
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** What a file would add, before anything is stored. `alreadyStored` lines are in the history already, and
  * `oldLines` are dated before `cutoff`, so they would raise no match.
  */
final case class PurchasePreview(
    ok: Boolean,
    fileName: String,
    mapping: List[Mapped],
    ignored: List[String],
    lines: Int,
    rows: List[PurchaseRow],
    errors: List[LineError],
    errorCount: Int,
    alreadyStored: Int,
    oldLines: Int,
    undatedLines: Int,
    cutoff: LocalDate
) derives Codec.AsObject

final case class Totals(affected: Int, cannot_tell: Int, no_match: Int) derives Codec.AsObject

/** One recall of the list, with at most `PurchaseRoutes.MaxItems` of its items. */
final case class ImpactRow(recall: SiteRecall, itemCount: Int, notBought: Boolean) derives Codec.AsObject

/** `totals` and `notBought` are counted after `class` and `q`, before `answer`; `total` is what the request
  * selected, of which `recalls` is one page.
  */
final case class ImpactPage(
    asOf: LocalDate,
    purchaseLines: Int,
    formularyLines: Int,
    cutoff: LocalDate,
    totals: Totals,
    notBought: Int,
    total: Int,
    offset: Int,
    limit: Int,
    recalls: List[ImpactRow]
) derives Codec.AsObject

/** What is known about one recall and this site. `found` is empty when the recall is open and nothing of the
  * site's records relates to it. `open` is false when it is closed or unknown, and then nothing was compared.
  * `unnamed` counts the purchase lines without a product name when the recall gives no NDC: nothing but the
  * lot could link them, so an empty `found` is then not an answer.
  */
final case class ImpactOne(
    asOf: LocalDate,
    recallNumber: String,
    open: Boolean,
    purchaseLines: Int,
    formularyLines: Int,
    unnamed: Long,
    found: Option[ImpactRow]
) derives Codec.AsObject

/** What the site bought, and the open recalls that concern it: `POST /api/purchases/preview`, `POST` and `GET
  * /api/purchases`, `GET /api/impact` and `GET /api/impact/{recall}`.
  */
object PurchaseRoutes extends RouteGroup:

  /** The longest file accepted, in characters. */
  val MaxLength: Int = 20 * 1000 * 1000
  val MaxItems: Int = 100
  val PreviewRows: Int = 10

  private val log = LoggerFactory.getLogger(getClass)

  val ensureTables: ConnectionIO[Unit] = PurchaseStore.ensureTables

  private def guarded(response: IO[Response[IO]]): IO[Response[IO]] =
    response.handleErrorWith { e =>
      IO(log.error("database error", e)) *> Respond.error(Status.InternalServerError, "internal error")
    }

  private def refusal(r: UploadRequest): Option[String] =
    if r.fileName.trim.isEmpty then Some("fileName must not be blank")
    else if r.csv.length > MaxLength then
      Some(s"the file is longer than $MaxLength characters: export a shorter period")
    else None

  private def preview(xa: Transactor[IO], request: UploadRequest, clock: Clock): IO[Response[IO]] =
    IO.blocking(PurchaseFile.read(request.csv, LocalDate.now(clock))).flatMap { file =>
      val cutoff = LocalDate.now(clock).minusMonths(PurchaseStore.months)
      PurchaseStore
        .existing(PurchaseStore.keyed(file.rows).map(_._1))
        .transact(xa)
        .flatMap { known =>
          Respond.json(
            Status.Ok,
            PurchasePreview(
              file.errorCount == 0,
              request.fileName.trim,
              file.mapping,
              file.ignored,
              file.rows.size + file.errorCount,
              file.rows.take(PreviewRows).toList,
              file.errors,
              file.errorCount,
              known.size,
              file.rows.count(_.purchasedOn.exists(_.isBefore(cutoff))),
              file.rows.count(_.purchasedOn.isEmpty),
              cutoff
            )
          )
        }
    }

  private def upload(xa: Transactor[IO], request: UploadRequest, clock: Clock): IO[Response[IO]] =
    IO.blocking(PurchaseFile.read(request.csv, LocalDate.now(clock))).flatMap { file =>
      if request.user.trim.isEmpty then Respond.error(Status.BadRequest, "user must not be blank")
      else if file.errorCount > 0 then
        Respond.json(
          Status.BadRequest,
          UploadRefused("the file was not loaded; the purchase history is unchanged", file.errors)
        )
      else
        PurchaseStore
          .store(
            file.rows,
            request.fileName.trim,
            request.user.trim,
            file.ignored,
            LocalDateTime.now(clock)
          )
          .transact(xa)
          .flatMap(Respond.json(Status.Created, _))
    }

  /** Letters and digits only, so that an NDC is found with or without its dashes. */
  private def squash(text: String): String = text.toLowerCase.filter(_.isLetterOrDigit)

  private def matches(recall: SiteRecall, q: String): Boolean =
    val words = q.toLowerCase
    val code = Some(squash(q)).filter(s => s.length >= 4 && s.exists(_.isDigit))
    val texts = List(Some(recall.recallNumber), recall.firm, recall.reason, recall.productText).flatten ++
      recall.items.flatMap(i => List(Some(i.label), i.lot, i.ndc, i.supplier).flatten)
    texts.exists(_.toLowerCase.contains(words)) ||
    code.exists(c => recall.items.flatMap(i => i.ndc.toList ++ i.lot).exists(squash(_).contains(c)))

  private def formularyLines: ConnectionIO[Int] =
    medsignal.api.Database.tablesExist("site_formulary").flatMap {
      case false => 0.pure[ConnectionIO]
      case true  => sql"SELECT COUNT(*) FROM site_formulary".query[Int].unique
    }

  private def row(c: Concern): ImpactRow =
    ImpactRow(c.recall.copy(items = c.recall.items.take(MaxItems)), c.recall.items.size, c.notBought)

  private def one(number: String, today: LocalDate): ConnectionIO[ImpactOne] =
    (
      sql"""SELECT COUNT(*) FROM recall_notice WHERE recall_number = $number
            AND LOWER(status) NOT IN ('completed', 'terminated')""".query[Long].unique,
      SiteImpact.concerns(today),
      PurchaseStore.summary(today),
      formularyLines,
      sql"""SELECT COUNT(*) FROM purchase WHERE (name IS NULL OR TRIM(name) = '') AND NOT EXISTS
            (SELECT 1 FROM recall_code WHERE recall_number = $number AND kind <> 'lot')""".query[Long].unique
    ).mapN { (open, all, summary, listed, unnamed) =>
      val found = all.find(_.recall.recallNumber == number).map(row)
      ImpactOne(today, number, open > 0, summary.lines, listed, unnamed, found)
    }

  private def page(params: Map[String, String], today: LocalDate): Either[String, ConnectionIO[ImpactPage]] =
    def number(name: String, default: Int, max: Int): Either[String, Int] =
      params.get(name).fold(Right(default)) { text =>
        text.toIntOption.filter(n => n >= 0 && n <= max).toRight(s"$name must be a number from 0 to $max")
      }
    val answer = params.get("answer").filter(_.nonEmpty)
    val cls = params.get("class").filter(_.nonEmpty)
    val q = params.get("q").map(_.trim).filter(_.nonEmpty)
    for
      limit <- number("limit", 50, 500)
      offset <- number("offset", 0, 1000000)
      wanted <- answer.fold(Right(None)) { a =>
        Answer.values
          .find(_.text == a)
          .map(Some(_))
          .toRight("answer must be affected, cannot_tell or no_match")
      }
    yield (SiteImpact.concerns(today), PurchaseStore.summary(today), formularyLines).mapN {
      (all, summary, listed) =>
        val kept = all.filter(c => cls.forall(_ == c.recall.classification) && q.forall(matches(c.recall, _)))
        def count(a: Answer) = kept.count(_.recall.answer == a)
        val selected = kept.filter(c => wanted.forall(_ == c.recall.answer))
        ImpactPage(
          today,
          summary.lines,
          listed,
          summary.cutoff,
          Totals(count(Answer.Affected), count(Answer.CannotTell), count(Answer.NoMatch)),
          kept.count(_.notBought),
          selected.size,
          offset,
          limit,
          selected.slice(offset, offset + limit).map(row)
        )
    }

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = routes(xa, Clock.systemUTC())

  def routes(xa: Transactor[IO], clock: Clock): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "purchases" =>
      guarded(
        PurchaseStore
          .summary(LocalDate.now(clock))
          .transact(xa)
          .flatMap(Respond.json(Status.Ok, _))
      )
    case request @ POST -> Root / "api" / "purchases" / "preview" => sent(request)(preview(xa, _, clock))
    case request @ POST -> Root / "api" / "purchases"             => sent(request)(upload(xa, _, clock))
    case request @ GET -> Root / "api" / "impact"                 =>
      page(request.params, LocalDate.now(clock)) match
        case Left(message) => Respond.error(Status.BadRequest, message)
        case Right(query)  =>
          Respond.published(xa, "recall_notice", "recall_code")(query.map(Respond.json(Status.Ok, _)))
    case GET -> Root / "api" / "impact" / number =>
      Respond.published(xa, "recall_notice", "recall_code")(
        one(number, LocalDate.now(clock)).map(Respond.json(Status.Ok, _))
      )
  }

  private def sent(request: org.http4s.Request[IO])(
      handle: UploadRequest => IO[Response[IO]]
  ): IO[Response[IO]] =
    request.attemptAs[UploadRequest].value.flatMap {
      case Left(_)     => Respond.error(Status.BadRequest, "body must be {user, fileName, csv}")
      case Right(body) =>
        val named = body.copy(user = Identity.name(request, body.user))
        refusal(named) match
          case Some(message) => Respond.error(Status.BadRequest, message)
          case None          => guarded(handle(named))
    }
