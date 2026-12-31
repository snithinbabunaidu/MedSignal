package medsignal.signals.flags

import medsignal.clean.casedetail.{CaseDrug, CaseReaction, LargeJoins}
import medsignal.clean.caseprofile.{CaseProfile, CaseProfileStage}
import medsignal.common.{Cadence, Delta, RunContext, Settings, Stage, StageResult, Tables}
import medsignal.signals.group.TermGroups
import medsignal.signals.signal.{Signal, SignalStage}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.expressions.Window
import org.apache.spark.sql.functions.{broadcast, col, collect_set, count, lit, row_number, size}
import org.slf4j.LoggerFactory

/** Flags the signals of `results.Signal` whose cases come from one sender, or are near copies of each other.
  * Set-aside cases are left out, as they are from the counts.
  */
final class PairFlagStage extends Stage {

  import PairFlagStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Full)

  def run(ctx: RunContext): StageResult = LargeJoins(ctx.spark) {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val config = Settings.config
    val minDrugs = config.getLong("medsignal.signals.setAside.minDrugs")
    val signals = Delta.read[Signal](SignalStage.Path)
    val flags = build(
      signals,
      Delta.read[CaseDrug](Tables.clean("case_drug")),
      TermGroups.load().apply(Delta.read[CaseReaction](Tables.clean("case_reaction"))),
      Delta.readOrEmpty[CaseProfile](CaseProfileStage.Path),
      minDrugs,
      settings
    )
    Delta.overwrite(flags.coalesce(1), Path)
    val written = Delta.read[PairFlag](Path)
    val bySender = written.filter(col("singleSender").isNotNull).count()
    val byCopies = written.filter(col("copyShare").isNotNull).count()
    val total = written.count()
    log.info(s"$Name: $total signals flagged: $bySender single sender, $byCopies near copies")
    StageResult(signals.count(), total, 0L)
  }
}

object PairFlagStage {

  val Name: String = "signals.flags"

  def Path: String = Tables.results("PairFlag")

  private val log = LoggerFactory.getLogger(classOf[PairFlagStage])

  def settings: FlagSettings = {
    val c = Settings.config.getConfig("medsignal.signals.flags")
    FlagSettings(
      minCases = c.getLong("minCases"),
      senderShare = c.getDouble("senderShare"),
      minReactions = c.getInt("copies.minReactions"),
      similarity = c.getDouble("copies.similarity"),
      copyShare = c.getDouble("copies.share"),
      sample = c.getInt("copies.sample")
    )
  }

  def build(
      signals: Dataset[Signal],
      drugs: Dataset[CaseDrug],
      reactions: Dataset[CaseReaction],
      profiles: Dataset[CaseProfile],
      minDrugs: Long,
      s: FlagSettings
  ): Dataset[PairFlag] = {
    val spark = signals.sparkSession
    import spark.implicits._

    val keys = broadcast(signals.filter(col("a") >= s.minCases).select(col("rxcui"), col("term"), col("a")))
    val aside = profiles.filter(col("drugs") >= minDrugs).select(col("caseid"))
    // every case of every flaggable signal
    val pairCases = reactions
      .toDF()
      .join(broadcast(keys.select(col("term")).distinct()), "term")
      .join(drugs.select(col("caseid"), col("rxcui")), "caseid")
      .join(keys, Seq("rxcui", "term"))
      .join(aside, Seq("caseid"), "left_anti")
      .persist()

    val topSender = Window.partitionBy("rxcui", "term").orderBy(col("n").desc, col("sender"))
    val senders = pairCases
      .join(profiles.filter(col("sender").isNotNull).select(col("caseid"), col("sender")), "caseid")
      .groupBy(col("rxcui"), col("term"), col("a"), col("sender"))
      .agg(count(lit(1)).as("n"))
      .withColumn("position", row_number().over(topSender))
      .filter(col("position") === 1 && col("n") >= col("a") * s.senderShare)
      .select(col("rxcui"), col("term"), col("sender").as("singleSender"))

    val longLists = reactions
      .toDF()
      .join(pairCases.select(col("caseid")).distinct(), Seq("caseid"), "left_semi")
      .groupBy(col("caseid"))
      .agg(collect_set(col("term")).as("terms"))
      .filter(size(col("terms")) >= s.minReactions)
    val candidates = pairCases.join(longLists, "caseid")
    // only a pair most of whose cases have a long list can be mostly copies
    val possible = candidates
      .groupBy(col("rxcui"), col("term"), col("a"))
      .agg(count(lit(1)).as("long"))
      .filter(col("long") >= col("a") * s.copyShare && col("long") >= s.minCases)
      .select(col("rxcui"), col("term"))
    val first = Window.partitionBy("rxcui", "term").orderBy(col("caseid"))
    val copies = candidates
      .join(broadcast(possible), Seq("rxcui", "term"), "left_semi")
      .withColumn("position", row_number().over(first))
      .withColumn("long", count(lit(1)).over(Window.partitionBy("rxcui", "term")))
      .filter(col("position") <= s.sample)
      .select(col("rxcui"), col("term"), col("a"), col("long"), col("terms"))
      .as[(String, String, Long, Long, Seq[String])]
      .groupByKey(r => (r._1, r._2))
      .flatMapGroups { (key, rows) =>
        val all = rows.toVector
        val (a, long) = (all.head._3, all.head._4)
        val largest = NearCopies.largestGroup(all.map(_._5.toSet), s.similarity)
        // a sample stands for all the long lists of the pair
        val share = largest.toDouble / all.size * long / a
        if (largest >= s.minCases && share >= s.copyShare) Some((key._1, key._2, math.min(share, 1.0)))
        else None
      }
      .toDF("rxcui", "term", "copyShare")

    val flags = senders.join(copies, Seq("rxcui", "term"), "full_outer").as[PairFlag].localCheckpoint()
    pairCases.unpersist()
    flags
  }
}
