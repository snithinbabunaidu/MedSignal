package medsignal.advanced.exposure

import medsignal.clean.casedetail.{CaseDrug, CaseReaction, LargeJoins}
import medsignal.clean.cases.Case
import medsignal.common.{Cadence, Delta, RunContext, Settings, SparkSessions, Stage, StageResult, Tables}
import medsignal.identity.{DrugIdentity, DrugNames, DrugXref}
import medsignal.raw.partd.PartDDrug
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.sum
import org.slf4j.LoggerFactory

/** What one run read and wrote. */
final case class ExposureRun(
    partdRows: Long,
    coverage: NameCoverage,
    drugYears: Long,
    exposureRows: Long,
    signalExposureRows: Long
)

/** Writes results `Exposure` and `SignalExposure`: reports per 100,000 Medicare Part D claims for each drug
  * and for each signal. A phase 6 job: it does nothing unless `medsignal.evaluation.enabled` is true.
  *
  * Both tables are rebuilt in full. Generic names that do not resolve are counted in `rowsRejected`, not
  * written as rejects.
  */
final class ExposureStage extends Stage {

  import ExposureStage._

  val name: String = Name

  val cadences: Set[Cadence] = Set(Cadence.Quarterly, Cadence.Full)

  def run(ctx: RunContext): StageResult =
    if (!evaluationEnabled) {
      log.info(s"$Name: skipped, medsignal.evaluation.enabled is not true")
      StageResult(0L, 0L, 0L)
    } else {
      val done = build(ctx.spark)
      val c = done.coverage
      log.info(
        s"$Name: ${done.partdRows} Part D rows; ${c.resolvedNames} of ${c.names} generic names resolved, " +
          s"holding ${c.resolvedClaims} of ${c.claims} claims; ${done.drugYears} drug years with claims; " +
          s"${done.exposureRows} Exposure rows, ${done.signalExposureRows} SignalExposure rows"
      )
      StageResult(done.partdRows, done.exposureRows + done.signalExposureRows, c.unresolvedNames)
    }
}

object ExposureStage {

  val Name: String = "advanced.exposure"

  def ExposurePath: String = Tables.results("Exposure")

  def SignalExposurePath: String = Tables.results("SignalExposure")

  private val log = LoggerFactory.getLogger(classOf[ExposureStage])

  /** `medsignal.exposure.minClaims`: below it a drug year has no rate. */
  def minClaims: Long = Settings.int("medsignal.exposure.minClaims", 1000).toLong

  /** `medsignal.evaluation.enabled`, the switch of the phase 6 stages. */
  def evaluationEnabled: Boolean = {
    val key = "medsignal.evaluation.enabled"
    val config = Settings.config
    config.hasPath(key) && config.getBoolean(key)
  }

  /** Resolves the Part D names first, with the session's own settings, so that the few rows appended to
    * `clean.drug_xref` are not spread over many files; only the joins over the case tables run with
    * `LargeJoins`.
    */
  def build(implicit spark: SparkSession): ExposureRun = {
    import spark.implicits._
    val partd = Delta.read[PartDDrug](Tables.raw("partd_drug"))
    val xref = ClaimsByDrug.resolve(partd).persist()
    val claims = ClaimsByDrug.claims(partd, xref).persist()
    try {
      val cases = Delta.read[Case](Tables.clean("case"))
      val caseDrug = Delta.read[CaseDrug](Tables.clean("case_drug"))
      val signals = Delta.read[Signal](Tables.results("Signal")).select($"rxcui", $"term").as[DrugTerm]
      LargeJoins(spark) {
        Delta.overwrite(ExposureRates.byDrug(cases, caseDrug, claims, minClaims).repartition(1), ExposurePath)
        Delta.overwrite(
          ExposureRates
            .bySignal(
              cases,
              caseDrug,
              Delta.read[CaseReaction](Tables.clean("case_reaction")),
              signals,
              claims,
              minClaims
            )
            .repartition(1),
          SignalExposurePath
        )
      }
      ExposureRun(
        partd.count(),
        ClaimsByDrug.coverage(partd, xref),
        claims.count(),
        Delta.read[Exposure](ExposurePath).count(),
        Delta.read[SignalExposure](SignalExposurePath).count()
      )
    } finally {
      claims.unpersist()
      xref.unpersist()
      ()
    }
  }

