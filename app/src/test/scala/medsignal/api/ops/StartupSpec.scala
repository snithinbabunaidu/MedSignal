package medsignal.api.ops

import java.sql.SQLException

import scala.concurrent.duration.*

import cats.effect.{IO, Ref}
import cats.effect.unsafe.implicits.global
import medsignal.api.AppConfig
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class StartupSpec extends AnyFlatSpec with should.Matchers:

  behavior of "Startup.waitFor"

  /** Fails `failures` times with `error`; gives the outcome and the number of attempts made. */
  private def run(failures: Int, tries: Int, error: Throwable): (Either[Throwable, Unit], Int) =
    Ref
      .of[IO, Int](0)
      .flatMap { count =>
        val attempt = count.updateAndGet(_ + 1).flatMap(n => IO.raiseWhen(n <= failures)(error))
        Startup.waitFor(attempt, tries, 1.millisecond).attempt.flatMap(r => count.get.map(r -> _))
      }
      .unsafeRunSync()

  private val refused = new SQLException("Connection refused", "08001")

  it should "try again until the database answers" in {
    run(3, 5, refused) shouldBe ((Right(()), 4))
  }

  it should "give up after the last try with a plain message" in {
    val (outcome, attempts) = run(10, 3, refused)
    attempts shouldBe 3
    outcome.left.map(_.getMessage) shouldBe Left("the database did not answer: Connection refused")
  }

  it should "not try again after a refused password" in {
    val (outcome, attempts) = run(10, 5, new SQLException("password authentication failed", "28P01"))
    attempts shouldBe 1
    outcome.left.map(_.getMessage) shouldBe Left("the database refused the user name or password")
  }

  it should "connect to a reachable database and not to another" in {
    Startup.connect(AppConfig("jdbc:h2:mem:startup", "sa", "", 0)).attempt.unsafeRunSync() shouldBe Right(())
    Startup
      .connect(AppConfig("jdbc:h2:tcp://127.0.0.1:1/none", "sa", "", 0))
      .attempt
      .unsafeRunSync()
      .isLeft shouldBe true
  }

  behavior of "Startup.failure"

  it should "not print a password written in the address" in {
    val url = "jdbc:postgresql://db/medsignal?user=a&password=hunter2"
    val text = Startup.failure(url, new RuntimeException(s"cannot open $url"))
    text should not include "hunter2"
    text should include("password=***")
    Startup.redacted("jdbc:postgresql://a:hunter2@db/m") shouldBe "jdbc:postgresql://***@db/m"
  }
