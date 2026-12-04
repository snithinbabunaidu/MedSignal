package medsignal.raw.trials

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, StandardCopyOption}

import scala.annotation.tailrec
import scala.jdk.CollectionConverters._
import scala.util.{Try, Using}

import medsignal.raw.recalls.Http

/** Downloads the trials with results of one ingredient. Every page is kept unchanged. */
final class TrialsClient(http: Http, baseUrl: String, pageSize: Int) {

  private val done = "_done"
  private val token = "\"nextPageToken\"\\s*:\\s*\"([^\"]+)\"".r
  private val fields =
    encode("protocolSection.identificationModule.nctId|resultsSection.adverseEventsModule")

  /** Pages saved to `dir/<rxcui>`. A folder that is already complete is left alone, giving 0, unless `again`.
    */
  def download(rxcui: String, ingredient: String, dir: Path, again: Boolean): Either[String, Int] = {
    val folder = dir.resolve(rxcui)
    if (!again && Files.exists(folder.resolve(done))) Right(0)
    else
      for {
        _ <- clear(folder)
        pages <- pagesFrom(url(ingredient, None), ingredient, folder, 1)
        _ <- attempt(s"mark $folder")(Files.writeString(folder.resolve(done), s"$pages\n"))
      } yield pages
  }

  private[trials] def url(ingredient: String, pageToken: Option[String]): String =
    s"$baseUrl?query.intr=${encode(ingredient)}&aggFilters=results:with&fields=$fields&pageSize=$pageSize" +
      pageToken.map(t => s"&pageToken=${encode(t)}").getOrElse("")

  @tailrec private def pagesFrom(
      pageUrl: String,
      ingredient: String,
      folder: Path,
      n: Int
  ): Either[String, Int] =
    http.get(pageUrl).flatMap(body => save(folder.resolve(s"page-$n.json"), body)) match {
      case Left(message) => Left(s"$ingredient, page $n: $message")
      case Right(body)   =>
        token.findFirstMatchIn(body).map(m => url(ingredient, Some(m.group(1)))) match {
          case None                          => Right(n)
          case Some(next) if next == pageUrl => Left(s"$ingredient, page $n: the next page is the same page")
          case Some(next)                    => pagesFrom(next, ingredient, folder, n + 1)
        }
    }

  private def encode(s: String): String = URLEncoder.encode(s, StandardCharsets.UTF_8)

  private def save(path: Path, body: Array[Byte]): Either[String, String] = attempt(s"write $path") {
    val part = path.resolveSibling(s"${path.getFileName}.part")
    Files.write(part, body)
    Files.move(part, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    new String(body, StandardCharsets.UTF_8)
  }

  /** Removes what an earlier download left, so that no page of it remains. */
  private def clear(folder: Path): Either[String, Unit] = attempt(s"clear $folder") {
    Files.createDirectories(folder)
    Using
      .resource(Files.list(folder))(_.iterator.asScala.toList)
      .filter(p => p.getFileName.toString.matches("_done|page-\\d+\\.json(\\.part)?"))
      .foreach(p => Files.delete(p))
  }

  private def attempt[A](what: String)(body: => A): Either[String, A] =
    Try(body).toEither.left.map(e => s"cannot $what: $e")
}
