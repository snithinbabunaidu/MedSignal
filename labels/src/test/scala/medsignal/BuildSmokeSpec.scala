package medsignal

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** Proves the labels module's build: XmlDoc resolves for Scala 3. */
class BuildSmokeSpec extends AnyFlatSpec with should.Matchers:

  behavior of "the labels build"

  it should "load XmlDoc" in {
    Class.forName("com.phasmidsoftware.xmldoc.core.XML").getPackageName shouldBe
      "com.phasmidsoftware.xmldoc.core"
    Class.forName("com.phasmidsoftware.xmldoc.json.JsonLines").getPackageName shouldBe
      "com.phasmidsoftware.xmldoc.json"
  }
