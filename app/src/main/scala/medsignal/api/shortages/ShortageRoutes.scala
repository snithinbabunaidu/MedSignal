package medsignal.api.shortages

import java.sql.Timestamp
import java.time.{Clock, LocalDate, LocalDateTime}

import cats.data.NonEmptyList
import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import io.circe.Codec
import medsignal.api.{Database, Respond, RouteGroup}
import medsignal.api.site.{Notice, NoticeCode, Watch, WatchRoutes}
import org.http4s.{HttpRoutes, Response, Status}
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** One line of the shortage list. `onFormulary` is how it was found on the site's formulary, in words. */
final case class ShortageItem(
    genericName: String,
    company: Option[String],
    presentation: Option[String],
    ndc: Option[String],
    status: String,
    statusText: String,
    availability: Option[String],
    reason: Option[String],
    dosageForm: Option[String],
    relatedInfo: Option[String],
    firstPosted: Option[LocalDate],
    updated: Option[LocalDate],
    discontinued: Option[LocalDate],
    firstSeen: String,
    onFormulary: Option[String],
    sourceUrl: Option[String]
) derives Codec.AsObject

/** `loaded` is false until the list has been loaded once; `stale` when the newest load is over two days old.
  */
final case class ShortageList(
    loaded: Boolean,
    asOf: Option[String],
    sourceUpdated: Option[String],
    stale: Boolean,
    formularyLines: Int,
    total: Int,
    leftOut: Int,
    items: List[ShortageItem]
) derives Codec.AsObject

