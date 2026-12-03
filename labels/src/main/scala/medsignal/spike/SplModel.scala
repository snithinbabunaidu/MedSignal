package medsignal.spike

import com.phasmidsoftware.xmldoc.json.SparkSchema
import com.phasmidsoftware.xmldoc.xml.{Extractor, GenericElement}
import io.circe.Encoder

// XmlDoc reads `_foo` as the attribute foo, `$` as the text, and `maybeFoo: Option` as an optional direct
// child foo. Tags are matched by local name. Children are `maybe` wherever absence must be noticed: a required
// field that is missing falls back to a search at any depth (see docs/decisions/F5-xmldoc-on-spl.md).

final case class IdRoot(_root: String) derives Extractor
final case class IntValue(_value: Int) derives Extractor
final case class TextValue(_value: String) derives Extractor
final case class Code(_code: String) derives Extractor

/** One section. The component field is named as the tag, not as a plural, so that a leaf section gives Nil.
  */
final case class Section(
    maybeCode: Option[Code],
    maybeTitle: Option[GenericElement],
    maybeText: Option[GenericElement],
    component: Seq[SectionComponent]
):
  def code: Option[String] = maybeCode.map(_._code)
  def subsections: Seq[Section] = component.flatMap(_.maybeSection)

  /** This section and everything below it, in document order. */
  def all: Seq[Section] = this +: subsections.flatMap(_.all)

object Section:
  given Extractor[Section] = Extractor.derived // a given, because the type is recursive

final case class SectionComponent(maybeSection: Option[Section]) derives Extractor
final case class StructuredBody(component: Seq[SectionComponent]) derives Extractor
final case class BodyComponent(structuredBody: StructuredBody) derives Extractor

final case class SplDocument(
    maybeSetId: Option[IdRoot],
    maybeVersionNumber: Option[IntValue],
    maybeEffectiveTime: Option[TextValue],
    maybeTitle: Option[GenericElement],
    component: BodyComponent
) derives Extractor:
  def sections: Seq[Section] = component.structuredBody.component.flatMap(_.maybeSection).flatMap(_.all)

// Product data. A name can contain elements (JANUMET <suffix>XR</suffix>), so it is not a String. Selected with XmlStream because its depth varies (kits nest products in parts).
final case class IngredientSubstance(maybeName: Option[GenericElement]) derives Extractor
final case class Ingredient(_classCode: String, maybeIngredientSubstance: Option[IngredientSubstance])
    derives Extractor:
  def activeName: Option[String] =
    maybeIngredientSubstance
      .flatMap(_.maybeName)
      .map(SplSpike.plainText)
      .filter(_ => _classCode.startsWith("ACTI"))
final case class Approval(maybeCode: Option[Code]) derives Extractor
final case class GenericMedicine(maybeName: Option[GenericElement]) derives Extractor
final case class EntityWithGeneric(maybeGenericMedicine: Option[GenericMedicine]) derives Extractor
final case class Product(
    maybeName: Option[GenericElement],
    maybeAsEntityWithGeneric: Option[EntityWithGeneric]
) derives Extractor:
  def name: Option[String] = maybeName.map(SplSpike.plainText)
  def genericName: Option[String] =
    maybeAsEntityWithGeneric.flatMap(_.maybeGenericMedicine).flatMap(_.maybeName).map(SplSpike.plainText)

/** Spike copy of the contract's LabelSection, to check the JSON and the Spark schema. */
final case class LabelSection(
    setId: String,
    version: Int,
    effectiveDate: String,
    title: String,
    activeIngredients: Seq[String],
    isBrand: Boolean,
    loinc: String,
    sectionTitle: Option[String],
    text: String
) derives Encoder.AsObject,
      SparkSchema
