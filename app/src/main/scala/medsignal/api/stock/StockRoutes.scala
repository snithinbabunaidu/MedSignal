package medsignal.api.stock

import java.sql.Timestamp
import java.time.{Clock, LocalDateTime}
import java.util.UUID

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import io.circe.Codec
import medsignal.api.{Database, Respond, RouteGroup}
import org.http4s.{HttpRoutes, Status}
import org.http4s.circe.CirceEntityDecoder.*
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** A file sent by the browser. */
final case class UploadRequest(user: String, fileName: String, csv: String) derives Codec.AsObject

/** One accepted file. `unmatched` counts formulary lines whose name is not a drug MedSignal knows. */
final case class SiteUpload(
    uploadId: String,
    kind: String,
    fileName: String,
    user: String,
    uploadedAt: String,
    rows: Int,
    unmatched: Int
) derives Codec.AsObject

/** The lists in use. */
final case class SiteSummary(stock: Option[SiteUpload], formulary: Option[SiteUpload]) derives Codec.AsObject

final case class UploadRefused(error: String, lines: List[LineError]) derives Codec.AsObject

/** A site's own stock list and formulary: `POST /api/site/stock` and `/api/site/formulary` replace the list
  * of that kind, `GET` returns it, and `GET /api/site` says which files are in use. These tables belong to
  * the app; the publish job does not touch them. One installation serves one site.
  */