/** `GET /api/shortages` and `GET /api/alternatives`. */
object ShortageRoutes extends RouteGroup:

  val MaxListed = 200

  /** A formulary's own shortages are all wanted, so far more are sent. */
  val MaxOnFormulary = 2000

  /** The most products of one recall that are looked up, and the most groups one answer gives. */
  private val MaxSources = 12
  private val MaxGroups = 8

  private val StaleAfterHours = 48L

  private val log = LoggerFactory.getLogger(getClass)

  val ensureTables: ConnectionIO[Unit] = ShortageJob.ensureTables *> NdcDirectory.ensureTables

  private def statusText(status: String): String = status match
    case ShortageFeed.Current       => "In shortage"
    case ShortageFeed.Discontinuing => "Being discontinued"
    case ShortageFeed.Resolved      => "Resolved"
    case other                      => other

  private final case class Row(
      genericName: String,
      company: Option[String],
      presentation: Option[String],
      ndc: Option[String],
      ndc9: Option[String],
      status: String,
      availability: Option[String],
      reason: Option[String],
      dosageForm: Option[String],
      relatedInfo: Option[String],
      initialDate: Option[LocalDate],
      updateDate: Option[LocalDate],
      discontinuedDate: Option[LocalDate],
      firstSeenAt: Timestamp
  )

  private val Rows =
    fr"""SELECT generic_name, company, presentation, ndc, ndc9, status, availability, reason, dosage_form,
           related_info, initial_date, update_date, discontinued_date, first_seen_at FROM shortage"""

  private val lastLoad: ConnectionIO[Option[(Timestamp, Option[String])]] =
    Database.tablesExist("shortage", "shortage_load").flatMap {
      case false => Option.empty[(Timestamp, Option[String])].pure[ConnectionIO]
      case true  =>
        sql"SELECT loaded_at, source_updated FROM shortage_load ORDER BY loaded_at DESC LIMIT 1"
          .query[(Timestamp, Option[String])]
          .option
    }

  private val formulary: ConnectionIO[List[(Option[String], Option[String])]] =
    Database.tablesExist("site_formulary").flatMap {
      case false => List.empty[(Option[String], Option[String])].pure[ConnectionIO]
      case true  => sql"SELECT name, ndc FROM site_formulary".query[(Option[String], Option[String])].to[List]
    }

  /** Why a shortage line concerns the formulary: by NDC product, else by name as whole words. */
  private def onFormulary(lines: List[(Option[String], Option[String])]): Row => Option[String] =
    val products = lines.flatMap(_._2).filter(_.length >= 9).map(_.take(9)).toSet
    val names = lines.flatMap(_._1).map(_.trim).filter(_.length >= 3).distinct.map(n => n -> Ndc.words(n))
    row =>
      if row.ndc9.exists(products) then Some("This NDC product is on your formulary")
      else
        names
          .find((_, pattern) => pattern.matcher(row.genericName).find())
          .map((name, _) => s"Your formulary has \"$name\"")

  private def item(row: Row, why: Option[String]): ShortageItem =
    ShortageItem(
      row.genericName,
      row.company,
      row.presentation,
      row.ndc,
      row.status,
      statusText(row.status),
      row.availability,
      row.reason,
      row.dosageForm,
      row.relatedInfo,
      row.initialDate,
      row.updateDate,
      row.discontinuedDate,
      row.firstSeenAt.toLocalDateTime.toString,
      why,
      row.ndc.map(n => OpenFda.url("/drug/shortages.json", List("search" -> s"package_ndc:\"$n\"")))
    )

  /** Current shortages, and with `discontinued` the discontinuations too; formulary ones first. */
  def list(
      q: String,
      onlyFormulary: Boolean,
      discontinued: Boolean,
      clock: Clock
  ): ConnectionIO[ShortageList] =
    (lastLoad, formulary).tupled.flatMap { (load, lines) =>
      load match
        case None =>
          ShortageList(false, None, None, false, lines.size, 0, 0, Nil).pure[ConnectionIO]
        case Some((at, updated)) =>
          val wanted =
            if discontinued then fr"status IN (${ShortageFeed.Current}, ${ShortageFeed.Discontinuing})"
            else fr"status = ${ShortageFeed.Current}"
          (Rows ++ fr"WHERE is_current AND" ++ wanted).query[Row].to[List].map { rows =>
            val why = onFormulary(lines)
            val words = q.trim.toLowerCase.split("\\s+").toList.filter(_.nonEmpty)
            val found = rows
              .filter { r =>
                val text = List(Some(r.genericName), r.company, r.presentation, r.ndc).flatten
                  .mkString(" ")
                  .toLowerCase
                words.forall(text.contains)
              }
              .map(r => r -> why(r))
              .filter((_, reason) => !onlyFormulary || reason.isDefined)
              .sortBy((r, reason) =>
                (reason.isEmpty, r.genericName.toLowerCase, r.company.getOrElse(""), r.presentation)
              )
            val most = if onlyFormulary then MaxOnFormulary else MaxListed
            ShortageList(
              true,
              Some(at.toLocalDateTime.toString),
              updated,
              at.toLocalDateTime.isBefore(LocalDateTime.now(clock).minusHours(StaleAfterHours)),
              lines.size,
              found.size,
              math.max(0, found.size - most),
              found.take(most).map(item)
            )
          }
    }

  /** The current shortage or discontinuation of each of these products. */
  private def shortageMarks(ndc9s: List[String]): ConnectionIO[Map[String, ShortageMark]] =
    NonEmptyList.fromList(ndc9s.distinct) match
      case None       => Map.empty[String, ShortageMark].pure[ConnectionIO]
      case Some(some) =>
        (fr"SELECT ndc9, status, availability FROM shortage WHERE is_current AND status <>" ++
          fr"${ShortageFeed.Resolved} AND" ++ Fragments.in(fr"ndc9", some))
          .query[(String, String, Option[String])]
          .to[List]
          .map(
            _.groupBy(_._1).map { (ndc9, own) =>
              val worst = own.minBy((_, status, _) => status != ShortageFeed.Current)
              ndc9 -> ShortageMark(worst._2, statusText(worst._2), worst._3)
            }
          )

  private def codesOf(numbers: ConnectionIO[List[String]]): ConnectionIO[Map[String, Seq[NoticeCode]]] =
    numbers.flatMap(NonEmptyList.fromList(_) match
      case None       => Map.empty[String, Seq[NoticeCode]].pure[ConnectionIO]
      case Some(some) =>
        (fr"SELECT recall_number, kind, code, field, found, found_at FROM recall_code WHERE kind <> 'lot' AND" ++
          Fragments.in(fr"recall_number", some))
          .query[NoticeCode]
          .to[List]
          .map(_.groupBy(_.recallNumber)))

  /** The open recalls that name one of these products by NDC, and those with no NDC at all. */
  private def openRecalls(listings: List[Listing]): ConnectionIO[Alternatives.Recalls] =
    val products = NonEmptyList.fromList(listings.map(_.ndc9).distinct)
    val tens = NonEmptyList.fromList(listings.flatMap(_.packages).flatMap(Watch.tenDigitForms).distinct)
    val byProduct = products.map(p => Fragments.in(fr"product", p))
    val byTen = tens.map(t => fr"(kind = 'ndc10' AND" ++ Fragments.in(fr"code", t) ++ fr")")
    val coded = List(byProduct, byTen).flatten
    val named =
      if coded.isEmpty then fr"ndcs = 0"
      else
        fr"(ndcs = 0 OR recall_number IN (SELECT recall_number FROM recall_code WHERE" ++
          coded.intercalate(fr"OR") ++ fr"))"
    (WatchRoutes.NoticeColumns ++ fr"WHERE" ++ WatchRoutes.Open ++ fr"AND" ++ named)
      .query[Notice]
      .to[List]
      .flatMap(notices =>
        codesOf(notices.filter(_.ndcs > 0).map(_.recallNumber).pure[ConnectionIO])
          .map(Alternatives.Recalls(notices, _))
      )

  private def notice(number: String): ConnectionIO[Option[Notice]] =
    (WatchRoutes.NoticeColumns ++ fr"WHERE recall_number = $number").query[Notice].option

  /** The NDC products a recall names, as nine digits with an 11-digit code where it gives one. A 10-digit
    * code without dashes is read from the text as written.
    */
  private def recallProducts(number: String): ConnectionIO[List[(String, Option[String])]] =
    sql"""SELECT kind, code, found FROM recall_code WHERE recall_number = $number AND kind <> 'lot'
          ORDER BY field, found_at, code"""
      .query[(String, String, String)]
      .to[List]
      .map(
        _.flatMap { (kind, code, found) =>
          val full = Option.when(kind == "ndc11")(code).orElse(Ndc.eleven(found))
          full
            .map(_.take(9))
            .orElse(Option.when(kind == "ndc9")(code))
            .orElse(Ndc.nine(found))
            .map(_ -> full)
        }.distinctBy(_._1)
      )

  /** What is looked from. */
  private final case class Asked(
      recall: Option[Notice],
      sources: List[(String, Option[String])],
      name: Option[String]
  )

  private def build(
      xa: Transactor[IO],
      directory: NdcDirectory,
      asked: Asked,
      clock: Clock
  ): IO[Alternatives] =
    val today = LocalDate.now(clock)
    val wanted = asked.sources.take(MaxSources)
    val excluded = asked.sources.map(_._1).toSet

    val found: IO[List[(String, Lookup)]] =
      wanted.traverse((ndc9, full) => directory.lookup(xa, ndc9, full).map(ndc9 -> _))

    /* one group for each ingredient, form and route: the products looked from, and the family */
    def sourceGroups(looked: List[(String, Lookup)]): IO[List[(List[Listing], Family)]] =
      val usable = looked.collect {
        case (_, Lookup.Found(l)) if l.ingredients.nonEmpty && l.dosageForm.isDefined => l
      }
      usable
        .groupBy(l => (l.ingredientKey, l.dosageForm, l.routes.sorted))
        .values
        .toList
        .sortBy(_.head.ndc9)
        .traverse(sources =>
          directory
            .family(xa, sources.head.ingredients.map(_.name), sources.head.dosageForm)
            .map(sources.sortBy(_.ndc9) -> _)
        )

    def nameGroups(name: String): IO[List[(List[Listing], Family)]] =
      directory.family(xa, List(name), None, loose = true).map { family =>
        family.listings
          .filter(_.onSale(today))
          .groupBy(l => (l.ingredientKey, l.dosageForm, l.routes.sorted))
          .values
          .toList
          .sortBy(g => (-g.size, g.head.ndc9))
          .map(g => List.empty[Listing] -> family.copy(listings = g))
      }

    found.flatMap { looked =>
      asked.name.filter(_ => asked.sources.isEmpty).fold(sourceGroups(looked))(nameGroups).flatMap { all =>
        val groups = all.take(MaxGroups)
        val sources = groups.flatMap(_._1)
        val others = groups.map((own, family) =>
          if own.isEmpty then family.listings
          else Alternatives.candidates(own, family.listings, excluded, today)
        )
        val every = sources ++ others.flatten
        val checks =
          for
            hasRecalls <- Database.tablesExist("recall_notice", "recall_code")
            recalls <-
              if hasRecalls then openRecalls(every)
              else Alternatives.Recalls(Nil, Map.empty).pure[ConnectionIO]
            load <- lastLoad
            marks <-
              if load.isDefined then shortageMarks(every.map(_.ndc9))
              else Map.empty[String, ShortageMark].pure[ConnectionIO]
          yield (hasRecalls, recalls, load.map(_._1.toLocalDateTime.toString), marks)

        checks.transact(xa).map { (hasRecalls, recalls, shortagesAsOf, marks) =>
          val (built, _) = groups.zip(others).foldLeft((List.empty[AlternativeGroup], Alternatives.Limit)) {
            case ((done, room), ((own, family), listed)) =>
              val (tiers, shown, leftOut) = Alternatives.tiers(own, listed, recalls, marks, room)
              val first = own.headOption.orElse(family.listings.headOption)
              val group = AlternativeGroup(
                first.fold("")(_.ingredients.map(_.name).mkString(" + ")),
                first.flatMap(_.dosageForm),
                first.flatMap(l => Option(l.routes.mkString(", ")).filter(_.nonEmpty)),
                own.map(Alternatives.card(_, recalls, marks)),
                tiers,
                shown,
                leftOut,
                family.complete,
                family.fetchedAt
              )
              (done :+ group, room - shown)
          }
          val names =
            if sources.nonEmpty then sources.flatMap(_.ingredients.map(_.name)) else asked.name.toList
          Alternatives(
            Alternatives.Note,
            asked.recall.map(n =>
              RecallHead(
                n.recallNumber,
                n.classification,
                n.status,
                n.firm,
                n.reason,
                n.productText,
                n.sourceUrl
              )
            ),
            built,
            Alternatives
              .namedWithoutNdc(names.distinct, recalls)
              .filterNot(m => asked.recall.exists(_.recallNumber == m.recallNumber)),
            hasRecalls,
            shortagesAsOf,
            messages(asked, looked, built, all.size - groups.size)
          )
        }
      }
    }

  private def messages(
      asked: Asked,
      looked: List[(String, Lookup)],
      groups: List[AlternativeGroup],
      groupsLeftOut: Int
  ): List[String] =
    val each = looked.flatMap {
      case (ndc9, Lookup.Unknown) =>
        Some(s"NDC ${Ndc.dashed(ndc9)} is not in the FDA's NDC directory. Search by the drug's name.")
      case (ndc9, Lookup.Unreachable) =>
        Some(s"NDC ${Ndc.dashed(ndc9)} could not be looked up: the FDA directory was not reached. Try again.")
      case (ndc9, Lookup.Found(l)) if l.ingredients.isEmpty || l.dosageForm.isEmpty =>
        Some(
          s"The directory gives no active ingredient or form for NDC ${Ndc.dashed(ndc9)}, " +
            "so nothing can be compared with it."
        )
      case _ => None
    }
    List(
      each,
      Option
        .when(asked.recall.isDefined && asked.sources.isEmpty && asked.name.isEmpty)(
          "This recall gives no readable NDC. Search by the drug's name."
        )
        .toList,
      Option
        .when(asked.name.isDefined && asked.sources.isEmpty && groups.isEmpty)(
          "No product with this active ingredient was found. Check the spelling. A brand name does not work here."
        )
        .toList,
      Option
        .when(groups.exists(!_.complete))(
          "The list may be incomplete: the FDA directory was not reached, or holds more than could be read."
        )
        .toList,
      Option
        .when(asked.sources.size > MaxSources)(
          s"This recall names ${asked.sources.size} products. Only the first $MaxSources were looked up."
        )
        .toList,
      Option.when(groupsLeftOut > 0)(s"$groupsLeftOut more forms are not shown.").toList
    ).flatten

  private def guarded(response: IO[Response[IO]]): IO[Response[IO]] =
    response.handleErrorWith { e =>
      IO(log.error("shortage request failed", e)) *>
        Respond.error(Status.InternalServerError, "internal error")
    }

  private def alternatives(
      xa: Transactor[IO],
      directory: NdcDirectory,
      clock: Clock,
      ndc: Option[String],
      recall: Option[String],
      name: Option[String]
  ): IO[Response[IO]] =
    def answer(asked: Asked) = build(xa, directory, asked, clock).flatMap(Respond.json(Status.Ok, _))
    (recall, ndc, name) match
      case (Some(number), _, _) =>
        Database.tablesExist("recall_notice", "recall_code").transact(xa).flatMap {
          case false => Respond.error(Status.ServiceUnavailable, "the recalls are not loaded yet")
          case true  =>
            (notice(number), recallProducts(number)).tupled.transact(xa).flatMap {
              case (None, _)            => Respond.error(Status.NotFound, s"no recall $number")
              case (Some(found), coded) => answer(Asked(Some(found), coded, name))
            }
        }
      case (None, Some(text), _) =>
        Ndc.nine(text) match
          case Some(nine) => answer(Asked(None, List(nine -> Ndc.eleven(text)), None))
          case None       =>
            Respond.error(
              Status.BadRequest,
              "give the NDC with its dashes, or as 11 digits: ten digits alone can be read three ways"
            )
      case (None, None, Some(drug)) if drug.length >= 3 => answer(Asked(None, Nil, Some(drug)))
      case _ => Respond.error(Status.BadRequest, "give ndc, recall or a name of three letters or more")

  def routes(xa: Transactor[IO]): HttpRoutes[IO] = routes(xa, NdcDirectory.default, Clock.systemUTC())

  def routes(xa: Transactor[IO], directory: NdcDirectory, clock: Clock): HttpRoutes[IO] =
    HttpRoutes.of[IO] {
      case request @ GET -> Root / "api" / "shortages" =>
        val params = request.params
        guarded(
          list(
            params.getOrElse("q", ""),
            params.get("formulary").contains("true"),
            params.get("discontinued").contains("true"),
            clock
          ).transact(xa).flatMap(Respond.json(Status.Ok, _))
        )
      case request @ GET -> Root / "api" / "alternatives" =>
        def param(key: String) = request.params.get(key).map(_.trim).filter(_.nonEmpty)
        guarded(alternatives(xa, directory, clock, param("ndc"), param("recall"), param("name")))
    }
