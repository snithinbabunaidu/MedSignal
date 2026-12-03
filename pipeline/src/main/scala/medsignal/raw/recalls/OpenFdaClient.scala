package medsignal.raw.recalls

import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.time.{Duration, LocalDate}
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.zip.ZipInputStream

import scala.annotation.tailrec
import scala.jdk.CollectionConverters._
import scala.util.{Failure, Success, Try}

import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import medsignal.common.Settings

trait Http {

  /** The body of a 200 response. A refusal is `Left("HTTP <status>: <body>")`. */
  def get(url: String): Either[String, Array[Byte]]
}

object Http {

  type Send = String => Try[(Int, Array[Byte])]

  /** Throttle, retries and timeout come from `medsignal.http`. Calls are made one after another. */
  def fromSettings(): Http = {
    val client = HttpClient
      .newBuilder()
      .connectTimeout(Duration.ofSeconds(30))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build()
    val gapMs = 1000L / math.max(1, Settings.int("medsignal.http.requestsPerSecond", 4))
    val timeout = Duration.ofSeconds(Settings.int("medsignal.http.timeoutSeconds", 120).toLong)
    val send: Send = url => {
      Thread.sleep(gapMs)
      val request = HttpRequest
        .newBuilder(URI.create(url))
        .timeout(timeout)
        .header("User-Agent", "medsignal-course-project")
        .build()
      Try(client.send(request, HttpResponse.BodyHandlers.ofByteArray())).map(r => (r.statusCode, r.body))
    }
    retrying(send, Settings.int("medsignal.http.retries", 3), ms => Thread.sleep(ms))
  }

  /** 429, 5xx and failed connections are retried with a doubling pause. */
  def retrying(send: Send, retries: Int, pause: Long => Unit): Http = new Http {
    def get(url: String): Either[String, Array[Byte]] = attempt(url, retries, 1000L)

    @tailrec private def attempt(url: String, left: Int, wait: Long): Either[String, Array[Byte]] = {
      val (answer, again) = send(url) match {
        case Success((200, body))    => (Right(body), false)
        case Success((status, body)) =>
          val text = new String(body, StandardCharsets.UTF_8).take(500)
          (Left(s"HTTP $status: $text"), status == 429 || status >= 500)
        case Failure(e: java.io.IOException) => (Left(e.toString), true)
        case Failure(e)                      => (Left(e.toString), false)
      }
      if (again && left > 0) {
        pause(wait)
        attempt(url, left - 1, wait * 2)
      } else answer
    }
  }
}

/** Downloads recall records. Every response is kept unchanged under `dir`.
  *
  * @param stamp
  *   names the folder of this pull's API pages
  */
