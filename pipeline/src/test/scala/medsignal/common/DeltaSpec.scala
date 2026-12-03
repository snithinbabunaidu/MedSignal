package medsignal.common

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

final case class Sample(id: Int, quarter: String, value: String)

class DeltaSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def path(name: String): String = dataDir.resolve(name).toString

  private def rows(name: String): Set[Sample] = Delta.read[Sample](path(name)).collect().toSet

  behavior of "Delta"

  it should "return the rows after overwrite then read" in {
    val data = Seq(Sample(1, "2024Q1", "a"), Sample(2, "2024Q1", "b"))
    Delta.overwrite(data.toDS(), path("plain"))
    rows("plain") shouldBe data.toSet
    Delta.overwrite(Seq(Sample(3, "2024Q2", "c")).toDS(), path("plain"))
    rows("plain") shouldBe Set(Sample(3, "2024Q2", "c"))
  }

  it should "add rows on append" in {
    Delta.append(Seq(Sample(1, "2024Q1", "a")).toDS(), path("appended"))
    Delta.append(Seq(Sample(2, "2024Q1", "b")).toDS(), path("appended"))
    rows("appended") shouldBe Set(Sample(1, "2024Q1", "a"), Sample(2, "2024Q1", "b"))
  }

  it should "replace only its partition on a partitioned overwrite" in {
    val first = Seq(Sample(1, "2024Q1", "a"), Sample(2, "2024Q2", "b"), Sample(3, "2024Q2", "c"))
    Delta.overwrite(first.toDS(), path("partitioned"), Seq("quarter"))
    Delta.overwrite(Seq(Sample(4, "2024Q2", "d")).toDS(), path("partitioned"), Seq("quarter"))
    rows("partitioned") shouldBe Set(Sample(1, "2024Q1", "a"), Sample(4, "2024Q2", "d"))
  }

  it should "update a matching key and insert a new one on merge" in {
    Delta.overwrite(Seq(Sample(1, "2024Q1", "old"), Sample(2, "2024Q1", "kept")).toDS(), path("merged"))
    Delta.merge(
      Seq(Sample(1, "2024Q1", "new"), Sample(3, "2024Q2", "added")).toDS(),
      path("merged"),
      Seq("id")
    )
    rows("merged") shouldBe Set(
      Sample(1, "2024Q1", "new"),
      Sample(2, "2024Q1", "kept"),
      Sample(3, "2024Q2", "added")
    )
  }

  it should "create the table when merging into a missing one" in {
    Delta.merge(Seq(Sample(1, "2024Q1", "a")).toDS(), path("merge-created"), Seq("id"))
    rows("merge-created") shouldBe Set(Sample(1, "2024Q1", "a"))
  }

  it should "report that a missing path does not exist" in {
    Delta.exists(path("nothing-here")) shouldBe false
    Delta.overwrite(Seq(Sample(1, "2024Q1", "a")).toDS(), path("something-here"))
    Delta.exists(path("something-here")) shouldBe true
  }

  it should "give an empty dataset for a missing path and the rows for an existing one on readOrEmpty" in {
    Delta.readOrEmpty[Sample](path("still-nothing")).collect() shouldBe empty
    Delta.overwrite(Seq(Sample(1, "2024Q1", "a")).toDS(), path("read-or-empty"))
    Delta.readOrEmpty[Sample](path("read-or-empty")).collect().toSet shouldBe Set(Sample(1, "2024Q1", "a"))
  }

  it should "refuse an overwrite that changes the schema" in {
    Delta.overwrite(Seq(Sample(1, "2024Q1", "a")).toDS(), path("schema"))
    an[Exception] should be thrownBy Delta.overwrite(Seq(("x", 1.5)).toDF("id", "other"), path("schema"))
  }
}
