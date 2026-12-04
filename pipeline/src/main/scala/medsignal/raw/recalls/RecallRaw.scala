package medsignal.raw.recalls

import org.apache.spark.sql.types.{ArrayType, StringType, StructField, StructType}

/** Row of `raw.recall_raw`, as published: dates stay `yyyyMMdd` strings. Key `recall_number`. */
final case class RecallRaw(
    recall_number: String,
    classification: String,
    status: String,
    reason_for_recall: String,
    product_description: String,
    recalling_firm: String,
    recall_initiation_date: String,
    report_date: String,
    termination_date: Option[String],
    openfda_rxcui: Seq[String]
)

object RecallRaw {

  /** The fields a record must have. */
  val required: Seq[String] = Seq(
    "recall_number",
    "classification",
    "status",
    "reason_for_recall",
    "product_description",
    "recalling_firm",
    "recall_initiation_date",
    "report_date"
  )

  private val record = StructType(
    (required :+ "termination_date").map(StructField(_, StringType)) :+
      StructField("openfda", StructType(Seq(StructField("rxcui", ArrayType(StringType)))))
  )

  /** A bulk file or an API page. */
  val fileSchema: StructType = StructType(Seq(StructField("results", ArrayType(record))))
}
