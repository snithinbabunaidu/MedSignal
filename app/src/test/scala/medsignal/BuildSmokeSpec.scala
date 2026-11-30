package medsignal

import java.sql.DriverManager

import scala.util.Using

import org.http4s.HttpRoutes
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** Proves the app module's build: http4s resolves and an in-memory H2 database answers. */
class BuildSmokeSpec extends AnyFlatSpec with should.Matchers:

  behavior of "the app build"

  it should "load http4s and H2" in {
    HttpRoutes.getClass.getPackageName shouldBe "org.http4s"
    val one = Using.Manager { use =>
      val connection = use(DriverManager.getConnection("jdbc:h2:mem:smoke"))
      val statement = use(connection.createStatement())
      val rows = use(statement.executeQuery("SELECT 1"))
      rows.next() shouldBe true
      rows.getInt(1)
    }
    one.get shouldBe 1
  }
