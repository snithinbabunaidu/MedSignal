package medsignal.publish

import com.typesafe.config.ConfigFactory
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class ServingDbSpec extends AnyFlatSpec with should.Matchers {

  behavior of "ServingDb.withH2Settings"

  it should "add the three settings to a plain H2 file URL" in {
    ServingDb.withH2Settings("jdbc:h2:file:./data/serving/medsignal") shouldBe ServingDb.DefaultUrl
  }

  it should "leave a setting the URL names itself, in any case" in {
    ServingDb.withH2Settings("jdbc:h2:file:./x;auto_server=FALSE;MODE=MySQL") shouldBe
      "jdbc:h2:file:./x;auto_server=FALSE;MODE=MySQL;DATABASE_TO_LOWER=TRUE"
    ServingDb.withH2Settings(ServingDb.DefaultUrl) shouldBe ServingDb.DefaultUrl
  }

  it should "not add AUTO_SERVER to a database in memory" in {
    ServingDb.withH2Settings("jdbc:h2:mem:test;DB_CLOSE_DELAY=-1") shouldBe
      "jdbc:h2:mem:test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
  }

  it should "leave a PostgreSQL URL as it is" in {
    val url = "jdbc:postgresql://localhost:5432/medsignal"
    ServingDb.withH2Settings(url) shouldBe url
  }

  behavior of "ServingDb.load"

  it should "read the three keys" in {
    val config = ConfigFactory.parseString(
      """medsignal.serving { url = "jdbc:postgresql://db/medsignal", user = "app", password = "secret" }"""
    )
    ServingDb.load(config) shouldBe ServingDb("jdbc:postgresql://db/medsignal", "app", "secret")
  }

  it should "fall back to the H2 file the application opens" in {
    ServingDb.load(ConfigFactory.empty()) shouldBe ServingDb(ServingDb.DefaultUrl, "sa", "")
  }

  behavior of "ServingDb"

  it should "pick the driver from the URL" in {
    ServingDb("jdbc:postgresql://db/medsignal", "app", "").driver shouldBe "org.postgresql.Driver"
    ServingDb(ServingDb.DefaultUrl, "sa", "").driver shouldBe "org.h2.Driver"
  }

  it should "keep the password out of its text" in {
    ServingDb("jdbc:postgresql://db/medsignal", "app", "secret").toString should not include "secret"
  }
}
