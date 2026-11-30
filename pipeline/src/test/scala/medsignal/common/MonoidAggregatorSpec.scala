package medsignal.common

import cats.kernel.CommutativeMonoid
import cats.syntax.all._
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** A small monoid for the test: a count and a sum. */
final case class Tally(count: Long, total: Long)

object Tally {
  implicit val monoid: CommutativeMonoid[Tally] = new CommutativeMonoid[Tally] {
    val empty: Tally = Tally(0L, 0L)
    def combine(x: Tally, y: Tally): Tally = Tally(x.count + y.count, x.total + y.total)
  }
}

final case class Keyed(key: String, tally: Tally)

class MonoidAggregatorSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val tallies: List[Tally] = (1L to 100L).map(n => Tally(1L, n)).toList

  behavior of "MonoidAggregator"

  it should "give the same total as combineAll on the driver, however the rows are partitioned" in {
    val expected = tallies.combineAll
    expected shouldBe Tally(100L, 5050L)
    Seq(1, 2, 7).foreach { partitions =>
      val total = tallies.toDS().repartition(partitions).select(new MonoidAggregator[Tally].toColumn).head()
      withClue(s"$partitions partitions: ")(total shouldBe expected)
    }
  }

  it should "give empty for an empty Dataset" in {
    spark.emptyDataset[Tally].select(new MonoidAggregator[Tally].toColumn).head() shouldBe Tally(0L, 0L)
  }

  it should "combine per key after groupByKey" in {
    val rows = Seq(Keyed("a", Tally(1L, 10L)), Keyed("b", Tally(1L, 5L)), Keyed("a", Tally(1L, 32L)))
    val perKey = rows
      .toDS()
      .groupByKey(_.key)
      .mapValues(_.tally)
      .agg(new MonoidAggregator[Tally].toColumn)
      .collect()
      .toMap
    perKey shouldBe Map("a" -> Tally(2L, 42L), "b" -> Tally(1L, 5L))
  }
}
