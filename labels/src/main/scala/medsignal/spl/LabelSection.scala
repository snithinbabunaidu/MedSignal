package medsignal.spl

import com.phasmidsoftware.xmldoc.json.SparkSchema
import io.circe.Encoder

/** One wanted section of one label version. Names and order are the contract with the pipeline. */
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

object LabelSection:
  /** Boxed warning, warnings and precautions, adverse reactions, drug interactions; then the old-format
    * warnings and precautions.
    */
  val wantedCodes: Set[String] = Set("34066-1", "43685-7", "34084-4", "34073-7", "34071-1", "42232-9")

/** A label that gave no records. `raw` is the first 500 characters of the file. */
final case class LabelReject(file: String, reason: String, raw: String) derives Encoder.AsObject
