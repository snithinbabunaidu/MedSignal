package medsignal.api.scan

import cats.effect.unsafe.implicits.global
import doobie.*
import doobie.implicits.*
import doobie.implicits.javatimedrivernative.*
import medsignal.api.{AppConfig, Database}
import medsignal.api.impact.{Impact, Item}
import medsignal.api.site.{Notice, NoticeCode, WatchRoutes}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** Over a real database, loading only the candidates must find exactly what `Impact` finds over every open
  * recall. Runs only when `MEDSIGNAL_SCAN_DB` gives the JDBC URL of a copy of one.
  */
class RealDataSpec extends AnyFlatSpec with should.Matchers:

  behavior of "the candidate recalls on real data"

  it should "hold every recall Impact reports" in {
    val url = sys.env.get("MEDSIGNAL_SCAN_DB")
    assume(url.isDefined, "MEDSIGNAL_SCAN_DB is not set")
    val xa = Database.transactor(AppConfig(url.get + ";DB_CLOSE_DELAY=-1", "sa", "", 0))
    def run[A](c: ConnectionIO[A]): A = c.transact(xa).unsafeRunSync()

    val open = run((WatchRoutes.NoticeColumns ++ fr"WHERE" ++ WatchRoutes.Open).query[Notice].to[List])
    val numbers = open.map(_.recallNumber).toSet
    val codes = run(
      sql"""SELECT recall_number, kind, code, field, found, found_at FROM recall_code
            ORDER BY recall_number, field, found_at, code"""
        .query[NoticeCode]
        .to[List]
    ).filter(c => numbers(c.recallNumber)).groupBy(_.recallNumber)

    val random = new scala.util.Random(7)
    val ndcs = codes.values.flatten
      .filter(_.kind.startsWith("ndc"))
      .toVector
      .sortBy(c => (c.recallNumber, c.code))
    val lots = codes.values.flatten.filter(_.kind == "lot").map(_.code).toVector.sorted
    def words(n: Notice, count: Int) =
      n.productText.getOrElse("").split("[ ,]+").take(count).mkString(" ")
    def lotOf(number: String) = codes.getOrElse(number, Nil).find(_.kind == "lot").map(_.code)

    // NDCs of each kind, names with and without an NDC, an NDC no recall has, and other recalls' lots
    val fromCodes = random.shuffle(ndcs).take(300).toList.map { c =>
      val forms = c.kind match
        case "ndc11" => List(c.code)
        case "ndc9"  => List(c.code + "01")
        case _       => Barcode.elevenDigitForms(c.code)
      (forms, List.empty[String], lotOf(c.recallNumber))
    }
    val tenDigit = ndcs.toList
      .filter(_.kind == "ndc10")
      .map(c => (Barcode.elevenDigitForms(c.code), List.empty[String], Option.empty[String]))
    val named = random.shuffle(open.sortBy(_.recallNumber)).take(200).zipWithIndex.map { (n, i) =>
      val ndc = if i % 2 == 0 then Nil else List(ndcs(random.nextInt(ndcs.size)).code.padTo(11, '1'))
      val lot = if i % 3 == 0 then Some(lots(random.nextInt(lots.size))) else lotOf(n.recallNumber)
      (ndc, List(words(n, 1 + i % 2)), lot)
    }
    val other = List(
      (List("99999999999"), Nil, None),
      (Nil, List("100%"), None),
      (Nil, List("a_b"), None),
      (Nil, List("Sodium Chloride"), Some("ABC123"))
    )
    val questions = fromCodes ++ tenDigit ++ named ++ other

    val totals = questions.map { (forms, names, lot) =>
      val known = run(ScanStore.named(names.filter(_.trim.length >= 3)))
      val items = for
        n <- if forms.isEmpty then List(None) else forms.map(Some(_))
        m <- if known.isEmpty then List(None) else known.map(Some(_))
      yield Item(n, lot, m.map(_.name), m.flatMap(_.rxcui))
      val expected = items.flatMap(Impact.all(_, open, codes)).map(_.recallNumber).toSet

      val (notices, loaded) = run(ScanStore.candidates(forms, known))
      val asked = Asked(forms, known, lot.toList, lotCertain = true)
      val found = Check.findings(asked, notices, loaded)
      withClue(s"$forms $names $lot: ") {
        found.map(_.recallNumber).toSet shouldBe expected
        found shouldBe Check.findings(asked, open, codes)
        if items.sizeIs == 1 then found shouldBe Impact.all(items.head, open, codes)
      }
      (notices.size, expected.size)
    }
    info(
      s"${questions.size} questions over ${open.size} open recalls: ${totals.map(_._2).sum} findings, " +
        s"at most ${totals.map(_._1).max} recalls loaded, mean ${totals.map(_._1).sum / totals.size}"
    )
  }
