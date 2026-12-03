package medsignal.download.faers

import java.io.InputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.security.{DigestInputStream, MessageDigest}
import java.time.{Duration, Instant}

import scala.annotation.tailrec
import scala.util.{Try, Using}

import com.typesafe.config.{Config, ConfigFactory}

/** Where the bytes come from. The real one uses HTTP; tests pass a fake, so they need no network. */
trait Fetcher {
  def get(url: String): Either[String, InputStream]
}

/** Fetches over HTTP with the JDK client, following redirects. Anything but status 200 is an error. */
final class HttpFetcher(timeoutSeconds: Int, userAgent: String = "medsignal-course-project") extends Fetcher {

  private val client = HttpClient
    .newBuilder()
    .followRedirects(HttpClient.Redirect.NORMAL)
    .connectTimeout(Duration.ofSeconds(timeoutSeconds.toLong))
    .build()

  def get(url: String): Either[String, InputStream] =
    Try {
      val request = HttpRequest
        .newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(timeoutSeconds.toLong))
        .header("User-Agent", userAgent)
        .GET()
        .build()
      client.send(request, HttpResponse.BodyHandlers.ofInputStream())
    }.toEither.left
      .map(e => s"$url: ${e.getClass.getSimpleName}: ${e.getMessage}")
      .flatMap { response =>
        if (response.statusCode() == 200) Right(response.body())
        else {
          response.body().close()
          Left(s"$url: HTTP ${response.statusCode()}")
        }
      }
}

/** What one run did. `failed` holds one message per quarter that could not be completed. */
final case class Summary(listed: Int, downloaded: Int, skipped: Int, failed: Seq[String])

/** Downloads every FAERS quarterly ASCII zip the FDA lists, unpacks the data files and records each zip in
  * `manifest.tsv`. Running it again downloads nothing.
  *
  * {{{
  * sbt "pipeline/runMain medsignal.download.faers.FaersDownloader"
  * sbt "pipeline/runMain medsignal.download.faers.FaersDownloader --only 2024Q3"
  * }}}
  *
  * Layout under `<dataDir>/raw/faers`: `zips/<name as published>.zip`, one folder per quarter
  * (`2024Q3/DEMO.txt` and so on), and `manifest.tsv`.
  */
object FaersDownloader {

  /** How a run behaves around the downloads themselves.
    *
    * @param attempts
    *   tries per zip before the quarter is reported as failed
    * @param pauseMillis
    *   wait before the second try; it doubles for each try after that
    * @param gapMillis
    *   wait before each zip request, to stay polite to the server
    */
  final case class Options(
      attempts: Int = 1,
      pauseMillis: Long = 0L,
      gapMillis: Long = 0L,
      sleep: Long => Unit = millis => Thread.sleep(millis),
      now: () => Instant = () => Instant.now(),
      log: String => Unit = _ => ()
  )

  def faersDir(dataDir: Path): Path = dataDir.resolve("raw").resolve("faers")
  def manifestPath(dataDir: Path): Path = faersDir(dataDir).resolve("manifest.tsv")
  def zipsDir(dataDir: Path): Path = faersDir(dataDir).resolve("zips")

  /** One run. A `Left` means the run could not start (no listing, unreadable manifest). A quarter that fails
    * is reported in the summary and does not stop the others.
    */
  def run(
      fetcher: Fetcher,
      dataDir: Path,
      listingUrl: String,
      first: FaersQuarter,
      only: Option[FaersQuarter] = None,
      options: Options = Options()
  ): Either[String, Summary] =
    for {
      html <- fetcher.get(listingUrl).flatMap(readText)
      listed = FaersListing.links(html, listingUrl, first).filter { case (quarter, _) =>
        only.forall(_ == quarter)
      }
      _ <- Either.cond(
        listed.nonEmpty,
        (),
        s"no quarterly zip links found at $listingUrl${only.fold("")(q => s" for ${q.label}")}"
      )
      existing <- FaersManifest.read(manifestPath(dataDir))
    } yield {
      val start = (existing.map(row => row.quarter -> row).toMap, Summary(listed.size, 0, 0, Vector.empty))
      val (_, summary) = listed.foldLeft(start) { case ((rows, soFar), (quarter, url)) =>
        if (upToDate(rows.get(quarter.label), dataDir)) (rows, soFar.copy(skipped = soFar.skipped + 1))
        else {
          val outcome = for {
            row <- fetchQuarter(fetcher, dataDir, quarter, url, options)
            updated = rows + (quarter.label -> row)
            // rewritten after every quarter, so a crash keeps the quarters already finished
            _ <- FaersManifest.write(manifestPath(dataDir), updated.values.toSeq)
          } yield (updated, row)
          outcome match {
            case Right((updated, row)) =>
              options.log(
                f"${quarter.label}: downloaded ${row.bytes / 1e6}%.1f MB, unpacked ${row.files.mkString(", ")}"
              )
              (updated, soFar.copy(downloaded = soFar.downloaded + 1))
            case Left(message) =>
              options.log(s"${quarter.label}: FAILED $message")
              (rows, soFar.copy(failed = soFar.failed :+ s"${quarter.label}: $message"))
          }
        }
      }
      summary
    }

