package medsignal

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** Throwaway: fails on purpose, to prove that a red check blocks a merge. Never merge this. */
class CiRedProofSpec extends AnyFlatSpec with should.Matchers {

  behavior of "a deliberately failing test"

  it should "turn the build check red" in {
    1 shouldBe 2
  }
}
