package medsignal.labeltext.second

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption, StandardOpenOption}
import java.time.Instant
import java.util.UUID

import scala.jdk.CollectionConverters._

import com.fasterxml.jackson.databind.ObjectMapper
import medsignal.labeltext.dictionary.ReactionDictionary

/** What an answer is cached under: the label version and section, the model and everything that shapes the
  * question. `textHash` covers the section text, so that a reloaded label is asked again.
  */
final case class CacheKey(
    setId: String,
    version: Int,
    loinc: String,
    model: String,
    effort: String,
    promptVersion: Int,
    textHash: String
)

object CacheKey {
  def hash(text: String): String = ReactionDictionary.sha256Hex(text.getBytes(UTF_8)).take(12)
}

/** One JSON file per answer: `<dir>/responses/<model>/p<prompt>-<effort>/<setId>_v<n>_<loinc>_<hash>.json`.
  */
final class ResponseCache(dir: Path) {

  private val json = new ObjectMapper()

  private def path(k: CacheKey): Path =
    dir
      .resolve("responses")
      .resolve(k.model)
      .resolve(s"p${k.promptVersion}-${k.effort}")
      .resolve(s"${k.setId}_v${k.version}_${k.loinc}_${k.textHash}.json")

  def get(k: CacheKey): Option[Reply] = {
    val p = path(k)
    if (!Files.isRegularFile(p)) None
    else {
      val n = json.readTree(Files.readAllBytes(p))
      Some(
        Reply(
          n.get("text").asText,
          n.get("stopReason").asText,
          n.get("inputTokens").asLong,
          n.get("outputTokens").asLong
        )
      )
    }
  }

  /** When the answer was saved: the file is written once and not changed. */
  def writtenAt(k: CacheKey): Option[Instant] =
    Some(path(k)).filter(p => Files.isRegularFile(p)).map(p => Files.getLastModifiedTime(p).toInstant)

  /** Written to a temporary file first, so that a stopped run leaves no half answer. */
  def put(k: CacheKey, r: Reply): Unit = {
    val p = path(k)
    Files.createDirectories(p.getParent)
    val n = json.createObjectNode()
    n.put("setId", k.setId)
    n.put("version", k.version)
    n.put("loinc", k.loinc)
    n.put("model", k.model)
    n.put("effort", k.effort)
    n.put("promptVersion", k.promptVersion)
    n.put("stopReason", r.stopReason)
    n.put("inputTokens", r.inputTokens)
    n.put("outputTokens", r.outputTokens)
    n.put("text", r.text)
    val tmp = p.resolveSibling(s"${p.getFileName}.tmp")
    Files.write(tmp, json.writeValueAsBytes(n))
    Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE)
    ()
  }
}

final class OverBudget(message: String) extends RuntimeException(message)

/** An append-only record of spend, `<dir>/spend.jsonl`. Before a request, its worst case is written; after
  * it, the actual cost under the same id replaces that. A run that stops in between leaves the worst case
  * counted. One process at a time.
  */
final class SpendLedger(dir: Path, val limitUsd: Double) {

  private val json = new ObjectMapper()
  private val file = dir.resolve("spend.jsonl")

  def spent: Double =
    if (!Files.isRegularFile(file)) 0.0
    else
      Files
        .readAllLines(file, UTF_8)
        .asScala
        .filter(_.trim.nonEmpty)
        .map(json.readTree)
        .map(n => n.get("id").asText -> n.get("usd").asDouble)
        .toMap
        .values
        .sum

  /** The id to settle, or `OverBudget` when the request could pass the limit. */
  def reserve(worstUsd: Double, what: String): String = {
    val before = spent
    if (before + worstUsd > limitUsd)
      throw new OverBudget(
        f"spent $$$before%.2f of $$$limitUsd%.2f; this request could cost $$$worstUsd%.2f, so it is not sent"
      )
    val id = UUID.randomUUID().toString
    append(id, worstUsd, what)
    id
  }

  def settle(id: String, actualUsd: Double, what: String): Unit = append(id, actualUsd, what)

  private def append(id: String, usd: Double, what: String): Unit = {
    Files.createDirectories(dir)
    val n = json.createObjectNode()
    n.put("id", id)
    n.put("usd", usd)
    n.put("what", what)
    n.put("at", java.time.Instant.now().toString)
    Files.write(
      file,
      (json.writeValueAsString(n) + "\n").getBytes(UTF_8),
      StandardOpenOption.CREATE,
      StandardOpenOption.APPEND
    )
    ()
  }
}
