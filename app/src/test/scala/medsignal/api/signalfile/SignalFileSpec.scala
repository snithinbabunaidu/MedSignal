package medsignal.api.signalfile

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import java.sql.{Connection, DriverManager}
import java.time.LocalDateTime
import java.util.UUID
import java.util.zip.{ZipEntry, ZipFile, ZipOutputStream}

import scala.jdk.CollectionConverters.*
import scala.util.Using

import cats.effect.unsafe.implicits.global
import doobie.implicits.*
import medsignal.api.{ApiSpecBase, SignalRow}
import medsignal.api.home.HomePage
import org.scalatest.OneInstancePerTest

/** A signals file made from one database and loaded into another. `ApiSpecBase` is the database it is made
  * from; the hospital's is a new, empty one.
  */
class SignalFileSpec extends ApiSpecBase with OneInstancePerTest:

  private val now = LocalDateTime.of(2027, 1, 1, 12, 0)
  private val folder = Files.createTempDirectory("signalfile")
  private val hospitalUrl =
    s"jdbc:h2:mem:${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"

  private def in[A](url: String)(use: Connection => A): A =
    Using.resource(DriverManager.getConnection(url, "sa", ""))(use)

  // the seed has the tables of the first versions only
  in(url)(c => SignalTables.all.flatMap(_.ddl).foreach(SignalFile.execute(c, _)))

  private def count(url: String, query: String): Long = in(url)(SignalFile.one(_, query)(_.getLong(1)))

  private def make(name: String = "a.zip", at: LocalDateTime = now): Path =
    val file = folder.resolve(name)
    in(url)(ExportSignals.write(_, file, at))
    file

  private def load(file: Path, older: Boolean = false, at: LocalDateTime = now): Manifest =
    in(hospitalUrl)(
      LoadSignals.load(_, LoadSignals.Source(file, "a.zip", ExportSignals.digestOf(file)), at, older)
    )

  private def refused(body: => Any): String = intercept[SignalFileProblem](body).getMessage

  /** The file with one entry changed, or left out. */
  private def altered(file: Path, entry: String)(change: String => Option[String]): Path =
    val out = folder.resolve(s"altered-${UUID.randomUUID()}.zip")
    Using.resources(new ZipFile(file.toFile), new ZipOutputStream(Files.newOutputStream(out))) { (from, to) =>
      from.entries.asScala.foreach { e =>
        val text = new String(from.getInputStream(e).readAllBytes(), UTF_8)
        (if e.getName == entry then change(text) else Some(text)).foreach { kept =>
          to.putNextEntry(new ZipEntry(e.getName))
          to.write(kept.getBytes(UTF_8))
          to.closeEntry()
        }
      }
    }
    out

  behavior of "a signals file"

  it should "carry every row of every table, and load again" in {
    sql(
      """INSERT INTO term_group VALUES ('tab' || CHR(9) || 'here', 'a\b' || CHR(10) || 'c' || CHR(13) || '\N')"""
    )
    val file = make()
    val manifest = load(file)
    manifest.newestQuarter shouldBe defined
    for table <- SignalTables.all do
      val rows = count(url, s"SELECT COUNT(*) FROM ${table.name}")
      count(hospitalUrl, s"SELECT COUNT(*) FROM ${table.name}") shouldBe rows
      count(
        hospitalUrl,
        s"SELECT row_count FROM publish_state WHERE table_name = '${table.name}'"
      ) shouldBe rows
    count(hospitalUrl, "SELECT COUNT(*) FROM signal") should be > 0L
    def dump(u: String, query: String) = in(u)(c =>
      Using.resource(c.createStatement().executeQuery(query)) { r =>
        val n = r.getMetaData.getColumnCount
        Iterator.continually(r).takeWhile(_.next()).map(x => (1 to n).map(x.getString)).toList
      }
    )
    for query <- List(
        "SELECT * FROM signal ORDER BY rxcui, term",
        "SELECT * FROM labeled_reaction ORDER BY set_id, version, term, extractor_version",
        "SELECT * FROM term_group ORDER BY term"
      )
    do dump(hospitalUrl, query) shouldBe dump(url, query)
    load(file)
    count(hospitalUrl, "SELECT COUNT(*) FROM signal_file_load") shouldBe 2L
  }

  it should "leave out the decisions of whoever made it, and what the AI cost them" in {
    sql("DELETE FROM signal_priority; INSERT INTO signal_priority SELECT rxcui, term, 2, FALSE FROM signal")
    sql("UPDATE signal SET triage_status = 'dismiss' WHERE term = 'KETOACIDOSIS'")
    sql("INSERT INTO ai_label_read VALUES ('6809', 's', 1, 1, 1, 0, 1, 0, 'm', 1, 12.5, NULL)")
    sql("""INSERT INTO triage_event (event_id, rxcui, term, decision, note, user_name, decided_at) VALUES
          ('mine', '6809', 'KETOACIDOSIS', 'dismiss', 'secret', 'me', CURRENT_TIMESTAMP)""")
    val dismissed = count(url, "SELECT COUNT(*) FROM signal WHERE triage_status = 'dismiss'")
    dismissed should be > 0L
    load(make())
    count(hospitalUrl, "SELECT COUNT(*) FROM signal WHERE triage_status <> 'open'") shouldBe 0L
    count(hospitalUrl, "SELECT COUNT(*) FROM signal_priority WHERE queued") shouldBe dismissed
    count(hospitalUrl, "SELECT COUNT(*) FROM ai_label_read WHERE cost_usd IS NULL") shouldBe 1L
    in(hospitalUrl)(SignalFile.tables).keySet should not contain "triage_event"
  }

  it should "replace what was there, and empty a table the file does not have" in {
    sql("INSERT INTO ai_score VALUES ('m', 1, 'set', 1, 0.5, 0.5, 0, NULL)")
    load(make())
    count(hospitalUrl, "SELECT COUNT(*) FROM ai_score") shouldBe 1L
    sql("DROP TABLE ai_score")
    sql("DELETE FROM signal WHERE term = 'KETOACIDOSIS'")
    load(make("b.zip"))
    count(hospitalUrl, "SELECT COUNT(*) FROM ai_score") shouldBe 0L
    count(hospitalUrl, "SELECT COUNT(*) FROM signal WHERE term = 'KETOACIDOSIS'") shouldBe 0L
  }

  it should "be refused when damaged, cut short or something else, and change nothing" in {
    val file = make()
    load(file)
    val before = count(hospitalUrl, "SELECT COUNT(*) FROM signal")
    refused(load(altered(file, "signal.tsv")(t => Some(t.replaceFirst("\t", "0\t"))))) should include(
      "damaged"
    )
    refused(
      load(altered(file, "signal.tsv")(t => Some(t.linesIterator.drop(1).mkString("", "\n", "\n"))))
    ) should
      include("damaged")
    refused(load(altered(file, "drug.tsv")(_ => None))) should include("damaged")
    refused(load(altered(file, "manifest.json")(_ => None))) should include("not a signals file")
    refused(
      load(altered(file, "manifest.json")(t => Some(t.replace("\"version\" : 1", "\"version\" : 2"))))
    ) should
      include("update MedSignal")
    refused(
      load(altered(file, "manifest.json")(t => Some(t.replace("\"set_aside\"", "\"app_user\""))))
    ) should
      include("does not know: app_user")
    val cut = folder.resolve("cut.zip")
    Files.write(cut, Files.readAllBytes(file).dropRight(200))
    refused(load(cut)) should include("damaged")
    Files.write(cut, "hello".getBytes(UTF_8))
    refused(load(cut)) should include("not a signals file")
    count(hospitalUrl, "SELECT COUNT(*) FROM signal") shouldBe before
    count(hospitalUrl, "SELECT COUNT(*) FROM signal_file_load") shouldBe 1L
  }

  it should "leave the previous signals when a row cannot be stored" in {
    load(make())
    val before = count(hospitalUrl, "SELECT COUNT(*) FROM signal")
    // two equal keys pass every check of the file and are refused by the database
    sql("ALTER TABLE set_aside DROP CONSTRAINT IF EXISTS set_aside_pkey")
    val file = folder.resolve("twice.zip")
    in(url) { c =>
      SignalFile.execute(c, "CREATE TABLE copied AS SELECT * FROM set_aside")
      SignalFile.execute(c, "DROP TABLE set_aside")
      SignalFile.execute(c, "ALTER TABLE copied RENAME TO set_aside")
      SignalFile.execute(c, "INSERT INTO set_aside VALUES ('1', 'X', 1), ('1', 'X', 1)")
      SignalFile.execute(c, "DELETE FROM signal WHERE term = 'KETOACIDOSIS'")
      ExportSignals.write(c, file, now)
    }
    intercept[java.sql.SQLException](load(file))
    count(hospitalUrl, "SELECT COUNT(*) FROM signal") shouldBe before
    count(hospitalUrl, "SELECT COUNT(*) FROM signal_file_load") shouldBe 1L
  }

  it should "refuse an older file unless told otherwise" in {
    sql(
      """CREATE TABLE IF NOT EXISTS publish_state (table_name VARCHAR PRIMARY KEY, row_count BIGINT NOT NULL,
          fingerprint VARCHAR NOT NULL, published_at TIMESTAMP NOT NULL)"""
    )
    sql(
      "DELETE FROM publish_state; INSERT INTO publish_state VALUES ('signal', 1, 'x', TIMESTAMP '2026-06-01 00:00:00')"
    )
    val old = make("old.zip")
    sql("UPDATE publish_state SET published_at = TIMESTAMP '2026-09-01 00:00:00'")
    load(make("new.zip"))
    refused(load(old)) should (include("older") and include("2026-06-01") and include("2026-09-01"))
    load(old, older = true).publishedAt should startWith("2026-06-01")
  }

  it should "not be made from a database without signals, nor over a file that exists" in {
    val file = make()
    refused(make()) should include("exists already")
    refused(in(hospitalUrl)(ExportSignals.write(_, folder.resolve("x.zip"), now))) should include(
      "no published"
    )
    Files.exists(folder.resolve("x.zip")) shouldBe false
    Files.exists(file) shouldBe true
  }

  "the tables of a signals file" should "be the ones the pipeline publishes" in {
    val root = Iterator
      .iterate(Paths.get("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .find(p => Files.exists(p.resolve("build.sbt")))
      .getOrElse(cancel("not run from the repository"))
    val sources = Using.resource(Files.walk(root.resolve("pipeline/src/main/scala/medsignal/publish"))) {
      _.iterator.asScala.filter(_.toString.endsWith(".scala")).map(Files.readString).mkString("\n")
    }
    val text = sources.replaceAll("\\n\\s*\\|?", " ").replaceAll("\\s+", " ")
    def columns(ddl: String) = ddl
      .replaceAll("PRIMARY KEY \\([^)]*\\)", "")
      .replace(" PRIMARY KEY", "")
      .split(",")
      .map(_.trim.stripSuffix(" NOT NULL"))
      .filter(_.nonEmpty)
      .toSet
    for table <- SignalTables.all do
      val start = s"CREATE TABLE IF NOT EXISTS ${table.name} ("
      val from = text.indexOf(start)
      withClue(s"${table.name}: ") {
        from should be >= 0
        val body = text.substring(from + start.length)
        var depth = 1
        val end = body.indexWhere { c =>
          if c == '(' then depth += 1 else if c == ')' then depth -= 1
          depth == 0
        }
        columns(body.take(end)) shouldBe columns(table.ddl.head.stripPrefix(start).stripSuffix(")"))
      }
  }

  behavior of "the site's own drug list"

  private def rows(path: String) = as[List[SignalRow]](get(path)._2)

  it should "limit the home page and, when asked, the list of signals" in {
    sql(
      """CREATE TABLE IF NOT EXISTS site_formulary (line_no INT NOT NULL, name VARCHAR, ndc VARCHAR, rxcui VARCHAR)"""
    )
    val all = rows("/api/signals?labeled=unlabeled")
    val one = all.head
    get("/api/signals/drugs")._2.isNull shouldBe true
    rows("/api/signals?labeled=unlabeled&drugs=ours") shouldBe all
    sql(
      s"INSERT INTO site_formulary VALUES (1, '${one.drugName.toUpperCase} HCL 500 MG TAB', NULL, NULL), (2, 'Unheard of', NULL, NULL), (3, NULL, '00093-7214-01', NULL)"
    )
    val ours = all.filter(_.signal.rxcui == one.signal.rxcui)
    rows("/api/signals?labeled=unlabeled&drugs=ours") shouldBe ours
    rows("/api/signals?labeled=unlabeled") shouldBe all
    val page = as[HomePage](get("/api/home")._2)
    val figures = page.signals.getOrElse(fail("no signals"))
    figures.count shouldBe ours.size.toLong
    figures.list.map(l => (l.covered, l.missing, l.missingNames, l.ndcOnly)) shouldBe
      Some((1, 1, List("Unheard of"), 1))
    page.answers.signals should include("1 drug of your list")
    sql("DELETE FROM site_formulary WHERE line_no = 1")
    as[HomePage](get("/api/home")._2).answers.signals should include("cover none of the drugs")
  }

  it should "no longer count a signal once it is dismissed here" in {
    val before = rows("/api/signals?labeled=unlabeled")
    val s = before.head.signal
    sql(s"""INSERT INTO triage_event (event_id, rxcui, term, decision, user_name, decided_at) VALUES
          ('d', '${s.rxcui}', '${s.term.replace("'", "''")}', 'dismiss', 'nb', CURRENT_TIMESTAMP)""")
    rows("/api/signals?labeled=unlabeled").map(_.signal.term) shouldBe before.tail.map(_.signal.term)
    as[HomePage](get("/api/home")._2).signals.map(_.count) shouldBe Some(before.size - 1L)
  }
