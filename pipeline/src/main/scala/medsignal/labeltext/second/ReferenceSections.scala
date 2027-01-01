package medsignal.labeltext.second

import medsignal.clean.labels.LabelVersion
import medsignal.common.{Delta, Tables}
import medsignal.labeltext.labeled.{LabeledStatus, ReferenceLabelRef}
import medsignal.labeltext.sentences.Sentences
import medsignal.raw.labels.LabelSection
import medsignal.raw.reference.formulary.FormularyDrug
import org.apache.spark.sql.SparkSession

/** The reference labels of the formulary drugs and their searched sections: what the second reader reads. */
object ReferenceSections {

  /** The references, ordered by drug, and the sections of their label versions, selected as the rule-based
    * reader selects them. Both are empty on a machine without the label tables.
    */
  def load(runId: String)(implicit spark: SparkSession): (Seq[ReferenceLabelRef], Seq[LabelSection]) = {
    import spark.implicits._
    val inputs = Seq(Tables.clean("label_version"), Tables.raw("label_section"), Tables.raw("formulary"))
    if (!inputs.forall(Delta.exists)) (Nil, Nil)
    else {
      val versions = Delta.read[LabelVersion](Tables.clean("label_version"))
      val sections = Delta.read[LabelSection](Tables.raw("label_section"))
      val formulary =
        Delta.read[FormularyDrug](Tables.raw("formulary")).map(_.rxcui).distinct().collect().toSet
      val refs = LabeledStatus
        .references(versions, sections)
        ._1
        .filter(r => formulary.contains(r.rxcui))
        .sortBy(_.rxcui)
      val keys = refs.map(r => (r.setId, r.version)).distinct.toDF("setId", "version")
      val (selected, _) = Sentences.select(
        sections.join(keys, Seq("setId", "version"), "left_semi").as[LabelSection],
        versions.join(keys, Seq("setId", "version"), "left_semi").as[LabelVersion],
        runId
      )
      (refs, selected.collect().toSeq.sortBy(s => (s.setId, s.version, s.loinc)))
    }
  }
}