  /** A quarter is skipped when its row exists and its zip is on disk with the recorded size. */
  private def upToDate(row: Option[ManifestRow], dataDir: Path): Boolean =
    row.exists { r =>
      val zip = zipsDir(dataDir).resolve(r.zipFile)
      Files.exists(zip) && Files.size(zip) == r.bytes
    }

  private def fetchQuarter(
      fetcher: Fetcher,
      dataDir: Path,
      quarter: FaersQuarter,
      url: String,
      options: Options
  ): Either[String, ManifestRow] = {
    val zipName = url.split('/').last
    val zip = zipsDir(dataDir).resolve(zipName)
    options.sleep(options.gapMillis)
    for {
      sizeAndChecksum <- retry(1, options.pauseMillis, options)(() => download(fetcher, url, zip))
      files <- FaersUnzip.extract(zip, faersDir(dataDir).resolve(quarter.label))
    } yield ManifestRow(
      quarter.label,
      url,
      zipName,
      sizeAndChecksum._1,
      sizeAndChecksum._2,
      options.now().toString,
      files
    )
  }

  /** Streams to `<name>.part`, computing the SHA-256 on the way, then renames. Returns (bytes, checksum). */
  private def download(fetcher: Fetcher, url: String, target: Path): Either[String, (Long, String)] =
    fetcher.get(url).flatMap { stream =>
      Try {
        Files.createDirectories(target.getParent)
        val part = target.resolveSibling(s"${target.getFileName}.part")
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = Using.resource(new DigestInputStream(stream, digest)) { in =>
          Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING)
        }
        Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        (bytes, digest.digest().map(b => f"${b & 0xff}%02x").mkString)
      }.toEither.left.map(e => s"$url: ${e.getClass.getSimpleName}: ${e.getMessage}")
    }

  @tailrec
  private def retry[A](attempt: Int, pauseMillis: Long, options: Options)(
      body: () => Either[String, A]
  ): Either[String, A] =
    body() match {
      case Left(_) if attempt < options.attempts =>
        options.sleep(pauseMillis)
        retry(attempt + 1, pauseMillis * 2, options)(body)
      case result => result
    }

  private def readText(stream: InputStream): Either[String, String] =
    Try(Using.resource(stream)(in => new String(in.readAllBytes(), UTF_8))).toEither.left.map(e =>
      s"cannot read the listing: ${e.getMessage}"
    )

  val usage: String = "usage: FaersDownloader [--only <quarter, for example 2024Q3>]"

  def parseArguments(args: Seq[String]): Either[String, Option[FaersQuarter]] = args match {
    case Seq()                => Right(None)
    case Seq("--only", value) => FaersQuarter.parse(value).map(Some(_))
    case _                    => Left(usage)
  }

  def main(args: Array[String]): Unit = sys.exit(execute(args.toSeq))

  /** Everything `main` does except exiting. Returns 0 when every listed quarter is on disk, 1 otherwise.
    * Settings come from `application.conf`: `medsignal.dataDir`, `medsignal.faers.*`, `medsignal.http.*`.
    */
  def execute(
      args: Seq[String],
      config: Config = ConfigFactory.load(),
      print: String => Unit = line => println(line),
      fetcherFor: Config => Fetcher = c => new HttpFetcher(c.getInt("medsignal.http.timeoutSeconds")),
      sleep: Long => Unit = millis => Thread.sleep(millis)
  ): Int = {
    val result = for {
      only <- parseArguments(args)
      first <- FaersQuarter.parse(config.getString("medsignal.faers.firstQuarter"))
      options = Options(
        attempts = config.getInt("medsignal.http.retries") + 1,
        pauseMillis = 2000L,
        gapMillis = 1000L / math.max(1, config.getInt("medsignal.http.requestsPerSecond")),
        sleep = sleep,
        log = print
      )
      summary <- run(
        fetcherFor(config),
        Paths.get(config.getString("medsignal.dataDir")),
        config.getString("medsignal.faers.listingUrl"),
        first,
        only,
        options
      )
    } yield summary

    result match {
      case Left(message) =>
        print(message)
        1
      case Right(summary) =>
        print(
          s"listed ${summary.listed}, downloaded ${summary.downloaded}, already on disk ${summary.skipped}, failed ${summary.failed.size}"
        )
        summary.failed.foreach(message => print(s"  failed: $message"))
        if (summary.downloaded == 0 && summary.failed.isEmpty) print("Nothing to download")
        if (summary.failed.isEmpty) 0 else 1
    }
  }
}
