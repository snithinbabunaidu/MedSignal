package medsignal.labeltext.second

import java.time.Instant

import scala.jdk.CollectionConverters._
import scala.util.Try

import com.fasterxml.jackson.databind.ObjectMapper
import medsignal.labeltext.dictionary.Normalizer
import medsignal.labeltext.matcher.Trie
import medsignal.raw.labels.LabelSection

/** One reaction as the model gave it. */
final case class Claim(quote: String, name: String, negated: Boolean)

/** An accepted reaction: a FAERS term whose quote is in the section between `startOffset` and `endOffset`. */
final case class Accepted(
    setId: String,
    version: Int,
    loinc: String,
    term: String,
    negated: Boolean,
    startOffset: Int,
    endOffset: Int,
    passage: String
)

/** What one section gave.
  *
  * @param unsupported
  *   claims whose quote is not in the section
  * @param unknownNames
  *   names with a quote that is, but no FAERS term
  * @param failure
  *   why the answer could not be used at all, such as `max_tokens` or `refusal`
  */
final case class SectionReading(
    accepted: Seq[Accepted],
    claims: Int,
    unsupported: Seq[Claim],
    unknownNames: Seq[String],
    failure: Option[String],
    costUsd: Double
)

/** The acceptance rule: the quote is in the section word for word. The only difference allowed is in white
  * space, where any run of spaces and line breaks counts as one space.
  */
object QuoteCheck {

  private def isSpace(c: Char): Boolean = Character.isWhitespace(c) || Character.isSpaceChar(c)

  /** The collapsed text and, for each of its characters, the offset it came from. */
  private def collapse(s: String): (String, Array[Int]) = {
    val out = new StringBuilder
    val at = Array.newBuilder[Int]
    var space = false
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      if (isSpace(c)) space = out.nonEmpty
      else {
        if (space) { out += ' '; at += i - 1 }
        space = false
        out += c
        at += i
      }
      i += 1
    }
    (out.toString, at.result())
  }

  /** Where `quote` first stands in `text`, as offsets into `text`. A quote may not begin or end inside a
    * word.
    */
  def find(text: String, quote: String): Option[(Int, Int)] = {
    val (haystack, at) = collapse(text)
    val (needle, _) = collapse(quote)
    def boundary(i: Int): Boolean =
      i <= 0 || i >= haystack.length ||
        !(haystack.charAt(i - 1).isLetterOrDigit && haystack.charAt(i).isLetterOrDigit)
    if (needle.isEmpty) None
    else
      Iterator
        .iterate(haystack.indexOf(needle))(i => haystack.indexOf(needle, i + 1))
        .takeWhile(_ >= 0)
        .find(i => boundary(i) && boundary(i + needle.length))
        .map(i => (at(i), at(i + needle.length - 1) + 1))
  }
}

object SecondReader {

  private val json = new ObjectMapper()

  /** The claims of an answer in the shape of `Prompt.schema`. */
  def parse(text: String): Either[String, Seq[Claim]] =
    Try {
      json.readTree(text).get("passages").elements().asScala.toList.flatMap { p =>
        val quote = p.get("quote").asText
        p.get("reactions").elements().asScala.map { r =>
          Claim(quote, r.get("term").asText, r.get("negated").asBoolean)
        }
      }
    }.toEither.left.map(_ => "unreadable answer")

  /** Keeps the claims that are quoted in the section and name a FAERS term; one row per term, negated only
    * when every accepted claim of it is.
    */
  def check(section: LabelSection, reply: Reply, costUsd: Double, terms: Trie): SectionReading = {
    def failed(why: String) = SectionReading(Nil, 0, Nil, Nil, Some(why), costUsd)
    if (reply.stopReason != "end_turn") failed(reply.stopReason)
    else
      parse(reply.text) match {
        case Left(why)     => failed(why)
        case Right(claims) =>
          val located = claims.map(c => c -> QuoteCheck.find(section.text, c.quote))
          val unsupported = located.collect { case (c, None) => c }
          val named = located.collect { case (c, Some(span)) =>
            (c, span, terms.lookup(Normalizer.key(c.name)))
          }
          val accepted = named
            .collect { case (c, (start, end), Some(term)) =>
              Accepted(
                section.setId,
                section.version,
                section.loinc,
                term,
                c.negated,
                start,
                end,
                section.text.substring(start, end)
              )
            }
            .groupBy(_.term)
            .values
            .map(group => group.minBy(a => (a.negated, a.startOffset)))
            .toSeq
            .sortBy(a => (a.startOffset, a.term))
          SectionReading(
            accepted,
            claims.size,
            unsupported,
            named.collect { case (c, _, None) => c.name },
            None,
            costUsd
          )
      }
  }
}

/** Asks the model about a section once per cache key, within the spending limit. */
final class SecondReader(
    model: ReaderModel,
    effort: String,
    client: () => ModelClient,
    cache: ResponseCache,
    ledger: SpendLedger,
    terms: Trie
) {

  val MaxTokens: Long = 32000L

  private lazy val connected = client()

  def key(s: LabelSection): CacheKey =
    CacheKey(s.setId, s.version, s.loinc, model.id, effort, Prompt.Version, CacheKey.hash(s.text))

  def isCached(s: LabelSection): Boolean = cache.get(key(s)).isDefined

  def readAt(s: LabelSection): Option[Instant] = cache.writtenAt(key(s))

  /** More than the request can cost: two characters per input token and the whole output allowance. */
  def worstCost(s: LabelSection): Double =
    model.cost((Prompt.system.length + Prompt.schema.length + s.text.length) / 2 + 500, MaxTokens)

  def read(s: LabelSection): SectionReading = {
    val k = key(s)
    val reply = cache.get(k).getOrElse(ask(s, k))
    SecondReader.check(s, reply, model.cost(reply.inputTokens, reply.outputTokens), terms)
  }

  private def ask(s: LabelSection, k: CacheKey): Reply = {
    val what = s"${k.model} ${k.setId} v${k.version} ${k.loinc}"
    val request = Request(model, effort, Prompt.system, Prompt.user(s.loinc, s.text), MaxTokens)
    val connection = connected
    val id = ledger.reserve(worstCost(s), what)
    val reply =
      try connection.ask(request)
      catch {
        case e: NotBilled =>
          ledger.settle(id, 0.0, what)
          throw e
      }
    cache.put(k, reply)
    ledger.settle(id, model.cost(reply.inputTokens, reply.outputTokens), what)
    reply
  }
}
