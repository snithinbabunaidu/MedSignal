package medsignal.labeltext.second

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.util.Using

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.helpers.MessageAccumulator
import com.anthropic.models.messages.{JsonOutputFormat, MessageCreateParams, OutputConfig}
import com.fasterxml.jackson.databind.ObjectMapper

/** A model and its list price in US dollars per million tokens (prompts up to 100,000 tokens). */
final case class ReaderModel(id: String, inputPrice: Double, outputPrice: Double) {

  def cost(inputTokens: Long, outputTokens: Long): Double =
    (inputTokens * inputPrice + outputTokens * outputPrice) / 1e6
}

object ReaderModel {
  val Haiku: ReaderModel = ReaderModel("claude-haiku-5-5", 0.10, 0.50)
  val Sonnet: ReaderModel = ReaderModel("claude-sonnet-5-6", 2.00, 10.00)

  val all: Seq[ReaderModel] = Seq(Haiku, Sonnet)

  def byName(name: String): Option[ReaderModel] =
    name match {
      case "haiku"  => Some(Haiku)
      case "sonnet" => Some(Sonnet)
      case id       => all.find(_.id == id)
    }
}

final case class Request(model: ReaderModel, effort: String, system: String, user: String, maxTokens: Long)

/** An answer as billed. `inputTokens` includes cached input. */
final case class Reply(text: String, stopReason: String, inputTokens: Long, outputTokens: Long)

/** The request was refused by the API before any model work, so it cost nothing. */
final class NotBilled(cause: Throwable) extends RuntimeException(cause.getMessage, cause)

trait ModelClient {
  def ask(request: Request): Reply
}

/** The Messages API through the official SDK. The credential comes from the environment. */
final class AnthropicModelClient extends ModelClient {

  private val client = AnthropicOkHttpClient.fromEnv()
  private val json = new ObjectMapper()

  def ask(request: Request): Reply = {
    val schema = JsonOutputFormat.Schema.builder()
    json.readTree(Prompt.schema).fields().asScala.foreach { e =>
      schema.putAdditionalProperty(e.getKey, JsonValue.fromJsonNode(e.getValue))
    }
    val params = MessageCreateParams
      .builder()
      .model(request.model.id)
      .maxTokens(request.maxTokens)
      .system(request.system)
      .addUserMessage(request.user)
      .outputConfig(
        OutputConfig
          .builder()
          .effort(OutputConfig.Effort.of(request.effort))
          .format(JsonOutputFormat.builder().schema(schema.build()).build())
          .build()
      )
      .build()
    val accumulator = MessageAccumulator.create()
    try
      Using.resource(client.messages().createStreaming(params)) { response =>
        response.stream().forEach(event => { accumulator.accumulate(event); () })
      }
    catch {
      case e: AnthropicServiceException if e.statusCode() >= 400 && e.statusCode() < 500 =>
        throw new NotBilled(e)
    }
    val message = accumulator.message()
    val usage = message.usage()
    val input = usage.inputTokens() +
      usage.cacheCreationInputTokens().toScala.fold(0L)(_.longValue) +
      usage.cacheReadInputTokens().toScala.fold(0L)(_.longValue)
    Reply(
      message.content().asScala.flatMap(_.text().toScala).map(_.text()).mkString,
      message.stopReason().toScala.fold("unknown")(_.asString()),
      input,
      usage.outputTokens()
    )
  }
}
