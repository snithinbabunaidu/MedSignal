package medsignal.advanced.ranking

import medsignal.backtest.asof.Quarters
import org.apache.spark.sql.Dataset

/** Train and test examples, and how many examples are in neither set. */
final case class Split(train: Dataset[RankingExample], test: Dataset[RankingExample], dropped: Long)

/** Splits the examples by time. There is no random split anywhere: a random one would put later signals in
  * the training set and earlier ones in the test set, and the model would be scored on its own future.
  */
object TimeSplit {

  val Train: String = "train"
  val Test: String = "test"
  val Dropped: String = "dropped"

  /** Where an example of quarter `quarter` goes.
    *
    *   - `train`: its outcome window ends by `trainThrough`, so its label was known at the cut-off;
    *   - `test`: it starts after `trainThrough` and its outcome window ends by `lastQuarter`, so the window
    *     is complete;
    *   - `dropped`: anything else. Its window crosses the cut-off, or it is too recent to have a label.
    */
  def part(quarter: String, trainThrough: String, horizon: Int, lastQuarter: String): String =
    (for {
      at <- Quarters.index(quarter)
      cut <- Quarters.index(trainThrough)
      last <- Quarters.index(lastQuarter)
    } yield
      if (at + horizon <= cut) Train
      else if (at > cut && at + horizon <= last) Test
      else Dropped).getOrElse(Dropped)

  def split(
      examples: Dataset[RankingExample],
      trainThrough: String,
      horizon: Int,
      lastQuarter: String
  ): Split = {
    def in(name: String): Dataset[RankingExample] =
      examples.filter(e => part(e.quarter, trainThrough, horizon, lastQuarter) == name)
    Split(in(Train), in(Test), in(Dropped).count())
  }
}
