package medsignal.incremental.recalls

import java.sql.Date

import medsignal.clean.recalls.RecallClean
import medsignal.common.SparkTestSession
import medsignal.raw.recalls.RecallRaw
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class RecallRefreshSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private def clean(number: String, status: String) =
    RecallClean(
      number,
      Some("6809"),
      "Class II",
      status,
      "reason",
      "product",
      "firm",
      None,
      Date.valueOf("2024-09-11"),
      None,
      "url"
    )

  private def raw(number: String, status: String) =
    RecallRaw(
      number,
      "Class II",
      status,
      "reason",
      "product",
      "firm",
      "20240901",
      "20240911",
      None,
      Seq("6809"),
      None,
      None
    )

  behavior of "RecallRefresh"

  it should "take open numbers excluding completed and terminated recalls, whatever the case" in {
    val current = Seq(
      clean("R3", "Ongoing"),
      clean("R1", "Pending"),
      clean("R2", "Terminated"),
      clean("R4", "COMPLETED")
    ).toDS()
    RecallRefresh.openNumbers(current, Set("completed", "terminated")) shouldBe Seq("R1", "R3")
  }

  it should "read the closed statuses from the configuration" in {
    RecallRefresh.closedStatuses shouldBe Set("completed", "terminated")
    RecallRefresh.batchSize shouldBe 25
  }

  it should "keep one row per recall number" in {
    val batch = Seq(raw("R1", "Ongoing"), raw("R1", "Ongoing"), raw("R2", "Ongoing")).toDS()
    RecallRefresh.dedupe(batch).collect().map(_.recall_number).sorted shouldBe Array("R1", "R2")
  }

  it should "build one OR search for a batch" in {
    RecallRefresh.search(Seq("D-0001-2024", "D-0002-2024")) shouldBe
      "recall_number:(%22D-0001-2024%22+%22D-0002-2024%22)"
    RecallRefresh.url("https://x/enforcement.json", Seq("D-1"), Some("k")) shouldBe
      "https://x/enforcement.json?search=recall_number:(%22D-1%22)&limit=1&api_key=k"
  }

  it should "refuse a number that cannot go in a query" in {
    RecallRefresh.isQueryable("D-0572-2024") shouldBe true
    RecallRefresh.isQueryable("D 1\"") shouldBe false
  }

  it should "count recalls whose status changed" in {
    val current = Seq(clean("R1", "Ongoing"), clean("R2", "Ongoing")).toDS()
    val fetched = Seq(raw("R1", "Terminated"), raw("R2", "Ongoing")).toDS()
    RecallRefresh.statusChanges(current, fetched) shouldBe 1L
  }
}
