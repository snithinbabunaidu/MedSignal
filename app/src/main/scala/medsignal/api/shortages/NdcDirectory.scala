package medsignal.api.shortages

import java.sql.Timestamp
import java.time.{Clock, LocalDate, LocalDateTime}

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import io.circe.parser.{decode, parse}
import io.circe.syntax.*
import medsignal.api.AppConfig
import org.slf4j.LoggerFactory

/** What is known about one NDC. `Unreachable` means it could not be asked, not that it does not exist. */
enum Lookup:
  case Found(listing: Listing)
  case Unknown
  case Unreachable

/** The products of one ingredient and form. `complete` is false when openFDA could not be asked or gave only
  * part of them: then the list can be short.
  */
final case class Family(listings: List[Listing], complete: Boolean, fetchedAt: Option[String])

/** The FDA's NDC directory with a cache in front: tables `ndc_product` and `ndc_search`. Without an `openFda`
  * it answers from the cache only.
  */
final class NdcDirectory(
    openFda: Option[OpenFda],
    clock: Clock = Clock.systemUTC(),
    lookupTimeout: FiniteDuration = 3.seconds,
    searchTimeout: FiniteDuration = 10.seconds
):

  import NdcDirectory.*

  private val Path = "/drug/ndc.json"

  private def now: LocalDateTime = LocalDateTime.now(clock)

  private def store(row: Row): ConnectionIO[Int] =
    sql"DELETE FROM ndc_product WHERE ndc9 = ${row.ndc9}".update.run *>
      Update[Row](Insert).run(row)

  private def cached(xa: Transactor[IO], ndc9: String): IO[Option[Row]] =
    (Select ++ fr"WHERE ndc9 = $ndc9").query[Row].option.transact(xa).handleError(_ => None)

  /** The records of an answer; 404 is openFDA's way of saying "none". */
  private def records(reply: Reply): IO[(List[Listing], Int)] =
    if reply.status == 404 then IO.pure((Nil, 0))
    else if reply.status != 200 then IO.raiseError(new RuntimeException(s"openFDA answered ${reply.status}"))
    else
      IO.fromEither(parse(reply.body)).flatMap { json =>
        val c = json.hcursor
        IO.fromEither(c.get[List[io.circe.Json]]("results")).map { found =>
          val total = c.downField("meta").downField("results").get[Int]("total").getOrElse(found.size)
          (found.flatMap(Ndc.listing), total)
        }
      }

  /** The one record that is this product: by a package of the same 11 digits, else the only one. */
  private def pick(found: List[Listing], ndc9: String, ndc11: Option[String]): Option[Listing] =
    val same = found.filter(_.ndc9 == ndc9)
    ndc11
      .flatMap(n => same.find(_.packages.contains(n)))
      .orElse(same match
        case List(only) => Some(only)
        case _          => None)

  private def fetch(xa: Transactor[IO], ndc9: String, ndc11: Option[String], client: OpenFda): IO[Lookup] =
    val search = Ndc.writtenForms(ndc9).map(f => s"\"$f\"").mkString("product_ndc:(", " ", ")")
    client.get(Path, List("search" -> search, "limit" -> "10")).flatMap(records).flatMap { (found, _) =>
      val listing = pick(found, ndc9, ndc11)
      val at = Timestamp.valueOf(now)
      store(listing.fold(Row.unknown(ndc9, at))(Row.of(_, at)))
        .transact(xa)
        .attempt
        .as(
          listing.fold(Lookup.Unknown)(Lookup.Found(_))
        )
    }

  /** From the cache when it is fresh, else from openFDA within the time limit. Never fails. */
  def lookup(xa: Transactor[IO], ndc9: String, ndc11: Option[String] = None): IO[Lookup] =
    cached(xa, ndc9).flatMap { row =>
      val age = row.map(r => r.fetchedAt.toLocalDateTime)
      val fresh =
        row.exists(r => age.exists(_.isAfter(now.minusDays(if r.found then RefreshDays else UnknownDays))))
      val old = row.map(r => r.listing.fold(Lookup.Unknown)(Lookup.Found(_)))
      (openFda, fresh) match
        case (_, true)         => IO.pure(old.getOrElse(Lookup.Unreachable))
        case (None, _)         => IO.pure(old.getOrElse(Lookup.Unreachable))
        case (Some(client), _) =>
          fetch(xa, ndc9, ndc11, client)
            .timeout(lookupTimeout)
            .handleErrorWith(e =>
              IO(log.warn(s"NDC lookup failed: ${e.getMessage}")).as(old.getOrElse(Lookup.Unreachable))
            )
    }

  private def held(ingredientKey: String, form: Option[String]): ConnectionIO[List[Row]] =
    (Select ++ fr"WHERE found AND ingredient_key = $ingredientKey" ++
      form.fold(Fragment.empty)(f => fr"AND dosage_form = $f")).query[Row].to[List]

  /** Every record that names the ingredient, up to `MaxPages` pages. */
  private def pages(client: OpenFda, search: String, page: Int): IO[(List[Listing], Boolean)] =
    client
      .get(Path, List("search" -> search, "limit" -> PageSize.toString, "skip" -> (page * PageSize).toString))
      .flatMap(records)
      .flatMap { (found, total) =>
        val more = (page + 1) * PageSize < total
        if !more then IO.pure((found, true))
        else if page + 1 >= MaxPages then IO.pure((found, false))
        else pages(client, search, page + 1).map((rest, all) => (found ++ rest, all))
      }

  /** Products whose ingredients are exactly `names` (or, with `loose`, one ingredient that starts with the
    * one name, so that its salts are found), in `form` when one is given. From openFDA when the last complete
    * search is old, else from the cache. Never fails.
    */
  def family(
      xa: Transactor[IO],
      names: List[String],
      form: Option[String],
      loose: Boolean = false
  ): IO[Family] =
    val wanted = Ndc.key(names)
    val asked = s"$wanted|${form.getOrElse("")}|$loose"
    def fits(l: Listing): Boolean =
      form.forall(l.dosageForm.contains) && (l.ingredientKey == wanted ||
        (loose && l.ingredients.size == 1 && l.ingredientKey.startsWith(wanted + " ")))
    val fromCache: ConnectionIO[List[Listing]] =
      if !loose then held(wanted, form).map(_.flatMap(_.listing))
      else
        (Select ++ fr"WHERE found AND (ingredient_key = $wanted OR ingredient_key LIKE ${wanted + " %"})")
          .query[Row]
          .to[List]
          .map(_.flatMap(_.listing).filter(fits))
    val lastSearch =
      sql"SELECT fetched_at FROM ndc_search WHERE search_key = $asked".query[Timestamp].option

    def answer(complete: Boolean, at: Option[Timestamp]): IO[Family] =
      fromCache.transact(xa).handleError(_ => Nil).map { found =>
        Family(found.sortBy(_.ndc9), complete, at.map(_.toLocalDateTime.toString))
      }

    def search(client: OpenFda): IO[Family] =
      val terms = names.map(n => s"active_ingredients.name:\"${n.replace("\"", " ")}\"") ++
        form.map(f => s"dosage_form:\"${f.replace("\"", " ")}\"")
      pages(client, terms.mkString(" AND "), 0).flatMap { (found, all) =>
        val at = Timestamp.valueOf(now)
        val own = found.filter(fits).distinctBy(_.ndc9)
        // products that left the directory are dropped, but only when the whole answer is in hand
        val forget =
          if !all then 0.pure[ConnectionIO]
          else
            fromCache.flatMap(
              _.filterNot(l => own.exists(_.ndc9 == l.ndc9))
                .traverse(l => sql"DELETE FROM ndc_product WHERE ndc9 = ${l.ndc9}".update.run)
                .map(_.sum)
            )
        val mark =
          if !all then 0.pure[ConnectionIO]
          else
            sql"DELETE FROM ndc_search WHERE search_key = $asked".update.run *>
              sql"INSERT INTO ndc_search (search_key, fetched_at) VALUES ($asked, $at)".update.run
        (forget *> own.traverse_(l => store(Row.of(l, at))) *> mark)
          .transact(xa)
          .attempt
          .flatMap {
            case Right(_) => answer(all, Some(at))
            // the cache could not be written: the answer is still good
            case Left(_) => IO.pure(Family(own.sortBy(_.ndc9), all, Some(at.toLocalDateTime.toString)))
          }
      }

    lastSearch.transact(xa).handleError(_ => None).flatMap { at =>
      val fresh = at.exists(_.toLocalDateTime.isAfter(now.minusDays(SearchDays)))
      openFda match
        case Some(client) if !fresh =>
          search(client)
            .timeout(searchTimeout)
            .handleErrorWith(e => IO(log.warn(s"NDC search failed: ${e.getMessage}")) *> answer(false, at))
        case _ => answer(at.isDefined, at)
    }

