package medsignal.raw.reference.communications

import java.nio.file.{Files, Paths}
import java.sql.Date
import java.time.LocalDate

import medsignal.common.{Delta, Reject, SparkTestSession, StageResult, Tables}
import medsignal.raw.recalls.Http
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class FdaCommunicationStageSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  private val base = "https://www.fda.gov/drugs/drug-safety-and-availability/drug-safety-communications"

  private def fixture: String = new String(Files.readAllBytes(Paths.get(resource("R6/index.html"))), "UTF-8")

  private def serving(answer: Either[String, String]): () => Http = () =>
    new Http {
      def get(url: String): Either[String, Array[Byte]] = answer.map(_.getBytes("UTF-8"))
    }

  private def stage(answer: Either[String, String], day: String) =
    new FdaCommunicationStage(serving(answer), () => LocalDate.parse(day))

  private def table: Seq[FdaCommunication] =
    Delta.read[FdaCommunication](Tables.raw("fda_safety_communication")).collect().toSeq.sortBy(_.url)

  behavior of "CommunicationPage"

  it should "read the table with Date and Title, and say why a row was left out" in {
    val read = CommunicationPage.read(fixture, base).fold(fail(_), identity)
    read.listed shouldBe Vector(
      Listed(
        "https://www.fda.gov/drugs/drug-safety-communications/one",
        "FDA warns about \"drug one\" & its risk",
        Date.valueOf("2026-11-09")
      ),
      Listed(
        "https://www.fda.gov/drugs/drug-safety-communications/two",
        "FDA adds a warning to drug two",
        Date.valueOf("2025-01-07")
      )
    )
    read.unread.map(_._2) shouldBe
      Vector("'soon' is not a date", "the link 'https://example.com/four' does not lead to www.fda.gov")
  }

  it should "fail on a page without that table, and on a table with no rows" in {
    CommunicationPage.read("<html>Access denied</html>", base).isLeft shouldBe true
    CommunicationPage.read("<table><tr><th>Date</th><th>Title</th></tr></table>", base).isLeft shouldBe true
  }

  behavior of "FdaCommunicationStage"

  it should "keep a row that drops off the index, with the day it was first and last seen" in {
    val first = stage(Right(fixture), "2026-12-01").run(testContext())
    first shouldBe StageResult(4L, 2L, 2L, Some("2026-11-09"))
    val shorter = fixture.replaceAll("(?s)<tr><td>1-7-25.*?</tr>", "")
    stage(Right(shorter), "2026-12-08").run(testContext()).rowsOut shouldBe 2L
    table.map(c => (c.url.split('/').last, c.firstSeen.toString, c.lastSeen.toString)) shouldBe Seq(
      ("one", "2026-12-01", "2026-12-08"),
      ("two", "2026-12-01", "2026-12-01")
    )
  }

  it should "leave the table and not stop the run when the page cannot be read" in {
    stage(Right(fixture), "2026-12-01").run(testContext())
    val before = table
    List(Left("HTTP 403: Forbidden"), Right("<html>new layout</html>")).foreach { answer =>
      val ctx = testContext()
      stage(answer, "2026-12-15").run(ctx) shouldBe StageResult(0L, 0L, 1L)
      table shouldBe before
      Delta.read[Reject](Tables.ops("rejects")).filter(_.runId == ctx.runId).count() shouldBe 1L
    }
  }
}
