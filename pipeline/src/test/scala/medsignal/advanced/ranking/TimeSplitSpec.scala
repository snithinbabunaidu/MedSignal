package medsignal.advanced.ranking

import medsignal.common.SparkTestSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class TimeSplitSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import RankingFixture._
  import spark.implicits._

  private def part(quarter: String): String = TimeSplit.part(quarter, TrainThrough, Horizon, LastQuarter)

  private lazy val examples: Seq[RankingExample] =
    Examples.build(History.toDS(), Warnings, Formulary, Horizon, Rule).collect().toSeq.map(_.example)

  private lazy val split: Split = TimeSplit.split(examples.toDS(), TrainThrough, Horizon, LastQuarter)

  behavior of "TimeSplit"

  it should "give training rows complete outcome windows before the cut-off" in {
    // 2017Q4 plus eight quarters is 2019Q4: the last quarter whose label is known at the cut-off
    part("2014Q3") shouldBe TimeSplit.Train
    part("2017Q4") shouldBe TimeSplit.Train
    part("2018Q1") shouldBe TimeSplit.Dropped
    split.train.collect().map(e => (e.rxcui, e.term)).toSet shouldBe
      Set((A1, "T1"), (A2, "T1"), (B1, "T1"), (B1, "T2"), (A1, "T4"), (A2, "T9"))
    split.train.collect().map(_.quarter).max shouldBe "2017Q2"
  }

  it should "start the test rows after the cut-off" in {
    part("2019Q4") shouldBe TimeSplit.Dropped
    part("2020Q1") shouldBe TimeSplit.Test
    part("2020Q4") shouldBe TimeSplit.Test
    split.test.collect().map(e => (e.rxcui, e.term, e.label)).toSet shouldBe
      Set((A1, "T6", 1.0), (A2, "T6", 0.0), (B1, "T7", 0.0))
  }

  it should "drop and count the rows too recent to label" in {
    // 2021Q1 plus eight quarters is 2023Q1, after the last quarter of the history
    part("2021Q1") shouldBe TimeSplit.Dropped
    part("2022Q4") shouldBe TimeSplit.Dropped
    part("not a quarter") shouldBe TimeSplit.Dropped
    // (A2, T5) of 2018Q3 crosses the cut-off, (B1, T8) of 2021Q3 is too recent
    split.dropped shouldBe 2L
  }

  it should "share no row between train and test" in {
    val train = split.train.collect().map(e => (e.rxcui, e.term)).toSet
    val test = split.test.collect().map(e => (e.rxcui, e.term)).toSet
    train.intersect(test) shouldBe empty
    train.size.toLong + test.size.toLong + split.dropped shouldBe examples.length.toLong
  }
}
