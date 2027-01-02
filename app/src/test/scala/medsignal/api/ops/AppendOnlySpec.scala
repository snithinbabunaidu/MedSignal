package medsignal.api.ops

import java.util.UUID

import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import medsignal.api.{AppConfig, Database}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class AppendOnlySpec extends AnyFlatSpec with should.Matchers:

  behavior of "AppendOnly"

  it should "cover every event table of the contract" in {
    AppendOnly.tables should contain theSameElementsAs List(
      "triage_event",
      "recall_case_event",
      "audit_event",
      "alert_event",
      "alert_evidence",
      "recall_seen",
      "pull_event",
      "pull_task",
      "unit_event",
      "check_event",
      "site_upload",
      "purchase_upload",
      "ai_review_event",
      "signal_file_load"
    )
  }

  it should "be the same list that the backup scripts count" in {
    val file = List("scripts", "../scripts").map(d => java.nio.file.Path.of(d, "hospital", "common.sh"))
    val text = java.nio.file.Files.readString(file.find(java.nio.file.Files.exists(_)).get)
    val counted = "(?m)^EVENT_TABLES=\"(.*)\"$".r.findFirstMatchIn(text).get.group(1).split(" ").toList
    counted should contain theSameElementsAs AppendOnly.tables
  }

  it should "refuse update, delete and truncate for each statement, and be repeatable" in {
    val sql = AppendOnly.trigger("pull_event").replaceAll("\\s+", " ")
    sql shouldBe "CREATE OR REPLACE TRIGGER medsignal_only_grows BEFORE UPDATE OR DELETE OR TRUNCATE " +
      "ON pull_event FOR EACH STATEMENT EXECUTE FUNCTION medsignal_refuse_change()"
    AppendOnly.refuseFunction should startWith("CREATE OR REPLACE FUNCTION medsignal_refuse_change()")
    AppendOnly.refuseFunction should include("RAISE EXCEPTION")
    AppendOnly.refuseFunction.split("\\$medsignal\\$", -1) should have size 3
  }

  it should "write the function first and one trigger per table that exists" in {
    AppendOnly.statements(Nil) shouldBe Nil
    AppendOnly.statements(List("a", "b")) shouldBe
      List(AppendOnly.refuseFunction, AppendOnly.trigger("a"), AppendOnly.trigger("b"))
  }

  it should "install nothing on H2" in {
    val url = s"jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
    val xa = Database.transactor(AppConfig(url, "sa", "", 0))
    Database.ensureTriageTable.transact(xa).unsafeRunSync()
    AppendOnly.install(url).transact(xa).unsafeRunSync() shouldBe Nil
    AppendOnly.summary(url, Nil) should startWith("warning")
  }
