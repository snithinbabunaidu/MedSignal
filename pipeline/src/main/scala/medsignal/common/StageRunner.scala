package medsignal.common

import scala.util.Try

import com.typesafe.config.ConfigFactory

/** Runs one stage, times it and records its metrics. The orchestrator calls `run` for every stage; `main`
  * runs a single stage by name, which is how a stage is run before the orchestrator exists.
  */
object StageRunner {

  /** If the stage throws, nothing is recorded and the exception propagates. */
  def run(stage: Stage, ctx: RunContext): StageResult = {
    val started = System.nanoTime()
    val result = stage.run(ctx)
    val durationMs = (System.nanoTime() - started) / 1000000L
    RunMetrics.record(
      stage.name,
      result.rowsIn,
      result.rowsOut,
      result.rowsRejected,
      durationMs,
      result.newestSourceDate
    )
    result
  }

  /** Finds classpath resource `<folder>/<stageName>.conf`, reads `class` and creates the stage. */
  def load(stageName: String, folder: String = "stages"): Either[String, Stage] = {
    val resource = s"$folder/$stageName.conf"
    for {
      url <- Option(getClass.getClassLoader.getResource(resource))
        .toRight(s"no stage file $resource on the classpath")
      className <- Try(ConfigFactory.parseURL(url).getString("class")).toEither.left
        .map(e => s"$resource: ${e.getMessage}")
      instance <- Try(Class.forName(className).getDeclaredConstructor().newInstance()).toEither.left
        .map(e => s"$resource: cannot create $className (${e.getClass.getSimpleName}: ${e.getMessage})")
      stage <- instance match {
        case stage: Stage => Right(stage)
        case _            => Left(s"$resource: $className is not a Stage")
      }
    } yield stage
  }

  final case class Arguments(stageName: String, cadence: Cadence, asOfQuarter: Option[String])

  private val usage =
    "usage: StageRunner <stage name> [--cadence daily|weekly|quarterly|full] [--as-of 2024Q3]"

  /** `<stage name> [--cadence full] [--as-of 2024Q3]`. The cadence defaults to `full`. */
  def parseArguments(args: Seq[String]): Either[String, Arguments] = {
    def options(rest: Seq[String], parsed: Arguments): Either[String, Arguments] = rest match {
      case Seq()                              => Right(parsed)
      case Seq("--cadence", value, tail @ _*) =>
        Cadence.parse(value).flatMap(c => options(tail, parsed.copy(cadence = c)))
      case Seq("--as-of", value, tail @ _*) => options(tail, parsed.copy(asOfQuarter = Some(value)))
      case Seq(other, _*)                   => Left(s"unexpected argument '$other'\n$usage")
    }
    args match {
      case Seq(name, rest @ _*) if !name.startsWith("--") =>
        options(rest, Arguments(name, Cadence.Full, None))
      case _ => Left(usage)
    }
  }

  /** `sbt "pipeline/runMain medsignal.common.StageRunner <stage name> [--cadence full] [--as-of 2024Q3]"` */
  def main(args: Array[String]): Unit = {
    val outcome: Either[String, StageResult] = for {
      arguments <- parseArguments(args.toSeq)
      stage <- load(arguments.stageName)
      result <- runOnce(stage, arguments)
    } yield result

    outcome match {
      case Right(result) => println(s"${args.headOption.getOrElse("")}: $result")
      case Left(message) =>
        System.err.println(message)
        sys.exit(1)
    }
  }

  private def runOnce(stage: Stage, arguments: Arguments): Either[String, StageResult] = {
    val spark = SparkSessions.create(s"medsignal ${stage.name}")
    try {
      val ctx = RunContext.start(spark, arguments.cadence, arguments.asOfQuarter)
      Step.of(stage).run(ctx).left.map(e => s"${e.stage} failed: ${e.message}")
    } finally spark.stop()
  }
}
