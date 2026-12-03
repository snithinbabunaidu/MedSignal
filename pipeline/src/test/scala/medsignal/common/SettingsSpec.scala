package medsignal.common

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class SettingsSpec extends AnyFlatSpec with should.Matchers {

  private val dataDirKey = "medsignal.dataDir"

  private def withDataDir[A](value: Option[String])(body: => A): A = {
    value.fold(System.clearProperty(dataDirKey))(System.setProperty(dataDirKey, _))
    ConfigFactory.invalidateCaches()
    try body
    finally {
      System.clearProperty(dataDirKey)
      ConfigFactory.invalidateCaches()
    }
  }

  behavior of "Settings"

  it should "default dataDir to data" in withDataDir(None) {
    Settings.dataDir shouldBe "data"
    Settings.referenceDir shouldBe "data/reference"
    Settings.rawDir("faers") shouldBe "data/raw/faers"
    Settings.interchangeDir("labels") shouldBe "data/interchange/labels"
  }

  it should "honour the system property" in withDataDir(Some("/tmp/elsewhere")) {
    Settings.dataDir shouldBe "/tmp/elsewhere"
    Tables.raw("faers_demo") shouldBe "/tmp/elsewhere/raw/faers_demo"
    Tables.clean("case") shouldBe "/tmp/elsewhere/clean/case"
    Tables.results("Signal") shouldBe "/tmp/elsewhere/results/Signal"
    Tables.ops("rejects") shouldBe "/tmp/elsewhere/ops/rejects"
  }

  it should "include keys from conf.d files in config" in {
    Settings.config.getBoolean("medsignal.common.confDirLoaded") shouldBe true
  }

  it should "fall back to the given default for a missing key" in {
    Settings.string("medsignal.common.missing", "fallback") shouldBe "fallback"
    Settings.int("medsignal.common.missing", 7) shouldBe 7
    Settings.double("medsignal.common.missing", 0.5) shouldBe 0.5
  }
}