  private def shown(x: Option[Double]): String = x.map(v => f"$v%.2f").getOrElse("")

  private def ranks[K](rows: Seq[(K, Double)]): Map[K, Int] =
    rows.sortBy(-_._2).zipWithIndex.map { case ((key, _), i) => key -> (i + 1) }.toMap

  /** `sbt "pipeline/runMain medsignal.advanced.exposure.ExposureStage"` prints what `docs/results/V8.md`
    * reports about the stored tables. It reads only; it does not resolve names.
    */
  def main(args: Array[String]): Unit = {
    implicit val spark: SparkSession = SparkSessions.create("medsignal advanced.exposure measurements")
    try {
      import spark.implicits._
      val partd = Delta.read[PartDDrug](Tables.raw("partd_drug"))
      val xref = Delta.read[DrugXref](DrugIdentity.path)
      val coverage = ClaimsByDrug.coverage(partd, xref)
      val claims = ClaimsByDrug.claims(partd, xref).collect().toSeq
      val formulary = Delta.read[FormularyDrug](Tables.raw("formulary")).collect().toSeq
      val names = formulary.map(f => f.rxcui -> f.ingredient).toMap
      def named(rxcui: String): String = names.getOrElse(rxcui, rxcui)
      val exposure = Delta.read[Exposure](ExposurePath).collect().toSeq
      val bySignal = Delta.read[SignalExposure](SignalExposurePath).collect().toSeq
      val signals = Delta.read[Signal](Tables.results("Signal")).collect().toSeq
      val claimsOf = claims.map(c => (c.rxcui, c.year) -> c.totalClaims).toMap
      val years = partd.select($"year").distinct().as[Int].collect().toSeq.sorted
      val unresolved = partd
        .map(p => (DrugNames.key(p.genericName), p.totalClaims))
        .toDF("rawName", "claims")
        .groupBy($"rawName")
        .agg(sum($"claims").as("claims"))
        .join(xref.filter($"rxcui".isNotNull).select($"rawName").distinct(), Seq("rawName"), "left_anti")
        .orderBy($"claims".desc, $"rawName")
        .limit(15)
        .as[(String, Long)]
        .collect()
        .toSeq

      val listed = formulary.map(_.rxcui).toSet
      val withRate = exposure.filter(_.reportsPer100kClaims.isDefined).map(_.rxcui).toSet
      val withRow = exposure.map(_.rxcui).toSet
      val withClaims = claims.map(_.rxcui).toSet
      val perYear = years.map { y =>
        val rows = exposure.filter(_.year == y)
        val signalRows = bySignal.filter(_.year == y)
        s"| $y | ${partd.filter($"year" === y).count()} | ${claims.count(_.year == y)} | ${rows.length} | " +
          s"${rows.count(_.reportsPer100kClaims.isDefined)} | ${signalRows.length} | " +
          s"${signalRows.count(_.reportsPer100kClaims.isDefined)} |"
      }
      val head = Seq(
        s"Part D years: ${years.mkString(", ")}; rows: ${partd.count()}",
        s"generic names: ${coverage.names}; resolved: ${coverage.resolvedNames}; " +
          s"claims: ${coverage.claims}; resolved claims: ${coverage.resolvedClaims}",
        s"drug years with claims: ${claims.length}; ingredients with claims: ${withClaims.size}",
        s"minClaims: $minClaims; drug years below it: ${claims.count(_.totalClaims < minClaims)}",
        s"Exposure rows: ${exposure.length}; with a rate: ${exposure.count(_.reportsPer100kClaims.isDefined)}; " +
          s"drugs: ${withRow.size}",
        s"formulary drugs: ${listed.size}; with a rate in some year: ${(listed & withRate).size}; " +
          s"with a row but never a rate: ${((listed & withRow) -- withRate).size}; " +
          s"with claims but no row: ${((listed & withClaims) -- withRow).size}; " +
          s"without Part D claims: ${(listed -- withClaims).size}",
        s"formulary drugs without Part D claims: ${(listed -- withClaims).toSeq.map(named).sorted.mkString(", ")}",
        s"signals: ${signals.length}; SignalExposure rows: ${bySignal.length}; with a rate: " +
          s"${bySignal.count(_.reportsPer100kClaims.isDefined)}; signals with a row: " +
          s"${bySignal.map(s => (s.rxcui, s.term)).distinct.length}",
        s"repeated keys: Exposure ${exposure.length - exposure.map(e => (e.rxcui, e.year)).distinct.length}; " +
          s"SignalExposure ${bySignal.length - bySignal.map(s => (s.rxcui, s.term, s.year)).distinct.length}",
        "unresolved generic names with the most claims: " +
          unresolved.map { case (name, n) => s"$name ($n)" }.mkString("; "),
        "",
        "| Year | Part D rows | Drug years | Exposure rows | with a rate | SignalExposure rows | with a rate |",
        "|---|---|---|---|---|---|---|"
      ) ++ perYear

      val tables = bySignal.map(_.year).maxOption.toSeq.flatMap { latest =>
        val inYear = bySignal.filter(_.year == latest)
        val rateOf = inYear.flatMap(s => s.reportsPer100kClaims.map(r => (s.rxcui, s.term) -> r)).toMap
        val rateRank = ranks(rateOf.toSeq)
        val scoreRank = ranks(signals.map(s => (s.rxcui, s.term) -> s.score))
        val byKey = signals.map(s => (s.rxcui, s.term) -> s).toMap
        def reports(key: (String, String)): String =
          (for {
            r <- rateOf.get(key)
            c <- claimsOf.get((key._1, latest))
          } yield math.round(r * c / ExposureRates.Per).toString).getOrElse("")
        def line(key: (String, String)): String = {
          val s = byKey.get(key)
          s"| ${scoreRank.get(key).map(_.toString).getOrElse("")} | ${rateRank.get(key).map(_.toString).getOrElse("")} | " +
            s"${named(key._1)} | ${key._2} | ${s.map(_.a.toString).getOrElse("")} | ${shown(s.map(_.score))} | " +
            s"${reports(key)} | ${claimsOf.get((key._1, latest)).map(_.toString).getOrElse("")} | " +
            s"${shown(rateOf.get(key))} |"
        }
        val header = Seq(
          s"| Rank by score | Rank by rate | Drug | Term | Cases, all years | Score | Cases in $latest | " +
            s"Claims in $latest | Reports per 100k claims |",
          "|---|---|---|---|---|---|---|---|---|"
        )
        val topByScore = signals.sortBy(-_.score).take(20).map(s => (s.rxcui, s.term))
        val topByRate = rateOf.toSeq.sortBy(-_._2).take(20).map(_._1)
        val large = rateOf.toSeq
          .filter { case ((rxcui, _), _) => claimsOf.get((rxcui, latest)).exists(_ >= 100000L) }
          .sortBy(-_._2)
          .take(20)
          .map(_._1)
        Seq(
          "",
          s"latest common year: $latest; signals with a rate in it: ${rateOf.size}; " +
            s"of the top 100 by score: ${signals.sortBy(-_.score).take(100).count(s => rateOf.contains((s.rxcui, s.term)))}",
          "",
          "top 20 by score"
        ) ++ header ++ topByScore.map(line) ++
          Seq("", s"top 20 by rate in $latest") ++ header ++ topByRate.map(line) ++
          Seq("", s"top 20 by rate in $latest, drugs with at least 100,000 claims") ++ header ++ large.map(
            line
          )
      }
      println((head ++ tables).mkString("\n"))
    } finally spark.stop()
  }
}
