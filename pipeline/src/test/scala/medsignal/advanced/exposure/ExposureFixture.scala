package medsignal.advanced.exposure

import scala.reflect.runtime.universe.TypeTag

import medsignal.clean.casedetail.{CaseDrug, CaseReaction}
import medsignal.clean.cases.Case
import medsignal.common.SparkTestSession
import medsignal.identity.DrugXref
import medsignal.raw.partd.PartDDrug
import medsignal.signals.signal.Signal
import org.apache.spark.sql.{Dataset, Encoder, Encoders}
import org.scalatest.Suite

/** The rows of `src/test/resources/V8`: three drugs, ten cases in 2022 to 2024, Part D claims for 2023 and
  * 2024.
  *
  * Metformin (6809) has two brand lines in 2023 and one in 2024, and shares a combination product with
  * canagliflozin (1373458). Sitagliptin (593411) has 900 claims, below the default minimum. `Zzyzx Compound`
  * does not resolve. Case 7 was received in 2022, a year without Part D data; case 10 has a drug (999) that
  * Part D does not list.
  */
object ExposureFixture {

  val Metformin: String = "6809"
  val Canagliflozin: String = "1373458"
  val Sitagliptin: String = "593411"

  val MinClaims: Long = 1000L

  /** A signal row for a pair; only the key matters to this task. */
  def signal(pair: DrugTerm): Signal =
    Signal(
      pair.rxcui,
      pair.term,
      a = 3L,
      b = 97L,
      c = 100L,
      d = 9800L,
      prr = 2.5,
      chiSquare = 12.0,
      ror = 2.8,
      rorLower = 1.6,
      rorUpper = 4.9,
      seriousShare = 0.4,
      growth4q = 0.2,
      score = 1.1,
      firstFlaggedQuarter = None,
      indicationFlag = false,
      spikeFlag = false,
      labeledStatus = Signal.NoLabel,
      decidingSetId = None,
      decidingVersion = None,
      passage = None,
      sectionsSearched = Seq.empty,
      triageStatus = Signal.Open
    )
}

trait ExposureFixture extends SparkTestSession { self: Suite =>

  import spark.implicits._

  private def fixture[T <: Product: Encoder: TypeTag](name: String): Dataset[T] =
    spark.read.schema(Encoders.product[T].schema).json(resource(s"V8/$name.jsonl")).as[T]

  def partd: Dataset[PartDDrug] = fixture[PartDDrug]("partd_drug")
  def xref: Dataset[DrugXref] = fixture[DrugXref]("drug_xref")
  def cases: Dataset[Case] = fixture[Case]("case")
  def caseDrug: Dataset[CaseDrug] = fixture[CaseDrug]("case_drug")
  def caseReaction: Dataset[CaseReaction] = fixture[CaseReaction]("case_reaction")
  def signalPairs: Dataset[DrugTerm] = fixture[DrugTerm]("signal_pairs")
}
