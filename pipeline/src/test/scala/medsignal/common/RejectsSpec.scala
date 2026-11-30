package medsignal.common

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

class RejectsSpec extends AnyFlatSpec with should.Matchers with SparkTestSession {

  import spark.implicits._

  behavior of "Rejects"

  it should "append to ops rejects on write" in {
    val first = Reject("faers", "2024Q3/DRUG.txt", 12L, "a$b", "expected 20 fields, found 2", "run-1")
    val second = Reject("faers", "clean.case", 0L, "c$d", "missing caseid; bad caseversion: x", "run-2")
    Rejects.write(Seq(first).toDS())
    Rejects.write(Seq(second).toDS())
    Delta.read[Reject](Tables.ops("rejects")).collect().toSet shouldBe Set(first, second)
  }

  it should "accept an empty dataset" in {
    val before = Delta.read[Reject](Tables.ops("rejects")).count()
    Rejects.write(spark.emptyDataset[Reject])
    Delta.read[Reject](Tables.ops("rejects")).count() shouldBe before
  }
}