final class OpenFdaClient(
    http: Http,
    dir: Path,
    stamp: String,
    indexUrl: String,
    enforcementUrl: String,
    apiKey: Option[String],
    pageLimit: Int,
    maxSkip: Int
) {

  private val json = new ObjectMapper()
  private val day = DateTimeFormatter.BASIC_ISO_DATE

  /** The bulk files, unzipped. */
  def downloadBulk(): Either[String, Seq[String]] =
    for {
      body <- http.get(indexUrl)
      urls <- bulkUrls(body)
      paths <- each(urls)(bulkFile)
    } yield paths

  private[recalls] def bulkUrls(index: Array[Byte]): Either[String, Seq[String]] =
    parse(index).flatMap { root =>
      val files = root
        .at("/results/drug/enforcement/partitions")
        .elements()
        .asScala
        .toSeq
        .map(_.path("file").asText(""))
        .filter(_.nonEmpty)
      Either.cond(files.nonEmpty, files, "no enforcement files in the download index")
    }

  private def bulkFile(url: String): Either[String, String] = {
    val zipName = url.split('/').lastOption.getOrElse("")
    for {
      _ <- Either.cond(
        zipName.matches("[A-Za-z0-9_-][A-Za-z0-9._-]*\\.json\\.zip"),
        (),
        s"unexpected file $url"
      )
      zip <- http.get(url)
      text <- unzip(zip)
      path <- save(dir.resolve("bulk").resolve(zipName.stripSuffix(".zip")), text)
    } yield path
  }

  private def unzip(zip: Array[Byte]): Either[String, Array[Byte]] =
    Try {
      val in = new ZipInputStream(new ByteArrayInputStream(zip))
      Iterator
        .continually(Option(in.getNextEntry))
        .takeWhile(_.isDefined)
        .flatten
        .filter(_.getName.endsWith(".json"))
        .map(_ => in.readAllBytes())
        .toVector
    }.toEither.left.map(e => s"bad zip: $e").flatMap {
      case Vector(one) => Right(one)
      case found       => Left(s"${found.size} JSON files in the zip")
    }

  /** Records reported in the range, both dates included, and all open recalls. */
  def downloadSince(fromDate: String, toDate: String): Either[String, Seq[String]] =
    for {
      from <- date(fromDate)
      to <- date(toDate)
      changed <- if (from.isAfter(to)) Right(Vector.empty[String]) else range(from, to, 1)
      open <- pages("status:%22Ongoing%22", changed.size + 1)
        .flatMap(_.toRight("too many open recalls to page"))
    } yield changed ++ open

  /** The number of records reported in the range. */
  def total(fromDate: String, toDate: String): Either[String, Long] =
    page(dates(fromDate, toDate), 1, 0).flatMap {
      case None       => Right(0L)
      case Some(body) => totalOf(body)
    }

  private def dates(from: String, to: String): String = s"report_date:%5B$from+TO+$to%5D"

  private def date(s: String): Either[String, LocalDate] =
    Try(LocalDate.parse(s, day)).toEither.left.map(_ => s"not a yyyyMMdd date: $s")

  /** Halves the range while it has more records than can be paged. */
  private def range(from: LocalDate, to: LocalDate, firstPage: Int): Either[String, Vector[String]] =
    pages(dates(from.format(day), to.format(day)), firstPage).flatMap {
      case Some(paths)        => Right(paths)
      case None if from == to => Left(s"too many records reported on $from to page")
      case None               =>
        val middle = from.plusDays(ChronoUnit.DAYS.between(from, to) / 2)
        for {
          left <- range(from, middle, firstPage)
          right <- range(middle.plusDays(1), to, firstPage + left.size)
        } yield left ++ right
    }

  /** All pages of a search, or None when it has more records than can be paged. */
  private def pages(search: String, firstPage: Int): Either[String, Option[Vector[String]]] = {
    def next(skip: Long, total: Long, done: Vector[String]): Either[String, Vector[String]] =
      if (skip >= total) Right(done)
      else
        page(search, pageLimit, skip).flatMap {
          case None       => Left(s"no records at skip $skip of $total")
          case Some(body) =>
            savePage(body, firstPage + done.size).flatMap(p => next(skip + pageLimit, total, done :+ p))
        }

    page(search, pageLimit, 0).flatMap {
      case None       => Right(Some(Vector.empty))
      case Some(body) =>
        totalOf(body).flatMap { total =>
          if (total > maxSkip.toLong + pageLimit) Right(None)
          else
            savePage(body, firstPage).flatMap(p => next(pageLimit.toLong, total, Vector(p))).map(Some(_))
        }
    }
  }

  /** None when nothing matches: openFDA answers that with a 404. */
  private def page(search: String, limit: Int, skip: Long): Either[String, Option[Array[Byte]]] = {
    val key = apiKey.map(k => s"&api_key=$k").getOrElse("")
    http.get(s"$enforcementUrl?search=$search&limit=$limit&skip=$skip$key") match {
      case Right(body) => Right(Some(body))
      case Left(message) if message.startsWith("HTTP 404") && message.contains("No matches found") =>
        Right(None)
      case Left(message) => Left(s"$search: $message")
    }
  }

  private def totalOf(body: Array[Byte]): Either[String, Long] =
    parse(body).flatMap { root =>
      val node = root.at("/meta/results/total")
      Either.cond(node.isNumber, node.asLong(), "no meta.results.total in the response")
    }

  private def parse(body: Array[Byte]): Either[String, JsonNode] =
    Try(json.readTree(body)).toEither.left.map(e => s"not JSON: ${e.getClass.getSimpleName}")

  private def savePage(body: Array[Byte], n: Int): Either[String, String] =
    save(dir.resolve("api").resolve(stamp).resolve(s"page-$n.json"), body)

  private def save(path: Path, body: Array[Byte]): Either[String, String] =
    Try {
      Files.createDirectories(path.getParent)
      val part = path.resolveSibling(s"${path.getFileName}.part")
      Files.write(part, body)
      Files.move(part, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      path.toAbsolutePath.toString
    }.toEither.left.map(e => s"cannot write $path: $e")

  private def each[A, B](items: Seq[A])(f: A => Either[String, B]): Either[String, Seq[B]] =
    items.foldLeft[Either[String, Seq[B]]](Right(Vector.empty))((acc, a) =>
      acc.flatMap(done => f(a).map(done :+ _))
    )
}

object OpenFdaClient {

  def fromSettings(http: Http, stamp: String): OpenFdaClient = {
    val config = Settings.config
    val key = "medsignal.openfda.apiKey"
    new OpenFdaClient(
      http,
      Paths.get(Settings.rawDir("recalls")),
      stamp,
      config.getString("medsignal.openfda.downloadIndexUrl"),
      config.getString("medsignal.openfda.enforcementUrl"),
      if (config.hasPath(key)) Some(config.getString(key)).filter(_.nonEmpty) else None,
      Settings.int("medsignal.recalls.pageLimit", 1000),
      Settings.int("medsignal.recalls.maxSkip", 25000)
    )
  }
}