object NdcDirectory:

  private val log = LoggerFactory.getLogger(getClass)

  val RefreshDays = 90L
  val UnknownDays = 7L
  val SearchDays = 7L
  val PageSize = 1000
  val MaxPages = 5

  /** The directory the app uses: it may reach openFDA only when jobs are enabled. */
  lazy val default: NdcDirectory =
    new NdcDirectory(Option.when(AppConfig.load().jobs)(OpenFda.live()))

  val ensureTables: ConnectionIO[Unit] =
    List(
      sql"""CREATE TABLE IF NOT EXISTS ndc_product (
              ndc9 VARCHAR PRIMARY KEY, found BOOLEAN NOT NULL, product_ndc VARCHAR, brand_name VARCHAR,
              generic_name VARCHAR, labeler VARCHAR, ingredient_key VARCHAR, ingredients VARCHAR,
              dosage_form VARCHAR, routes VARCHAR, packages VARCHAR, finished BOOLEAN NOT NULL,
              ends_on DATE, fetched_at TIMESTAMP NOT NULL)""",
      sql"CREATE INDEX IF NOT EXISTS ndc_product_ingredient ON ndc_product(ingredient_key)",
      sql"""CREATE TABLE IF NOT EXISTS ndc_search (
              search_key VARCHAR PRIMARY KEY, fetched_at TIMESTAMP NOT NULL)"""
    ).traverse_(_.update.run)

  private val Columns =
    "ndc9, found, product_ndc, brand_name, generic_name, labeler, ingredient_key, ingredients, dosage_form, " +
      "routes, packages, finished, ends_on, fetched_at"

  private val Select = Fragment.const(s"SELECT $Columns FROM ndc_product")

  private val Insert = s"INSERT INTO ndc_product ($Columns) VALUES (${List.fill(14)("?").mkString(", ")})"

  private final case class Row(
      ndc9: String,
      found: Boolean,
      productNdc: Option[String],
      brandName: Option[String],
      genericName: Option[String],
      labeler: Option[String],
      ingredientKey: Option[String],
      ingredients: Option[String],
      dosageForm: Option[String],
      routes: Option[String],
      packages: Option[String],
      finished: Boolean,
      endsOn: Option[LocalDate],
      fetchedAt: Timestamp
  ):
    def listing: Option[Listing] =
      Option.when(found)(
        Listing(
          ndc9,
          productNdc.getOrElse(Ndc.dashed(ndc9)),
          brandName,
          genericName,
          labeler,
          ingredients.flatMap(decode[List[Ingredient]](_).toOption).getOrElse(Nil),
          dosageForm,
          routes.toList.flatMap(_.split("; ")),
          packages.toList.flatMap(_.split(" ")),
          finished,
          endsOn
        )
      )

  private object Row:
    def unknown(ndc9: String, at: Timestamp): Row =
      Row(ndc9, false, None, None, None, None, None, None, None, None, None, false, None, at)

    def of(l: Listing, at: Timestamp): Row =
      Row(
        l.ndc9,
        true,
        Some(l.productNdc),
        l.brandName,
        l.genericName,
        l.labeler,
        Option(l.ingredientKey).filter(_.nonEmpty),
        Some(l.ingredients.asJson.noSpaces),
        l.dosageForm,
        Option(l.routes.mkString("; ")).filter(_.nonEmpty),
        Option(l.packages.mkString(" ")).filter(_.nonEmpty),
        l.finished,
        l.endsOn,
        at
      )
