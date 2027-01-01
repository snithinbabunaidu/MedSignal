package medsignal.api.ai

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import doobie.*
import doobie.implicits.*

/** The three tables the pipeline publishes for the AI reading, and rows to put in them. */
object AiTables:

  val create: List[String] = List(
    """CREATE TABLE ai_finding (rxcui VARCHAR NOT NULL, term VARCHAR NOT NULL, set_id VARCHAR NOT NULL,
         version INT NOT NULL, loinc VARCHAR, negated BOOLEAN, passage VARCHAR, start_offset INT,
         end_offset INT, comparison VARCHAR NOT NULL, model VARCHAR NOT NULL, prompt_version INT NOT NULL,
         read_at TIMESTAMP, PRIMARY KEY (rxcui, term))""",
    """CREATE TABLE ai_label_read (rxcui VARCHAR PRIMARY KEY, set_id VARCHAR NOT NULL, version INT NOT NULL,
         sections_total INT NOT NULL, sections_read INT NOT NULL, sections_failed INT NOT NULL,
         claims INT NOT NULL, quotes_missing INT NOT NULL, model VARCHAR, prompt_version INT,
         cost_usd DOUBLE PRECISION, read_at TIMESTAMP)""",
    """CREATE TABLE ai_score (model VARCHAR NOT NULL, prompt_version INT NOT NULL, checked_set VARCHAR NOT NULL,
         labels INT, precision_score DOUBLE PRECISION, recall_score DOUBLE PRECISION, quotes_missing INT,
         scored_at TIMESTAMP)"""
  )

  val GangreneQuote =
    "Cases of necrotizing fasciitis of the perineum (Fournier's gangrene) have been reported."
  val PancreatitisQuote = "No cases of pancreatitis were observed."

  private def text(value: String): String = value.replace("'", "''")

  /** Where a quote stands in its label section, in these rows. */
  val SectionOffset = 1200

  /** One finding as the pipeline writes it: the passage is the quote, and the offsets are its positions in
    * the label section. A `rules_only` row may have no passage.
    */
  def finding(
      rxcui: String,
      term: String,
      setId: String,
      version: Int,
      comparison: String,
      quote: Option[String] = None,
      negated: Boolean = false
  ): String =
    val stored = quote.fold("NULL")(q => s"'${text(q)}'")
    val start = quote.fold("NULL")(_ => SectionOffset.toString)
    val end = quote.fold("NULL")(q => (SectionOffset + q.length).toString)
    s"""INSERT INTO ai_finding VALUES ('$rxcui', '${text(term)}', '$setId', $version, '34084-4', $negated,
       $stored, $start, $end, '$comparison', 'reader-model', 1, TIMESTAMP '2026-12-20 04:00:00')"""

  def read(rxcui: String, setId: String, version: Int, total: Int, done: Int, failed: Int = 0): String =
    s"""INSERT INTO ai_label_read VALUES ('$rxcui', '$setId', $version, $total, $done, $failed, 12, 1,
       'reader-model', 1, 0.02, TIMESTAMP '2026-12-20 04:00:00')"""

  /** One finding of each comparison, on the seed's signals; one label read in full, one in part, one not. */
  val publish: List[String] = create ++ List(
    finding("1373458", "FOURNIER'S GANGRENE", "set-can", 7, "ai_only", Some(GangreneQuote)),
    finding("1373458", "KETOACIDOSIS", "set-can", 7, "both", Some("Ketoacidosis has occurred.")),
    finding("6809", "LACTIC ACIDOSIS", "set-met", 12, "rules_only"),
    finding("6809", "PANCREATITIS", "set-met", 12, "negation_differs", Some(PancreatitisQuote)),
    read("1373458", "set-can", 7, 3, 3),
    read("6809", "set-met", 12, 4, 3, 1),
    read("1488564", "set-emp", 3, 2, 0),
    """INSERT INTO ai_score VALUES ('reader-model', 1, 'checked', 20, 0.9, 0.75, 2,
         TIMESTAMP '2026-12-21 04:00:00')"""
  )

  def run(xa: Transactor[IO], statements: List[String]): Unit =
    statements.foreach(s => Fragment.const(s).update.run.transact(xa).unsafeRunSync())
