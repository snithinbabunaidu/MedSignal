package medsignal.spl

import com.phasmidsoftware.xmldoc.xml.{Extractor, GenericElement}

// Child fields are `maybe` because XmlDoc looks for a missing required field at any depth
// (docs/decisions/F5-xmldoc-on-spl.md).

private[spl] final case class IdRoot(_root: String) derives Extractor
private[spl] final case class RawValue(_value: String) derives Extractor
private[spl] final case class Code(_code: String) derives Extractor

private[spl] final case class Section(
    maybeCode: Option[Code],
    maybeTitle: Option[GenericElement],
    maybeText: Option[GenericElement],
    component: Seq[SectionComponent]
):
  def code: Option[String] = maybeCode.map(_._code)
  def subsections: Seq[Section] = component.flatMap(_.maybeSection)

private[spl] object Section:
  given Extractor[Section] = Extractor.derived // a given, because the type is recursive

private[spl] final case class SectionComponent(maybeSection: Option[Section]) derives Extractor
private[spl] final case class StructuredBody(component: Seq[SectionComponent]) derives Extractor
private[spl] final case class BodyComponent(structuredBody: StructuredBody) derives Extractor

private[spl] final case class SplDocument(
    maybeSetId: Option[IdRoot],
    maybeVersionNumber: Option[RawValue],
    maybeEffectiveTime: Option[RawValue],
    maybeTitle: Option[GenericElement],
    component: BodyComponent
) derives Extractor:
  def topSections: Seq[Section] = component.structuredBody.component.flatMap(_.maybeSection)

// Product data, whose depth varies.
private[spl] final case class IngredientSubstance(maybeName: Option[GenericElement]) derives Extractor
private[spl] final case class Ingredient(
    _classCode: String,
    maybeIngredientSubstance: Option[IngredientSubstance]
) derives Extractor

/** The form before mid-2009. */
private[spl] final case class OldActiveIngredient(maybeActiveIngredientSubstance: Option[IngredientSubstance])
    derives Extractor
private[spl] final case class Approval(maybeCode: Option[Code]) derives Extractor
private[spl] final case class GenericMedicine(maybeName: Option[GenericElement]) derives Extractor
private[spl] final case class EntityWithGeneric(maybeGenericMedicine: Option[GenericMedicine])
    derives Extractor
private[spl] final case class Product(
    maybeName: Option[GenericElement],
    maybeAsEntityWithGeneric: Option[EntityWithGeneric]
) derives Extractor
