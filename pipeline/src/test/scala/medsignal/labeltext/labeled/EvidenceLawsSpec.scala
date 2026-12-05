package medsignal.labeltext.labeled

import cats.kernel.Eq
import cats.kernel.laws.discipline.BoundedSemilatticeTests
import org.scalacheck.{Arbitrary, Gen}
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.prop.Configuration
import org.typelevel.discipline.scalatest.FunSuiteDiscipline

/** The laws that let the evidence of a term's mentions be combined in any order, any number of times. */
class EvidenceLawsSpec extends AnyFunSuite with FunSuiteDiscipline with Configuration {

  implicit val arbitraryEvidence: Arbitrary[Evidence] =
    Arbitrary(Gen.oneOf(Evidence.NotFound, Evidence.NegatedOnly, Evidence.Listed))

  implicit val eqEvidence: Eq[Evidence] = Eq.fromUniversalEquals

  checkAll("Evidence", BoundedSemilatticeTests[Evidence].boundedSemilattice)
}
