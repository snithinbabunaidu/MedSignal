package medsignal.publish.exposure

import scala.util.Using

import medsignal.advanced.exposure.{ExposureStage, SignalExposure}
import medsignal.common.Delta
import medsignal.publish.{PublishFixture, PublishStage, Publisher, PublisherRegistry, ServingDb}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class SignalExposurePublisherSpec extends AnyFlatSpec with should.Matchers with PublishFixture {

  import PublishFixture.Signals
  import spark.implicits._

  /** The fixture's signals are (1, NAUSEA), (1, LACTIC ACIDOSIS), (2, HAEMORRHAGE) and (2, RASH). */
  private val rows = Seq(
    SignalExposure("1", "NAUSEA", 2022, Some(1.0)),
    SignalExposure("1", "NAUSEA", 2023, Some(2.5)),
    SignalExposure("1", "LACTIC ACIDOSIS", 2023, None), // below the minimum claims
    SignalExposure("2", "HAEMORRHAGE", 2023, Some(7.0)),
    SignalExposure("2", "HAEMORRHAGE", 2021, Some(9.0)),
    SignalExposure("9", "RASH", 2023, Some(3.0)) // not a signal
  )

  private val latest: Set[(String, String, Int, Option[Double])] = Set(
    ("1", "NAUSEA", 2023, Some(2.5)),
    ("1", "LACTIC ACIDOSIS", 2023, None),
    ("2", "HAEMORRHAGE", 2023, Some(7.0))
  )

  private def database(name: String): ServingDb =
    ServingDb(s"jdbc:h2:mem:$name;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "")

  private def stage(db: ServingDb): PublishStage =
    new PublishStage(() => Right(Seq[Publisher](new SignalExposurePublisher)), () => db, () => ())

  private def served(db: ServingDb): Set[(String, String, Int, Option[Double])] =
    Using.resource(db.connect()) { c =>
      Using.resource(c.createStatement()) { s =>
        Using.resource(
          s.executeQuery("SELECT rxcui, term, data_year, reports_per_100k_claims FROM signal_exposure")
        ) { r =>
          Iterator
            .continually(r)
            .takeWhile(_.next())
            .map { row =>
              // wasNull speaks of the column read last, so the rate is read first and tested at once
              val rate = Some(row.getDouble(4)).filterNot(_ => row.wasNull())
              (row.getString(1), row.getString(2), row.getInt(3), rate)
            }
            .toSet
        }
      }
    }

  behavior of "SignalExposurePublisher"

  it should "keep the latest year of each signal and drop pairs that are not signals" in {
    val scoped = SignalExposurePublisher.scoped(rows.toDS(), Signals.toDS())
    scoped.columns.toSeq shouldBe Seq("rxcui", "term", "data_year", "reports_per_100k_claims")
    scoped.columns.toSeq shouldBe (new SignalExposurePublisher).columns
    scoped.as[(String, String, Int, Option[Double])].collect().toSet shouldBe latest
  }

  it should "be found by the registry" in {
    PublisherRegistry.load().map(_.map(_.table)).getOrElse(Nil) should contain("signal_exposure")
  }

  it should "publish an empty table when the exposure stage has not run" in {
    writeSignals(Signals)
    Delta.exists(ExposureStage.SignalExposurePath) shouldBe false
    val db = database("v8_empty")

    stage(db).run(testContext()).rowsOut shouldBe 0L

    served(db) shouldBe empty
  }

  it should "publish one row per signal, with an empty rate below the minimum claims" in {
    writeSignals(Signals)
    Delta.overwrite(rows.toDS(), ExposureStage.SignalExposurePath)
    val db = database("v8_rows")

    stage(db).run(testContext()).rowsOut shouldBe 3L

    served(db) shouldBe latest
  }
}
