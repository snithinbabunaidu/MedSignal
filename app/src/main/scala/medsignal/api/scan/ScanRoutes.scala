package medsignal.api.scan

import java.time.{Clock, LocalDate, LocalDateTime}

import scala.concurrent.duration.*

import cats.effect.IO
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import io.circe.Codec
import medsignal.api.feed.Staleness
import medsignal.api.{Database, Respond, RouteGroup}
import medsignal.api.auth.Identity
import medsignal.api.impact.{Answer, Evidence, Finding}
import medsignal.api.shortages.{NdcLookup, NdcProduct}
import medsignal.api.site.{Notice, Watch}
import org.http4s.{HttpRoutes, Request, Response, Status}
import org.http4s.dsl.io.*
import org.slf4j.LoggerFactory

/** One NDC the code can stand for, with the product's name when it is known. */
final case class NdcForm(ndc: String, dashed: String, product: Option[String]) derives Codec.AsObject

/** What was checked. `ndc` is set when only one NDC is meant. `lotsPossible` is set when the barcode does not
  * say for certain which the lot is.
  */
final case class CheckedItem(
    code: Option[String],
    ndc: Option[String],
    ndcForms: List[NdcForm],
    lot: Option[String],
    lotsPossible: List[String],
    name: Option[String],
    gtin: Option[String],
    serial: Option[String],
    expiry: Option[String],
    expired: Boolean
) derives Codec.AsObject

/** The recall behind a finding, in its own words. */
final case class CheckRecall(
    classification: String,
    status: String,
    reason: Option[String],
    firm: Option[String],
    reportDate: LocalDate,
    productText: Option[String],
    codeText: Option[String],
    sourceUrl: Option[String]
) derives Codec.AsObject

final case class CheckFinding(
    recallNumber: String,
    answer: Answer,
    why: String,
    evidence: Option[Evidence],
    recall: CheckRecall
) derives Codec.AsObject

/** The answer of `GET /api/check`. `needsLot` is true when entering the lot could settle it. */
final case class CheckResult(
    item: CheckedItem,
    product: Option[NdcProduct],
    answer: Answer,
    findings: List[CheckFinding],
    asOf: Option[String],
    openRecalls: Int,
    openWithoutNdc: Int,
    needsLot: Boolean,
    warnings: List[String]
) derives Codec.AsObject

/** A code that could not be checked. */
final case class CheckRefused(error: String, hint: String, lot: Option[String], expiry: Option[String])
    derives Codec.AsObject

/** Checking one package against the open recalls: `GET /api/check?code=&lot=&name=` and `GET
  * /api/checks?limit=`. Every answer is kept in `check_event`, which only grows.
  */
