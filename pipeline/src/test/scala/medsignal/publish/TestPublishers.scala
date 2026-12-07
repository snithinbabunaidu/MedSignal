package medsignal.publish

import medsignal.common.RunContext
import org.apache.spark.sql.DataFrame

/** Publishers that exist only to be found by the registry tests. */
sealed abstract class EmptyTestPublisher(val table: String) extends Publisher {
  val ddl: Seq[String] = Seq(s"CREATE TABLE IF NOT EXISTS $table (id VARCHAR)")
  val columns: Seq[String] = Seq("id")
  def frame(ctx: RunContext): DataFrame = ctx.spark.emptyDataFrame
}

final class TopTestPublisher extends EmptyTestPublisher("test_top")

final class NestedTestPublisher extends EmptyTestPublisher("test_nested")

final class SameTableTestPublisher extends EmptyTestPublisher("test_top")

/** Every signal twice, which breaks the primary key of `signal` when the staging rows are copied in. */
final class TwiceSignalPublisher extends Publisher {
  private val inner = new SignalPublisher
  val table: String = inner.table
  val ddl: Seq[String] = inner.ddl
  val columns: Seq[String] = inner.columns
  def frame(ctx: RunContext): DataFrame = inner.frame(ctx).union(inner.frame(ctx))
}
