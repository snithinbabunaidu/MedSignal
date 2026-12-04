package medsignal.spl

import com.phasmidsoftware.xmldoc.json.SparkSchema
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class SchemaSpec extends AnyFlatSpec with Matchers:

  private val ddl = SparkSchema.ddl[LabelSection]

  behavior of "the label section schema"

  it should "equal the checked-in label_section.ddl" in {
    ddl shouldBe SplFixtures.text("label_section.ddl").trim
  }

  it should "name the nine fields in contract order" in {
    "`([^`]+)`".r.findAllMatchIn(ddl).map(_.group(1)).toSeq shouldBe Seq(
      "setId",
      "version",
      "effectiveDate",
      "title",
      "activeIngredients",
      "isBrand",
      "loinc",
      "sectionTitle",
      "text"
    )
  }