object ScanRoutes extends RouteGroup:

  private val log = LoggerFactory.getLogger(getClass)

  val MaxInput = 300
  val MaxLimit = 500
  private val DefaultLimit = 50

  /** The longest an answer waits for a product's name. */
  private val NameWait = 1500.millis

  val NoData = "No recalls are loaded yet, so nothing can be checked. Update the recall feed first."
  val NotSaved = "This check could not be saved to the record. Write it down."
  val ThreeForms =
    "The barcode's ten digits can be read as more than one NDC. All were checked. Confirm the drug name on the package."
  val LotUnclear =
    "The barcode does not show for certain where the lot ends. Type the lot printed on the package."
  val NameUnknown =
    "The product's name is not known, so recalls that give no NDC could not be compared."

  def noName(withoutNdc: Int): String =
    s"$withoutNdc open recalls give no readable NDC. Enter the drug name to check those."

  val ensureTables: ConnectionIO[Unit] = ScanStore.ensureTables

  type Lookup = String => IO[Option[NdcProduct]]

  /** What the request asks, once read. */
  private final case class Query(
      code: Option[String],
      scan: Option[Scan],
      name: Option[String],
      lots: List[String],
      lotCertain: Boolean,
      notes: List[String]
  )

  /** The lot typed wins where the barcode is unsure. Two different certain lots are both held possible. */
  private def query(
      code: Option[String],
      lot: Option[String],
      name: Option[String]
  ): Either[Unreadable, Query] =
    def of(scan: Option[Scan], notes: List[String]) =
      val scanned = scan.fold(List.empty[String])(_.lots)
      val certain = scan.forall(_.lotCertain)
      val differs = lot.exists(typed => certain && scanned.nonEmpty && !scanned.exists(same(_, typed)))
      val (lots, sure) = lot match
        case Some(typed) if differs => (List(typed, scanned.head), false)
        case Some(typed)            => (List(typed), true)
        case None                   => (scanned, certain)
      val said =
        if differs then
          List(
            s"The barcode says lot ${scanned.head} but ${lot.get} was typed. Check the package, then scan again."
          )
        else if !sure then List(LotUnclear)
        else Nil
      Query(code, scan, name, lots, sure, notes ++ scan.fold(Nil)(_.notes) ++ said)
    code match
      case None =>
        if name.isDefined then Right(of(None, Nil))
        else Left(Unreadable("Nothing to check.", "Scan a package, type its NDC, or enter the drug name."))
      case Some(text) =>
        Barcode.read(text) match
          case Right(scan)   => Right(of(Some(scan), Nil))
          case Left(problem) =>
            if name.isEmpty then Left(problem)
            else
              val byName = of(None, List(s"${problem.error} The check used the drug name only."))
              Right(if lot.isDefined then byName else byName.copy(lots = problem.lot.toList))

  private def same(a: String, b: String): Boolean =
    a.filter(_.isLetterOrDigit).equalsIgnoreCase(b.filter(_.isLetterOrDigit))

  /** The product of each NDC, without letting a slow or failing lookup hold up the answer. A lookup that
    * takes too long is left to finish, so that it can be kept for the next check.
    */
  private def products(lookup: Lookup, ndcs: List[String]): IO[List[(String, Option[NdcProduct])]] =
    ndcs.parTraverse { ndc =>
      lookup(ndc)
        .handleErrorWith(e => IO(log.warn("product lookup failed", e)).as(None))
        .start
        .flatMap(_.joinWith(IO.pure(None)).map(ndc -> _).timeoutTo(NameWait, IO.pure(ndc -> None)))
    }

  private def names(typed: Option[String], products: List[NdcProduct]): List[String] =
    (typed.toList ++ products.flatMap(p => p.brandName.toList ++ p.genericName))
      .flatMap(Watch.searched)
      .distinctBy(_.toLowerCase)

  /** The rule of `Staleness`, in words. A quiet FDA is stated without calling the data old. */
  private def ageWarnings(held: Holding, now: LocalDateTime): List[String] =
    val current = Staleness.of(held.latestReportDate, held.lastSuccessAt, now)
    val newest = held.latestReportDate.fold("unknown")(_.toString)
    val checked = held.lastSuccessAt.map(_.toLocalDate.toString)
    if current.stale then
      List(
        checked.fold(
          "Recall data may be old: no successful check with openFDA is recorded. " +
            s"The newest FDA report here is dated $newest."
        )(day => s"Recall data is old: it was last updated on $day. Newer recalls are missing.")
      )
    else
      Option
        .when(current.sourceQuiet)(
          s"Checked ${checked.getOrElse("")}. The FDA's newest report is from $newest."
        )
        .toList

  private def finding(byNumber: Map[String, Notice])(f: Finding): CheckFinding =
    val n = byNumber(f.recallNumber)
    CheckFinding(
      f.recallNumber,
      f.answer,
      f.why,
      f.evidence,
      CheckRecall(
        n.classification,
        n.status,
        n.reason,
        n.firm,
        n.reportDate,
        n.productText,
        n.codeText,
        n.sourceUrl
      )
    )

  private def answer(
      asked: Query,
      found: List[(String, Option[NdcProduct])],
      held: Holding,
      now: LocalDateTime
  ): ConnectionIO[CheckResult] =
    val ndcs = asked.scan.fold(List.empty[String])(_.ndcs)
    val known = found.flatMap(_._2)
    for
      named <- ScanStore.named(names(asked.name, known))
      // with no name typed, the lot is also compared with the recalls that give no NDC
      described = asked.name.isDefined
      loaded <- ScanStore.candidates(ndcs, named, if described || ndcs.isEmpty then Nil else asked.lots)
    yield
      val (notices, codes) = loaded
      val findings =
        Check.findings(Asked(ndcs, named, asked.lots, asked.lotCertain, described), notices, codes)
      val worst = Answer.worst(findings.map(_.answer))
      val byNumber = notices.map(n => n.recallNumber -> n).toMap
      // the NDCs the recalls found actually name; the others of a barcode are only possible readings
      // a recall found by name may have no codes at all
      def codesOf(f: Finding) = codes.getOrElse(f.recallNumber, Nil)
      val matched = ndcs.filter(n => findings.exists(f => Check.namesNdc(List(n), codesOf(f))))
      val meant = (matched, found.filter(_._2.isDefined).map(_._1)) match
        case (List(one), _)        => Some(one)
        case (Nil, List(one))      => Some(one)
        case _ if ndcs.sizeIs == 1 => ndcs.headOption
        case _                     => None
      val product = meant.flatMap(n => found.find(_._1 == n).flatMap(_._2))
      val expiry = asked.scan.flatMap(_.expiry)
      val expired = expiry.exists(_.isBefore(now.toLocalDate))
      val forms = found.map((n, p) =>
        NdcForm(n, Barcode.hyphenated(n), p.flatMap(x => x.brandName.orElse(x.genericName)))
      )
      val needsLot = worst == Answer.CannotTell && (asked.lots.isEmpty || !asked.lotCertain)
      val warnings =
        ageWarnings(held, now) ++
          asked.notes ++
          Option.when(expired)(s"This package is past its expiry date (${expiry.get}).") ++
          Option.when((matched ++ found.filter(_._2.isDefined).map(_._1)).distinct.sizeIs > 1)(ThreeForms) ++
          Option.when(named.isEmpty && held.openWithoutNdc > 0)(noName(held.openWithoutNdc)) ++
          Option.when(named.isEmpty && held.openWithoutNdc == 0)(NameUnknown)
      val item = CheckedItem(
        asked.code,
        meant,
        forms,
        Option.when(asked.lotCertain)(asked.lots.headOption).flatten,
        if asked.lotCertain then Nil else asked.lots,
        asked.name.orElse(product.flatMap(p => p.brandName.orElse(p.genericName))),
        asked.scan.flatMap(_.gtin),
        asked.scan.flatMap(_.serial),
        expiry.map(_.toString),
        expired
      )
      CheckResult(
        item,
        product,
        worst,
        findings.map(finding(byNumber)),
        held.lastSuccessAt.map(_.toLocalDate).orElse(held.latestReportDate).map(_.toString),
        held.openRecalls,
        held.openWithoutNdc,
        needsLot,
        warnings
      )

  private def event(result: CheckResult, user: String, now: LocalDateTime): CheckEvent =
    CheckEvent(
      now.toString,
      user,
      result.item.code,
      result.item.ndc
        .orElse(Option.when(result.item.ndcForms.nonEmpty)(result.item.ndcForms.map(_.ndc).mkString(" "))),
      result.item.lot
        .orElse(Option.when(result.item.lotsPossible.nonEmpty)(result.item.lotsPossible.mkString(" "))),
      result.item.name,
      result.answer.text,
      result.findings.map(_.recallNumber)
    )

  /** Saved apart from the reading, so that a failed insert still leaves the pharmacist an answer. */
  private def saved(xa: Transactor[IO], result: CheckResult, user: String, now: LocalDateTime) =
    ScanStore
      .record(event(result, user, now), now)
      .transact(xa)
      .as(result)
      .handleErrorWith { e =>
        IO(log.error("the check could not be recorded", e))
          .as(result.copy(warnings = NotSaved :: result.warnings))
      }

  private def check(
      xa: Transactor[IO],
      request: Request[IO],
      asked: Query,
      clock: Clock,
      lookup: Lookup
  ): IO[Response[IO]] =
    val now = LocalDateTime.now(clock)
    val user = Identity.name(request, "")
    val ready = Database.tablesExist("recall_notice", "recall_code").flatMap {
      case false => Option.empty[Holding].pure[ConnectionIO]
      case true  => ScanStore.held.map(h => Option.when(h.total > 0)(h))
    }
    ready.transact(xa).flatMap {
      case None       => Respond.error(Status.ServiceUnavailable, NoData)
      case Some(held) =>
        for
          found <- products(lookup, asked.scan.fold(Nil)(_.ndcs))
          result <- answer(asked, found, held, now).transact(xa)
          kept <- saved(xa, result, user, now)
          response <- Respond.json(Status.Ok, kept)
        yield response
    }

  private def guarded(response: IO[Response[IO]]): IO[Response[IO]] =
    response.handleErrorWith { e =>
      IO(log.error("database error", e)) *> Respond.error(Status.InternalServerError, "internal error")
    }

  def routes(xa: Transactor[IO]): HttpRoutes[IO] =
    routes(xa, Clock.systemUTC(), ndc => NdcLookup.product(xa, ndc))

  def routes(xa: Transactor[IO], clock: Clock, lookup: Lookup): HttpRoutes[IO] = HttpRoutes.of[IO] {
    case request @ GET -> Root / "api" / "check" =>
      def param(name: String) = request.params.get(name).map(_.trim).filter(_.nonEmpty)
      // the code keeps its separators: only spaces and line ends are taken off
      val code = request.params.get("code").filter(_.exists(c => c > ' '))
      val (lot, name) = (param("lot"), param("name"))
      if List(code, lot, name).flatten.exists(_.length > MaxInput) then
        Respond.error(Status.BadRequest, s"the input is longer than $MaxInput characters")
      else
        query(code, lot, name) match
          case Left(problem) =>
            Respond.json(
              Status.BadRequest,
              CheckRefused(problem.error, problem.hint, problem.lot, problem.expiry.map(_.toString))
            )
          case Right(asked) => guarded(check(xa, request, asked, clock, lookup))
    case request @ GET -> Root / "api" / "checks" =>
      request.params.get("limit").fold(Some(DefaultLimit))(_.toIntOption).filter(_ > 0) match
        case None        => Respond.error(Status.BadRequest, "limit must be a number above 0")
        case Some(limit) =>
          guarded(
            ScanStore.recent(math.min(limit, MaxLimit)).transact(xa).flatMap(Respond.json(Status.Ok, _))
          )
  }
