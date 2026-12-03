package medsignal.common

import cats.kernel.Monoid
import org.apache.spark.sql.Encoder
import org.apache.spark.sql.expressions.Aggregator

/** One Spark aggregator for any monoid: start from `empty`, fold rows in with `combine`, and join partial
  * results from different partitions with `combine` again.
  *
  * Because `combine` is associative, Spark may group the partial results in any shape and get the same total.
  * Use `new MonoidAggregator[A].toColumn` in `select` or after `groupByKey`.
  */
class MonoidAggregator[A: Encoder](implicit m: Monoid[A]) extends Aggregator[A, A, A] {
  def zero: A = m.empty
  def reduce(acc: A, x: A): A = m.combine(acc, x)
  def merge(x: A, y: A): A = m.combine(x, y)
  def finish(acc: A): A = acc
  def bufferEncoder: Encoder[A] = implicitly[Encoder[A]]
  def outputEncoder: Encoder[A] = implicitly[Encoder[A]]
}
