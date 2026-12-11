package medsignal.advanced.ranking

import com.typesafe.config.ConfigFactory
import medsignal.advanced.interactions.InteractionSignal
import medsignal.backtest.asof.{AsOfStage, SignalHistory}
import medsignal.common.{Cadence, Delta, Settings, SparkTestSession, StageResult, Tables}
import medsignal.run.StageRegistry
import org.apache.spark.sql.DataFrame
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class RankersSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import RankingFixture._
  import spark.implicits._

  private val (trainRows, testRows) = Separable.partition(_.quarter == "2016Q1")

  private lazy val train: DataFrame = {
    val positives = trainRows.count(_.label > 0.5).toLong
    val weight = Rankers.positiveWeight(positives, trainRows.length.toLong - positives).getOrElse(1.0)
    Rankers.weighted(trainRows.toDF(), weight)
  }

  private val prevalence: Double = testRows.count(_.label > 0.5).toDouble / testRows.length.toDouble

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    Delta.overwrite(Formulary.toDS(), Tables.raw("formulary"))
    Delta.overwrite(Warnings.toDS(), Tables.raw("fda_warning"))
  }

  /** Overwrites the quarters the rows are in and keeps the others, so the tests below store the history
    * without the test positive first and add its quarter afterwards.
    */
  private def store(history: Seq[SignalHistory]): Unit =
    Delta.overwrite(history.toDS(), AsOfStage.Path, Seq("asOfQuarter"))

  private def withProperties[A](properties: (String, String)*)(body: => A): A = {
    properties.foreach { case (name, value) => System.setProperty(name, value) }
    ConfigFactory.invalidateCaches()
    try body
    finally {
      properties.foreach { case (name, _) => System.clearProperty(name) }
      ConfigFactory.invalidateCaches()
    }
  }

  private val Enabled: (String, String) = "medsignal.evaluation.enabled" -> "true"

  // the stage's own bootstrap of 1000 is not needed to test it
  private val FewResamples: (String, String) = "medsignal.ranking.bootstrap" -> "50"

  private def stored: Seq[RankingMetric] = Delta.read[RankingMetric](RankingStage.Path).collect().toSeq

  behavior of "Rankers"

  it should "beat prevalence with both models on separable data" in {
    val logistic =
      PrAuc.averagePrecision(Rankers.scored(Rankers.logistic(train), testRows.toDF())).getOrElse(0.0)
    val trees =
      PrAuc.averagePrecision(Rankers.scored(Rankers.gbt(train, 7200L), testRows.toDF())).getOrElse(0.0)

    prevalence shouldBe 0.3 +- 0.01
    logistic should be > 0.9
    trees should be > 0.9
  }

  it should "weigh a positive as training negatives over training positives" in {
    Rankers.positiveWeight(2L, 6L) shouldBe Some(3.0)
    Rankers.positiveWeight(0L, 6L) shouldBe None

    val weights = train.select("label", "weight").as[(Double, Double)].collect().toSeq
    val (positives, negatives) = weights.partition(_._1 > 0.5)
    negatives.map(_._2).distinct shouldBe Seq(1.0)
    positives.map(_._2).distinct shouldBe Seq(negatives.length.toDouble / positives.length.toDouble)
    // both classes weigh the same in total
    positives.map(_._2).sum shouldBe negatives.length.toDouble +- 1e-9
  }

  it should "name the coefficients and importances by feature and leave the score out" in {
    val coefficients = Rankers.coefficients(Rankers.logistic(train))
    val importances = Rankers.importances(Rankers.gbt(train, 7200L))

    coefficients.map(_._1) shouldBe Rankers.Features
    importances.map(_._1) shouldBe Rankers.Features
    Rankers.Features should not contain "score"
    Rankers.Features should not contain "label"
    // the feature that separates the classes carries the model
    importances.maxBy(_._2)._1 shouldBe "rorLower"
    coefficients.maxBy(c => math.abs(c._2))._1 shouldBe "rorLower"
    importances.map(_._2).sum shouldBe 1.0 +- 1e-6
  }

  it should "give the places of the positives, the last place of a tie" in {
    Rankers.positiveRanks(Seq((0.9, 0.0), (0.8, 1.0), (0.7, 0.0), (0.6, 1.0))) shouldBe Seq(2, 4)
    Rankers.positiveRanks(Seq((0.9, 1.0), (0.9, 0.0), (0.1, 0.0))) shouldBe Seq(2)
    Rankers.positiveRanks(Seq((0.9, 0.0))) shouldBe empty
  }

  it should "take the highest interaction ratio of a drug and reaction over its partners" in {
    def signal(a: String, b: String, term: String, ratio: Option[Double]): InteractionSignal =
      InteractionSignal(a, b, term, 30L, 5L, 25L, 100L, 9000L, 8.0, 20.0, Some(1.0), Some(1.5), ratio)
    val best = Rankers.bestInteraction(
      Seq(
        signal(A1, A2, "T1", Some(4.0)),
        signal(A1, B1, "T1", Some(6.5)),
        signal(A2, B1, "T1", None),
        signal(A2, B1, "T2", Some(Double.PositiveInfinity))
      ).toDS()
    )
    best.as[(String, String, Double)].collect().toSet shouldBe
      Set((A1, "T1", 6.5), (A2, "T1", 4.0), (B1, "T1", 6.5))

    val examples = Seq((A1, "T1", 1.0), (A2, "T9", 0.0)).toDF("rxcui", "term", "label")
    Rankers
      .withInteractions(examples, best)
      .select("rxcui", Rankers.InteractionRatio)
      .as[(String, Double)]
      .collect()
      .toSet shouldBe Set((A1, 6.5), (A2, 0.0))
  }

  behavior of "RankingStage"

  it should "do nothing unless evaluation is enabled" in {
    store(HistoryWithoutTestPositive)
    (new RankingStage).run(testContext()) shouldBe StageResult(0L, 0L, 0L)
    Delta.exists(RankingStage.Path) shouldBe false
  }

  it should "write no metrics when the test set has no positives" in {
    store(HistoryWithoutTestPositive)
    val result = withProperties(Enabled, FewResamples)((new RankingStage).run(testContext()))

    // eleven pairs were ever unlabeled candidates; (A2, T5) was warned about before it was flagged
    result shouldBe StageResult(
      rowsIn = HistoryWithoutTestPositive.length.toLong,
      rowsOut = 10L,
      rowsRejected = 0L
    )
    Delta.exists(RankingStage.Path) shouldBe false

    val done = withProperties(FewResamples)(RankingStage.evaluate(RankingSettings.load(Settings.config)))
    done.part(TimeSplit.Train) shouldBe PartCount(TimeSplit.Train, 6L, 2L, 1L, 1L)
    done.part(TimeSplit.Test) shouldBe PartCount(TimeSplit.Test, 3L, 0L, 0L, 0L)
    done.rankers shouldBe empty
  }

  it should "write one row per ranker when both sets have a positive" in {
    store(History)
    val result = withProperties(Enabled, FewResamples)((new RankingStage).run(testContext()))

    result shouldBe StageResult(History.length.toLong, 10L, 0L)
    stored.map(_.ranker).toSet shouldBe Set(Rankers.Score, Rankers.Logistic, Rankers.Gbt)
    stored
      .map(m =>
        (m.trainThrough, m.horizonQuarters, m.trainRows, m.trainPositives, m.testRows, m.testPositives)
      )
      .distinct shouldBe
      Seq((TrainThrough, Horizon, 6L, 2L, 3L, 1L))
    stored.map(_.prevalence).distinct.map(_ * 3.0) shouldBe Seq(1.0)
    // the transparent score puts the one test positive second of three
    stored.find(_.ranker == Rankers.Score).map(m => (m.prAuc, m.ratioToScore)) shouldBe Some((0.5, 1.0))
    stored.foreach { m =>
      m.prAuc should (be > 0.0 and be <= 1.0)
      m.prAucLower should be <= m.prAucUpper
      m.ratioToScore shouldBe m.prAuc / 0.5 +- 1e-9
    }
  }

  it should "report the counts, the positives by source and the places of the test positive" in {
    val settings = withProperties(FewResamples)(RankingSettings.load(Settings.config))
    val done = RankingStage.evaluate(settings)

    done.examples shouldBe 10L
    done.alreadyWarned shouldBe 1L
    (done.firstQuarter, done.lastQuarter) shouldBe (("2016Q1", LastQuarter))
    done.atFirstQuarter shouldBe 2L
    done.parts shouldBe Seq(
      // (B1, T8) of 2021Q3; (A2, T5) is left out before the split
      PartCount(TimeSplit.Dropped, 1L, 0L, 0L, 0L),
      PartCount(TimeSplit.Test, 3L, 1L, 1L, 0L),
      PartCount(TimeSplit.Train, 6L, 2L, 1L, 1L)
    )
    done.positives.map { case (part, s) => (part, s.example.rxcui, s.example.term) } shouldBe
      Seq((TimeSplit.Test, A1, "T6"), (TimeSplit.Train, A1, "T1"), (TimeSplit.Train, B1, "T2"))
    done.rankers.find(_.ranker == Rankers.Score).map(_.positiveRanks) shouldBe Some(Seq(2))

    val report = RankingStage.report(done, settings, Map(A1 -> "drug a1")).mkString("\n")
    report should include("| test | 3 | 1 | 1 | 0 |")
    report should include("| test | drug a1 | T6 | 2020Q1 | labeled |")
    report should include("fewer than 10 test positives: the comparison is not conclusive")
  }

  it should "add the leaking variant only under its own name when interaction signals exist" in {
    val signal =
      InteractionSignal(A1, A2, "T6", 30L, 5L, 25L, 100L, 9000L, 8.0, 20.0, Some(1.0), Some(1.5), Some(7.0))
    Delta.overwrite(Seq(signal).toDS(), Tables.results("InteractionSignal"))

    val done = withProperties(FewResamples)(RankingStage.evaluate(RankingSettings.load(Settings.config)))
    done.rankers.map(_.ranker) shouldBe
      Seq(Rankers.Score, Rankers.Logistic, Rankers.Gbt, Rankers.GbtWithInteractions)
  }

  it should "load the defaults of its settings file and be registered for the full cadence" in {
    RankingSettings.load(Settings.config) shouldBe
      RankingSettings(
        horizonQuarters = 8,
        trainThrough = "2019Q4",
        seed = 7200L,
        bootstrap = 1000,
        countNoLabel = false
      )
    val registered = StageRegistry.load().map(_.find(_.stage.name == "advanced.ranking"))
    registered.map(_.map(_.stage.getClass.getSimpleName)) shouldBe Right(Some("RankingStage"))
    registered.map(_.map(_.stage.cadences)) shouldBe Right(Some(Set[Cadence](Cadence.Full)))
  }
}
