package medsignal.signals.signal

import medsignal.clean.casedetail.{CaseIndication, LargeJoins}
import medsignal.signals.group.TermGroups
import medsignal.common.{Cadence, Delta, RunContext, Settings, SparkSessions, Stage, StageResult, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.counts.{
  AdverseEventStat,
  DrugQuarterTotal,
  EventCountsStage,
  QuarterTotal,
  ReactionQuarterTotal
}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.col
import org.slf4j.LoggerFactory

/** Rebuilds results `Signal` in full: every formulary drug and reaction that passes the screen.
  *
  * The label and triage columns are always written with their defaults (`no_label`, `open`); the stages that
  * own them run after this one and put their values back. This stage does not read the previous table.
  */
final class SignalStage extends Stage {

  import SignalStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult = LargeJoins(ctx.spark)(build(ctx.spark))

  private def build(implicit spark: SparkSession): StageResult = {
    import spark.implicits._
    val settings = SignalSettings.load(Settings.config)
    val pairs = pairTables.persist()
    try {
      val built = pairs.count()
      val extreme = pairs.filter(p => SignalBuilder.isExtreme(p, settings)).count()
      Delta.overwrite(signals(pairs, settings).coalesce(4), Path)
      val written = Delta.read[Signal](Path).count()
      log.info(
        s"$Name: $built pair tables, $written signals; $extreme pairs with at least ${settings.minCases} " +
          "cases left out because their odds ratio is not defined"
      )
      StageResult(built, written, 0L)
    } finally {
      pairs.unpersist()
      ()
    }
  }
}

object SignalStage {

  val Name: String = "signals.signal"

  def Path: String = Tables.results("Signal")

  private val log = LoggerFactory.getLogger(classOf[SignalStage])

  /** The first quarter of the loaded FAERS files, `medsignal.faers.firstQuarter`. */
  def firstQuarter: String = Settings.string("medsignal.faers.firstQuarter", "2014Q3")

  def pairTables(implicit spark: SparkSession): Dataset[PairTable] = {
    import spark.implicits._
    PairTables.build(
      Delta.read[AdverseEventStat](EventCountsStage.StatsPath),
      Delta.read[DrugQuarterTotal](EventCountsStage.DrugTotalsPath),
      Delta.read[ReactionQuarterTotal](EventCountsStage.ReactionTotalsPath),
      Delta.read[QuarterTotal](EventCountsStage.QuarterTotalsPath),
      Delta.read[FormularyDrug](Tables.raw("formulary"))
    )
  }

  def signals(pairs: Dataset[PairTable], settings: SignalSettings)(implicit
      spark: SparkSession
  ): Dataset[Signal] = {
    import spark.implicits._
    SignalBuilder.build(
      pairs,
      Delta.read[AdverseEventStat](EventCountsStage.StatsPath),
      Delta.read[DrugQuarterTotal](EventCountsStage.DrugTotalsPath),
      Delta.read[ReactionQuarterTotal](EventCountsStage.ReactionTotalsPath),
      Delta.read[QuarterTotal](EventCountsStage.QuarterTotalsPath),
      TermGroups.load().apply(Delta.read[CaseIndication](Tables.clean("case_indication"))),
      settings,
      firstQuarter
    )
  }

  private def row(s: Signal, name: String): String =
    f"| $name | ${s.term} | ${s.a} | ${s.b} | ${s.c} | ${s.d} | ${s.prr}%.2f | ${s.chiSquare}%.1f | ${s.ror}%.2f | " +
      f"${s.rorLower}%.2f | ${s.rorUpper}%.2f | ${s.seriousShare}%.3f | ${s.growth4q}%.3f | ${s.score}%.2f | " +
      s"${s.firstFlaggedQuarter.getOrElse("")} | ${s.indicationFlag} | ${s.spikeFlag} |"

  private val header = Seq(
    "| Drug | Term | a | b | c | d | PRR | Chi-square | ROR | ROR lower | ROR upper | Serious share | Growth | Score | First flagged | Indication | Spike |",
    "|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|"
  )

  /** `sbt "pipeline/runMain medsignal.signals.signal.SignalStage"` prints what `docs/results/G3.md` reports
    * about the stored table.
    */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal signals.signal measurements")
    try {
      import spark.implicits._
      val settings = SignalSettings.load(Settings.config)
      val names =
        Delta.read[FormularyDrug](Tables.raw("formulary")).collect().map(f => f.rxcui -> f.ingredient).toMap
      def named(s: Signal): String = names.getOrElse(s.rxcui, s.rxcui)
      val pairs = pairTables.persist()
      val all = Delta.read[Signal](Path).collect().toSeq
      val extreme = pairs.filter(p => SignalBuilder.isExtreme(p, settings)).collect().toSeq
      val sglt2 = Set("canagliflozin", "dapagliflozin", "empagliflozin")
      val ranked = all.sortBy(-_.score).zipWithIndex.map { case (s, i) => (s, i + 1) }
      val lines = Seq(
        s"pair tables: ${pairs.count()}",
        s"pairs with a >= ${settings.minCases}: ${pairs.filter(col("a") >= settings.minCases).count()}",
        s"signals: ${all.length}",
        s"  drugs with a signal: ${all.map(_.rxcui).distinct.length}; terms: ${all.map(_.term).distinct.length}",
        s"  with indicationFlag: ${all.count(_.indicationFlag)}; with spikeFlag: ${all.count(_.spikeFlag)}",
        s"  first flagged in ${firstQuarter}: ${all.count(_.firstFlaggedQuarter.contains(firstQuarter))}; " +
          s"never by the running counts: ${all.count(_.firstFlaggedQuarter.isEmpty)}",
        s"pairs left out with b == 0 or c == 0: ${extreme.length}"
      ) ++ extreme.map(p =>
        s"  ${names.getOrElse(p.rxcui, p.rxcui)} | ${p.term} | a=${p.a} b=${p.b} c=${p.c} d=${p.d}"
      ) ++
        Seq("", "top 20 by score") ++ header ++ all.sortBy(-_.score).take(20).map(s => row(s, named(s))) ++
        Seq("", "SGLT2 inhibitors and ketoacidosis") ++ header ++
        ranked
          .filter { case (s, _) => sglt2(named(s)) && s.term.contains("KETOACIDOSIS") }
          .sortBy { case (s, _) => (named(s), s.term) }
          .map { case (s, rank) => row(s, named(s)) + s" rank $rank of ${all.length}" } ++
        Seq(
          "",
          s"signals with c below 20: ${all.count(_.c < 20L)}; among the top 100 by score: " +
            s"${ranked.take(100).count(_._1.c < 20L)}",
          s"signals with a of at least 100: ${all.count(_.a >= 100L)}"
        )
      println(lines.mkString("\n"))
    } finally spark.stop()
  }
}
