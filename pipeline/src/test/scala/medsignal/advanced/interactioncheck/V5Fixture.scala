package medsignal.advanced.interactioncheck

import scala.reflect.runtime.universe.TypeTag

import medsignal.advanced.interactions.InteractionSignal
import medsignal.clean.labels.LabelVersion
import medsignal.common.SparkTestSession
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.{Dataset, Encoder, Encoders}
import org.scalatest.Suite

/** The fixtures of `src/test/resources/V5/`: drug A (100) names warfarin in its current interactions section
  * only; B (200) has a section without names; C (300) has no interactions section; warfarin (400) names B and
  * the class of C; D (500) has no label.
  */
trait V5Fixture extends SparkTestSession { self: Suite =>

  import spark.implicits._

  val (drugA, drugB, drugC, warfarin, drugD) = ("100", "200", "300", "400", "500")

  private def fixture[T <: Product: Encoder: TypeTag](name: String): Dataset[T] =
    spark.read.schema(Encoders.product[T].schema).json(resource(s"V5/$name.json")).as[T]

  def formulary: Seq[FormularyDrug] = fixture[FormularyDrug]("formulary").collect().toSeq
  def versions: Dataset[LabelVersion] = fixture[LabelVersion]("label_version")
  def sections: Dataset[LabelSection] = fixture[LabelSection]("label_section")
  def signals: Dataset[InteractionSignal] = fixture[InteractionSignal]("interaction_signal")

  lazy val text: Map[String, String] = InteractionValidation.textByRxcui(sections, versions)
}
