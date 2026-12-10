package medsignal.incremental.faers

import medsignal.common.{Cadence, StageResult}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** Acceptance criterion 4: loading quarters one at a time gives the same tables as a full rebuild. */
class IncrementalEqualsFullSpec extends AnyFlatSpec with should.Matchers with IncrementalFixture {

  /** Path A: everything on disk at once, through the full-rebuild stages. */
  private lazy val full: Map[String, Seq[String]] = inDataDir("full") {
    prepare()
    quarters.foreach(arrive)
    fullRebuild()
    snapshot()
  }

  /** Path B: one quarter arrives, one quarterly run; three times. */
  private lazy val oneByOne: Map[String, Seq[String]] = inDataDir("one-by-one") {
    prepare()
    quarters.foreach { quarter =>
      arrive(quarter)
      new FaersIncrementalStage().run(testContext(Cadence.Quarterly))
    }
    snapshot()
  }

  behavior of "FaersIncrementalStage against a full rebuild"

  it should "give the same results after loading quarters one by one as a full rebuild, row for row" in {
    comparedTables.foreach { table =>
      withClue(s"$table: ") {
        oneByOne(table) should have length full(table).length.toLong
        oneByOne(table) shouldBe full(table)
      }
    }
  }

  it should "also be equal by the comparison used on the real data, which finds a difference when there is one" in {
    val (left, right) = (dataDir.resolve("full").toString, dataDir.resolve("one-by-one").toString)
    full should not be empty
    oneByOne should not be empty
    val differences = CompareDataDirs.Compared.map(CompareDataDirs.compare(_, left, right))
    differences.filterNot(_.equal) shouldBe empty
    differences.map(_.table) shouldBe comparedTables
    // against a folder that holds only the first quarter, every table differs
    val partial = dataDir.resolve("two-at-once-first").toString
    CompareDataDirs.compare("clean/no_such_table", left, partial) shouldBe
      TableDifference("clean/no_such_table", 0L, 0L, 0L, 0L)
    CompareDataDirs
      .compare("clean/case", left, partial) shouldBe TableDifference("clean/case", 24L, 0L, 24L, 0L)
  }

  it should "compare tables that are not empty" in {
    // 10 + 9 + 10 DEMO rows; 24 cases after versions and deleted cases; the metformin signal passes the screen
    full("clean/case") should have length 24
    comparedTables.foreach(table => withClue(table)(full(table) should not be empty))
    full("results/Signal").exists(_.contains("LACTIC ACIDOSIS")) shouldBe true
  }

  it should "give the same results when two quarters are loaded in one run as in two runs" in {
    val twoAtOnce = inDataDir("two-at-once") {
      prepare()
      arrive(quarters.head)
      new FaersIncrementalStage().run(testContext(Cadence.Quarterly))
      quarters.tail.foreach(arrive)
      // the counts of both quarters are summed, and the newest date is the last quarter
      new FaersIncrementalStage().run(testContext(Cadence.Quarterly)) shouldBe
        StageResult(19L, 18L, 1L, Some("2023Q3"))
      snapshot()
    }
    comparedTables.foreach(table => withClue(s"$table: ")(twoAtOnce(table) shouldBe oneByOne(table)))
  }
}
