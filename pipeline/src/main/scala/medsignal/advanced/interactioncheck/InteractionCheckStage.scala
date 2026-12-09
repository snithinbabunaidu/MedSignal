package medsignal.advanced.interactioncheck

import com.typesafe.config.Config
import medsignal.advanced.interactions.{InteractionSettings, InteractionSignal, InteractionStage}
import medsignal.clean.labels.LabelVersion
import medsignal.common.{Cadence, Delta, RunContext, Settings, Stage, StageResult, Tables}
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.SparkSession
import org.slf4j.LoggerFactory

/** The settings of `conf.d/V5.conf`. */
final case class InteractionCheckSettings(topN: Int, randomPairs: Int, seed: Long)

object InteractionCheckSettings {
  def load(config: Config): InteractionCheckSettings =
    InteractionCheckSettings(
      config.getInt("medsignal.interactioncheck.topN"),
      config.getInt("medsignal.interactioncheck.randomPairs"),
      config.getLong("medsignal.interactioncheck.seed")
    )
}

/** All three samples and their summaries. */
final case class CheckRun(rows: Seq[InteractionCheck], summaries: Seq[CheckSummary])

/** Checks the top interaction pairs of V4, and two random samples, against the drug interactions sections of
  * the drugs' reference labels; writes `results.InteractionCheck`. An evaluation job: it does nothing unless
  * `medsignal.evaluation.enabled` is true.
  */
final class InteractionCheckStage extends Stage {

  import InteractionCheckStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult =
    if (!InteractionSettings.evaluationEnabled(Settings.config)) {
      log.info(s"$Name: skipped, medsignal.evaluation.enabled is not true")
      StageResult(0L, 0L, 0L)
    } else {
      implicit val spark: SparkSession = ctx.spark
      import spark.implicits._
      val done = build(InteractionCheckSettings.load(Settings.config))
      Delta.overwrite(done.rows.toDS().coalesce(1), Path)
      report(done.summaries).foreach(line => log.info(s"$Name: $line"))
      StageResult(done.rows.size.toLong, done.rows.size.toLong, 0L)
    }
}

object InteractionCheckStage {

  val Name: String = "advanced.interactioncheck"

  def Path: String = Tables.results("InteractionCheck")

  private val log = LoggerFactory.getLogger(classOf[InteractionCheckStage])

  /** Samples the pairs and decides them; writes nothing. */
  def build(settings: InteractionCheckSettings)(implicit spark: SparkSession): CheckRun = {
    import spark.implicits._
    val signals = Delta.read[InteractionSignal](InteractionStage.Path)
    val formulary = Delta.read[FormularyDrug](Tables.raw("formulary")).collect().toSeq
    val text = InteractionValidation.textByRxcui(
      Delta.read[LabelSection](Tables.raw("label_section")),
      Delta.read[LabelVersion](Tables.clean("label_version"))
    )
    val top = PairSamples.top(signals, settings.topN)
    val exclude = top.toSet
    val samples = Seq(
      InteractionCheck.Top -> top,
      InteractionCheck.RandomFormulary ->
        PairSamples.randomFormulary(formulary.map(_.rxcui), settings.randomPairs, settings.seed, exclude),
      InteractionCheck.RandomCoReported ->
        PairSamples.randomCoReported(signals, settings.randomPairs, settings.seed, exclude)
    )
    val checked = samples.map { case (sample, pairs) =>
      sample -> InteractionValidation.check(sample, pairs, text, formulary)
    }
    CheckRun(checked.flatMap(_._2), checked.map { case (s, rows) => InteractionValidation.summary(s, rows) })
  }

  /** One line per sample, then the two ratios. */
  def report(summaries: Seq[CheckSummary]): Seq[String] = {
    def pct(x: Double): String = f"${x * 100}%.1f%%"
    val lines = summaries.map { s =>
      val interval = InteractionValidation
        .wilson(s.confirmed, s.checkable)
        .map(w => s" (95% CI ${pct(w.low)} to ${pct(w.high)})")
        .getOrElse("")
      s"${s.sample}: ${s.pairs} pairs, ${s.checkable} checkable, ${s.confirmed} confirmed, " +
        s"rate ${s.rate.map(pct).getOrElse("undefined")}$interval, " +
        s"class or name ${s.classOrNameRate.map(pct).getOrElse("undefined")}"
    }
    val bySample = summaries.map(s => s.sample -> s).toMap
    val ratios = for {
      top <- bySample.get(InteractionCheck.Top).toSeq
      other <- Seq(InteractionCheck.RandomFormulary, InteractionCheck.RandomCoReported).flatMap(bySample.get)
    } yield {
      val r = InteractionValidation.ratio(top, other).fold(identity, x => f"$x%.2f")
      s"ratio top / ${other.sample}: $r"
    }
    lines ++ ratios
  }
}
