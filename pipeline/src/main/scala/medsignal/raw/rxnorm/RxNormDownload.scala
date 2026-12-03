package medsignal.raw.rxnorm

import java.io.InputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.file.{Files, Path, StandardCopyOption}
import java.time.Duration
import java.util.zip.ZipFile

import scala.annotation.tailrec
import scala.jdk.CollectionConverters._
import scala.util.{Try, Using}

import medsignal.common.Checksum

/** Where the bytes come from. The real one uses HTTP; tests pass a fake, so they need no network. */
trait HttpSource {
  def get(url: String): Either[String, InputStream]
}

/** Fetches over HTTP with the JDK client, following redirects. Anything but status 200 is an error. */
final class JdkHttpSource(timeoutSeconds: Int, userAgent: String = "medsignal-course-project")
    extends HttpSource {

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

/** How requests are repeated and spaced.
  *
  * @param attempts
  *   tries per request before it is reported as failed
  * @param pauseMillis
  *   wait before the second try; it doubles for each try after that
  * @param gapMillis
  *   wait before each request, to stay under the rate the server asks for
  */
final case class HttpPolicy(
    attempts: Int = 1,
    pauseMillis: Long = 0L,
    gapMillis: Long = 0L,
    sleep: Long => Unit = millis => Thread.sleep(millis)
) {

  /** Runs `body` until it succeeds or the tries are used up. */
  def retry[A](body: () => Either[String, A]): Either[String, A] = {
    @tailrec
    def loop(attempt: Int, pause: Long): Either[String, A] =
      body() match {
        case Left(_) if attempt < attempts =>
          sleep(pause)
          loop(attempt + 1, pause * 2)
        case result => result
      }
    loop(1, pauseMillis)
  }
}

/** A downloaded release.
  *
  * @param id
  *   the first 16 hex characters of `sha256`
  * @param sha256
  *   of the zip
  * @param rrfPath
  *   the folder that holds `RXNCONSO.RRF` and `RXNREL.RRF`
  */
final case class Release(id: String, sha256: String, rrfPath: String)

/** Downloads the RxNorm zip and unpacks the two files this package reads.
  *
  * Layout under `targetDir` (`<dataDir>/raw/rxnorm`): one folder per release, named by `Release.id`, holding
  * the zip as published and `rrf/RXNCONSO.RRF` and `rrf/RXNREL.RRF`.
  */
final class RxNormDownload(
    http: HttpSource,
    url: String,
    targetDir: Path,
    policy: HttpPolicy = HttpPolicy()
) {

  import RxNormDownload._

  /** The zip is streamed to a `.part` file first, so an interrupted download never looks like a release. The
    * release cannot be named before its bytes are here, so the whole zip is downloaded on every call.
    */
  def fetch(): Either[String, Release] = {
    val zipName = url.split('/').last
    val part = targetDir.resolve(s"$zipName.part")
    for {
      _ <- policy.retry(() => download(part))
      sha256 <- attempt(s"cannot read $part")(Checksum.sha256(part.toString))
      id = sha256.take(16)
      releaseDir = targetDir.resolve(id)
      zip = releaseDir.resolve(zipName)
      _ <- attempt(s"cannot move $part") {
        Files.createDirectories(releaseDir)
        Files.move(part, zip, StandardCopyOption.REPLACE_EXISTING)
      }
      rrfDir = releaseDir.resolve("rrf")
      _ <- extract(zip, rrfDir)
    } yield Release(id, sha256, rrfDir.toString)
  }

  private def download(part: Path): Either[String, Long] =
    http.get(url).flatMap { stream =>
      attempt(url) {
        Files.createDirectories(part.getParent)
        Using.resource(stream)(in => Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING))
      }
    }
}

object RxNormDownload {

  /** The only two entries that are unpacked, by their base names. */
  val Wanted: Seq[String] = Seq("RXNCONSO.RRF", "RXNREL.RRF")

  /** The name an entry is unpacked under, or `None` for an entry that stays in the zip. The entry must be
    * `rrf/<name>`, in any letter case; the same file names also occur in other folders of the full release.
    */
  def classify(entryName: String): Option[String] = entryName.split('/').toList match {
    case List(folder, name) if folder.equalsIgnoreCase("rrf") => Wanted.find(_.equalsIgnoreCase(name))
    case _                                                    => None
  }

  /** Unpacks the two wanted entries of `zip` into `rrfDir`. The bytes are copied unchanged. A zip without one
    * of them is an error.
    */
  def extract(zip: Path, rrfDir: Path): Either[String, Seq[String]] =
    Try {
      Using.resource(new ZipFile(zip.toFile)) { archive =>
        val wanted = archive
          .entries()
          .asScala
          .toSeq
          .filterNot(_.isDirectory)
          .flatMap(e => classify(e.getName).map(_ -> e))
        val missing = Wanted.filterNot(wanted.map(_._1).contains)
        if (missing.nonEmpty) Left(s"${zip.getFileName}: missing rrf/${missing.mkString(", rrf/")}")
        else {
          Files.createDirectories(rrfDir)
          wanted.foreach { case (name, entry) =>
            Using.resource(archive.getInputStream(entry)) { in =>
              Files.copy(in, rrfDir.resolve(name), StandardCopyOption.REPLACE_EXISTING)
            }
          }
          Right(wanted.map(_._1).sorted)
        }
      }
    }.toEither.left.map(e => s"${zip.getFileName}: cannot unpack (${e.getMessage})").flatMap(identity)

  private def attempt[A](what: String)(body: => A): Either[String, A] =
    Try(body).toEither.left.map(e => s"$what: ${e.getClass.getSimpleName}: ${e.getMessage}")
}
