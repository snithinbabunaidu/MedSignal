package medsignal.raw.labels

import java.nio.file.{Files, Paths}

import medsignal.common.{Delta, SparkTestSession, Tables}
import org.apache.spark.sql.Encoders
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class LabelSchemaSpec extends AnyFlatSpec with Matchers with SparkTestSession {

  private lazy val ddl = Files.readString(Paths.get(resource("I6/interchange/labels/label_section.ddl")))

  behavior of "the label section schema"

  it should "match between the DDL from the labels module and the LabelSection case class" in {
    LabelJsonReader.schema(ddl).map(_.fieldNames.toSeq) shouldBe
      Right(Encoders.product[LabelSection].schema.fieldNames.toSeq)
  }

  it should "not match with another type or order" in {
    LabelJsonReader.schema(ddl.replace("`version` INT", "`version` STRING")).isLeft shouldBe true
    LabelJsonReader.schema(ddl.trim.split(", ").reverse.mkString(", ")).isLeft shouldBe true
  }

  it should "make the stage fail before loading when a field is renamed" in {
    val folder = dataDir.resolve("interchange").resolve("labels")
    Files.createDirectories(folder)
    Files.copy(
      Paths.get(resource("I6/interchange/labels/sections-20260101-000000.jsonl")),
      folder.resolve("sections-20260101-000000.jsonl")
    )
    val missing = the[IllegalStateException] thrownBy new LabelRawStage().run(testContext())
    missing.getMessage should include("label_section.ddl")
    Files.writeString(folder.resolve("label_section.ddl"), ddl.replace("`loinc`", "`code`"))
    an[IllegalStateException] should be thrownBy new LabelRawStage().run(testContext())
    Delta.exists(Tables.raw("label_section")) shouldBe false
  }
}
