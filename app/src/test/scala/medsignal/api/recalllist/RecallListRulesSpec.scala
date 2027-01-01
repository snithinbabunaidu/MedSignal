package medsignal.api.recalllist

import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class RecallListRulesSpec extends AnyFlatSpec with Matchers:

  behavior of "the recall list rules"

  it should "default to open recalls, fifty to a page" in {
    RecallListRules.query(Map.empty) shouldBe Right(RecallQuery(None, None, true, 1, 50))
  }

  it should "read the filters, cap the size and refuse what means nothing" in {
    RecallListRules.query(
      Map("view" -> "all", "status" -> "all", "page" -> "0", "size" -> "5000")
    ) shouldBe Right(RecallQuery(None, None, false, 1, 100))
    List("view" -> "ours", "status" -> "closed", "page" -> "two").foreach { p =>
      RecallListRules.query(Map(p)).isLeft shouldBe true
    }
  }

  it should "read an NDC typed with or without dashes" in {
    RecallListRules.ndcForms("0591-2170-19") shouldBe List("0591217019", "00591217019")
    RecallListRules.ndcForms("00591-2170") shouldBe List("005912170")
    RecallListRules.ndcForms("cisplatin") shouldBe Nil
    RecallListRules.ndcForms("D-0001-2026") shouldBe Nil
  }
