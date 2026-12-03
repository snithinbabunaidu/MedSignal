package medsignal.raw.trials

import medsignal.common.{Delta, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.SparkSession

object FormularyNames {

  /** (rxcui, ingredient) of every formulary drug, sorted by rxcui. */
  def read()(implicit spark: SparkSession): Seq[(String, String)] = {
    import spark.implicits._
    Delta
      .readOrEmpty[FormularyDrug](Tables.raw("formulary"))
      .map(d => (d.rxcui, d.ingredient))
      .collect()
      .toSeq
      .sortBy(_._1)
  }
}