object StockRoutes extends RouteGroup:

  val Stock = "stock"
  val Formulary = "formulary"

  /** The longest file accepted, in characters. */
  val MaxLength: Int = 5 * 1000 * 1000

  private val log = LoggerFactory.getLogger(getClass)

  val ensureTables: ConnectionIO[Unit] =
    List(
      sql"""CREATE TABLE IF NOT EXISTS site_upload (
              upload_id VARCHAR PRIMARY KEY, kind VARCHAR NOT NULL, file_name VARCHAR NOT NULL,
              user_name VARCHAR NOT NULL, uploaded_at TIMESTAMP NOT NULL, row_count INT NOT NULL,
              unmatched INT NOT NULL)""",
      sql"""CREATE TABLE IF NOT EXISTS site_stock (
              line_no INT NOT NULL, ndc VARCHAR NOT NULL, description VARCHAR, lot VARCHAR, expiry DATE,
              quantity DECIMAL(18, 3), location VARCHAR)""",
      sql"CREATE INDEX IF NOT EXISTS site_stock_ndc ON site_stock(ndc)",
      sql"""CREATE TABLE IF NOT EXISTS site_formulary (
              line_no INT NOT NULL, name VARCHAR, ndc VARCHAR, rxcui VARCHAR)"""
    ).traverse_(_.update.run)

  private def latest(kind: String): ConnectionIO[Option[SiteUpload]] =
    sql"""SELECT upload_id, kind, file_name, user_name, uploaded_at, row_count, unmatched
          FROM site_upload WHERE kind = $kind ORDER BY uploaded_at DESC LIMIT 1"""
      .query[(String, String, String, String, Timestamp, Int, Int)]
      .map((id, k, file, user, at, rows, unmatched) =>
        SiteUpload(id, k, file, user, at.toLocalDateTime.toString, rows, unmatched)
      )
      .option

  private def record(upload: SiteUpload, at: Timestamp): ConnectionIO[Int] =
    sql"""INSERT INTO site_upload (upload_id, kind, file_name, user_name, uploaded_at, row_count, unmatched)
          VALUES (${upload.uploadId}, ${upload.kind}, ${upload.fileName}, ${upload.user}, $at,
                  ${upload.rows}, ${upload.unmatched})""".update.run

  private def replaceStock(rows: Vector[StockRow]): ConnectionIO[Int] =
    sql"DELETE FROM site_stock".update.run *>
      Update[StockRow](
        "INSERT INTO site_stock (line_no, ndc, description, lot, expiry, quantity, location) " +
          "VALUES (?, ?, ?, ?, ?, ?, ?)"
      ).updateMany(rows).as(0)

  /** The rxcui of each drug name, lower case, when the drug table has been published. */
  private val drugNames: ConnectionIO[Map[String, String]] =
    Database.tablesExist("drug").flatMap {
      case false => Map.empty[String, String].pure[ConnectionIO]
      case true  => sql"SELECT LOWER(name), rxcui FROM drug".query[(String, String)].to[List].map(_.toMap)
    }

  /** Fills `rxcui` from the name and replaces the formulary; returns the number of named lines left without.
    */
  private def replaceFormulary(rows: Vector[FormularyRow]): ConnectionIO[Int] =
    drugNames.flatMap { names =>
      val filled =
        rows.map(r => r.copy(rxcui = r.rxcui.orElse(r.name.flatMap(n => names.get(n.toLowerCase)))))
      sql"DELETE FROM site_formulary".update.run *>
        Update[FormularyRow]("INSERT INTO site_formulary (line_no, name, ndc, rxcui) VALUES (?, ?, ?, ?)")
          .updateMany(filled)
          .as(filled.count(r => r.name.isDefined && r.rxcui.isEmpty))
    }

  /** Why a request is refused before its file is read. */
  def refusal(r: UploadRequest): Option[String] =
    if r.user.trim.isEmpty then Some("user must not be blank")
    else if r.fileName.trim.isEmpty then Some("fileName must not be blank")
    else if r.csv.length > MaxLength then Some(s"the file is longer than $MaxLength characters")
    else None

  /** The rows and the record of the upload go in one transaction, so a failure keeps the previous list. */
  private def store(kind: String, request: UploadRequest, rows: Int, clock: Clock)(
      replace: ConnectionIO[Int]
  ): ConnectionIO[SiteUpload] =
    val at = Timestamp.valueOf(LocalDateTime.now(clock))
    for
      unmatched <- replace
      upload = SiteUpload(
        UUID.randomUUID().toString,
        kind,
        request.fileName.trim,
        request.user.trim,
        at.toLocalDateTime.toString,
        rows,
        unmatched
      )
      _ <- record(upload, at)
    yield upload

  private def upload(xa: Transactor[IO], kind: String, request: UploadRequest, clock: Clock) =
    val parsed: Either[List[LineError], (Int, ConnectionIO[Int])] =
      if kind == Stock then SiteLists.stock(request.csv).map(r => (r.size, replaceStock(r)))
      else SiteLists.formulary(request.csv).map(r => (r.size, replaceFormulary(r)))
    parsed match
      case Left(errors) =>
        Respond.json(
          Status.BadRequest,
          UploadRefused("the file was not loaded; the list in use is unchanged", errors)
        )
      case Right((rows, replace)) =>
        guarded(
          store(kind, request, rows, clock)(replace).transact(xa).flatMap(Respond.json(Status.Created, _))
        )

  private def guarded(response: IO[org.http4s.Response[IO]]) =
    response.handleErrorWith { e =>
      IO(log.error("database error", e)) *> Respond.error(Status.InternalServerError, "internal error")
    }

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = routes(xa, Clock.systemUTC())

  def routes(xa: Transactor[IO], clock: Clock): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case GET -> Root / "api" / "site" =>
      guarded(
        (latest(Stock), latest(Formulary))
          .mapN(SiteSummary.apply)
          .transact(xa)
          .flatMap(Respond.json(Status.Ok, _))
      )
    case GET -> Root / "api" / "site" / Stock =>
      guarded(
        sql"""SELECT line_no, ndc, description, lot, expiry, quantity, location FROM site_stock
              ORDER BY line_no""".query[StockRow].to[List].transact(xa).flatMap(Respond.json(Status.Ok, _))
      )
    case GET -> Root / "api" / "site" / Formulary =>
      guarded(
        sql"SELECT line_no, name, ndc, rxcui FROM site_formulary ORDER BY line_no"
          .query[FormularyRow]
          .to[List]
          .transact(xa)
          .flatMap(Respond.json(Status.Ok, _))
      )
    case request @ POST -> Root / "api" / "site" / kind if kind == Stock || kind == Formulary =>
      request.attemptAs[UploadRequest].value.flatMap {
        case Left(_)     => Respond.error(Status.BadRequest, "body must be {user, fileName, csv}")
        case Right(body) =>
          refusal(body) match
            case Some(message) => Respond.error(Status.BadRequest, message)
            case None          => upload(xa, kind, body, clock)
      }
  }
