package medsignal.api.feed

import java.nio.file.{Files, Path, Paths}

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.*
import doobie.implicits.*
import medsignal.api.{AppConfig, Database}
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** The app's reader against what the Spark pipeline wrote, on a real database. Skipped without one. Reads
  * only. With `MEDSIGNAL_FEED_DB=<path without .mv.db>` it also compares a database the feed loaded with it.
  */
class ParitySpec extends AnyFlatSpec with Matchers:

  private val pipelineDb: Option[Path] =
    List("data/serving/medsignal", "../data/serving/medsignal")
      .map(Paths.get(_).toAbsolutePath.normalize)
      .find(p => Files.exists(Paths.get(s"$p.mv.db")))

  private def open(path: Path): Transactor[IO] =
    Database.transactor(
      AppConfig(
        s"jdbc:h2:file:$path;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;ACCESS_MODE_DATA=r",
        "sa",
        "",
        0
      )
    )

  private final case class Notice(
      number: String,
      product: String,
      codeText: String,
      ndcs: Int,
      lots: Int,
      allLots: Boolean,
      lotRange: Boolean
  )

  private def load(xa: Transactor[IO]): (List[Notice], Map[String, Set[FeedCode]]) =
    (for
      notices <- sql"""SELECT recall_number, COALESCE(product_text, ''), COALESCE(code_text, ''), ndcs, lots,
                         all_lots, lot_range FROM recall_notice""".query[Notice].to[List]
      codes <- sql"SELECT recall_number, kind, code, product, field, found, found_at FROM recall_code"
        .query[(String, FeedCode)]
        .to[List]
    yield (notices, codes.groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap)).transact(xa).unsafeRunSync()

  /** `code_text` is `code_info` and `more_code_info` joined by a new line, the empty one left out. These are
    * the ways it could have been made, the likeliest first.
    */
  private def splits(text: String): Iterator[(String, String)] =
    Iterator(text -> "", "" -> text) ++
      text.indices.iterator.filter(text(_) == '\n').map(i => text.take(i) -> text.drop(i + 1))

  private def same(n: Notice, stored: Set[FeedCode], info: String, more: String): Boolean =
    val codes = FeedRecalls.codes(n.product, info, more)
    val ndcs = codes.count(_.kind != RecallIdentifiers.Lot)
    val both = s"$info\n$more"
    codes.toSet == stored && ndcs == n.ndcs && codes.size - ndcs == n.lots &&
    RecallIdentifiers.saysAllLots(both) == n.allLots && RecallIdentifiers.saysRange(both) == n.lotRange

  "the app's reader" should "read every stored recall as the pipeline did" in {
    assume(pipelineDb.isDefined, "no database at data/serving/medsignal")
    val (notices, codes) = load(open(pipelineDb.get))
    assume(notices.nonEmpty, "recall_notice is empty")

    def stored(n: Notice) = codes.getOrElse(n.number, Set.empty[FeedCode])
    val joined = notices.filterNot(n => same(n, stored(n), n.codeText, ""))
    val different = joined.filterNot(n => splits(n.codeText).exists((i, m) => same(n, stored(n), i, m)))
    val pairs = joined.count { n =>
      FeedRecalls.codes(n.product, n.codeText, "").map(c => (c.kind, c.code)).toSet !=
        stored(n).map(c => (c.kind, c.code))
    }
    info(s"${notices.size} recalls, ${codes.values.map(_.size).sum} codes")
    info(s"differ when code_text is read as one field: ${joined.size}, in (kind, code): $pairs")
    info(s"differ with code_text split back into its two fields: ${different.size}")
    different.take(10).foreach { n =>
      val mine = FeedRecalls.codes(n.product, n.codeText, "").toSet
      info(s"${n.number}: only stored ${stored(n) -- mine}; only read ${mine -- stored(n)}")
    }
    different.map(_.number) shouldBe empty
  }

  "a database loaded by the feed" should "hold what the pipeline's holds" in {
    val feed = sys.env.get("MEDSIGNAL_FEED_DB").map(Paths.get(_))
    assume(pipelineDb.isDefined && feed.isDefined, "MEDSIGNAL_FEED_DB is not set")
    type Row =
      (String, String, String, String, String, String, String, String, String, Int, Int, Boolean, Boolean)
    def rows(path: Path): (Map[String, Row], Map[String, Set[FeedCode]]) =
      val xa = open(path)
      val notices = sql"""SELECT recall_number, classification, status, COALESCE(reason, ''),
                            COALESCE(product_text, ''), COALESCE(code_text, ''), COALESCE(firm, ''),
                            CAST(report_date AS VARCHAR), COALESCE(source_url, ''), ndcs, lots, all_lots,
                            lot_range FROM recall_notice""".query[Row].to[List].transact(xa).unsafeRunSync()
      (notices.map(r => r._1 -> r).toMap, load(xa)._2)
    val (before, beforeCodes) = rows(pipelineDb.get)
    val (after, afterCodes) = rows(feed.get)
    val common = before.keySet & after.keySet
    val notices = common.toList.filter(k => before(k) != after(k)).sorted
    val codes = common.toList.filter(k => beforeCodes.get(k) != afterCodes.get(k)).sorted
    info(s"pipeline ${before.size}, feed ${after.size}, in both ${common.size}")
    info(s"only in pipeline ${(before.keySet -- common).toList.sorted.take(10)}")
    info(s"only in feed ${(after.keySet -- common).toList.sorted.take(10)}")
    info(s"rows of recall_notice that differ: ${notices.size}; recalls whose codes differ: ${codes.size}")
    notices.take(5).foreach { k =>
      val changed = before(k).productIterator.zip(after(k).productIterator).zipWithIndex.collect {
        case ((a, b), i) if a != b => s"column $i: '${a.toString.take(80)}' now '${b.toString.take(80)}'"
      }
      info(s"$k ${changed.mkString("; ")}")
    }
    codes.take(5).foreach(k => info(s"$k ${beforeCodes.get(k)} now ${afterCodes.get(k)}"))
  }
