package medsignal.raw.rxnorm

import java.nio.file.{Files, Path, StandardCopyOption}

import scala.util.{Try, Using}

/** Asks RxClass for the classes of one concept and keeps the answer on disk, one file per concept.
  *
  * @param baseUrl
  *   `medsignal.rxnorm.rxclassBaseUrl`
  * @param relaSource
  *   which classification to ask for, for example `ATC`
  * @param dir
  *   where the responses are kept, as `<rxcui>.json`
  */
final class RxClassClient(
    http: HttpSource,
    baseUrl: String,
    relaSource: String,
    dir: Path,
    policy: HttpPolicy = HttpPolicy()
) {

  def url(rxcui: String): String = s"$baseUrl/class/byRxcui.json?rxcui=$rxcui&relaSource=$relaSource"

  def path(rxcui: String): Path = dir.resolve(s"$rxcui.json")

  def isSaved(rxcui: String): Boolean = RxClassClient.isIdentifier(rxcui) && Files.isRegularFile(path(rxcui))

  /** Fetches the response and saves its body unchanged, replacing an earlier one. The body goes to a `.part`
    * file first, so a failed request leaves no file that looks like an answer.
    */
  def fetch(rxcui: String): Either[String, Path] =
    if (!RxClassClient.isIdentifier(rxcui)) Left(s"'$rxcui' is not an rxcui")
    else {
      val target = path(rxcui)
      val part = dir.resolve(s"$rxcui.json.part")
      policy.sleep(policy.gapMillis)
      policy.retry { () =>
        http.get(url(rxcui)).flatMap { stream =>
          Try {
            Files.createDirectories(dir)
            Using.resource(stream)(in => Files.copy(in, part, StandardCopyOption.REPLACE_EXISTING))
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING)
          }.toEither.left.map(e => s"${url(rxcui)}: ${e.getClass.getSimpleName}: ${e.getMessage}")
        }
      }
    }
}

object RxClassClient {

  /** An rxcui is digits. Anything else is never used in a URL or a file name. */
  def isIdentifier(rxcui: String): Boolean = rxcui.nonEmpty && rxcui.forall(c => c >= '0' && c <= '9')
}
