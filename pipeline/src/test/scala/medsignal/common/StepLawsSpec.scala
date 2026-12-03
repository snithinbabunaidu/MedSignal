package medsignal.common

import cats.kernel.Eq
import cats.laws.discipline.MonadTests
import org.scalacheck.{Arbitrary, Gen}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.prop.Configuration
import org.typelevel.discipline.scalatest.FunSuiteDiscipline

/** The monad laws for `Step`: however the steps of a run are grouped, the run gives the same result.
  *
  * Two steps are equal when they give the same result on each of two run contexts, so a step whose result
  * depends on the context is covered as well as a constant one.
  */
class StepLawsSpec extends AnyFunSuite with FunSuiteDiscipline with Configuration with SparkTestSession {

  private val runA = "run-a"
  private val runB = "run-b"

  private def contexts: Seq[RunContext] = Seq(runA, runB).map(id => RunContext(spark, id, Cadence.Full, None))

  implicit val eqError: Eq[StageError] = Eq.fromUniversalEquals

  implicit def eqStep[A: Eq]: Eq[Step[A]] =
    Eq.instance((x, y) => contexts.forall(ctx => Eq[Either[StageError, A]].eqv(x.run(ctx), y.run(ctx))))

  implicit val arbitraryError: Arbitrary[StageError] = Arbitrary(for {
    stage <- Gen.oneOf("raw.faers", "clean.case", "quality.checks")
    message <- Gen.alphaStr
  } yield StageError(stage, message))

  implicit def arbitraryStep[A: Arbitrary]: Arbitrary[Step[A]] = Arbitrary(for {
    onA <- Arbitrary.arbitrary[Either[StageError, A]]
    onB <- Arbitrary.arbitrary[Either[StageError, A]]
  } yield Step(ctx => if (ctx.runId == runA) onA else onB))

  checkAll("Step", MonadTests[Step].monad[Int, Int, Int])
}
