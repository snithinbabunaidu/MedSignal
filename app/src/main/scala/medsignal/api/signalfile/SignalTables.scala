package medsignal.api.signalfile

/** What a column holds, and its type in both databases. */
enum Kind(val sql: String):
  case Text extends Kind("VARCHAR")
  case Whole extends Kind("INT")
  case Big extends Kind("BIGINT")
  case Number extends Kind("DOUBLE PRECISION")
  case Flag extends Kind("BOOLEAN")
  case Time extends Kind("TIMESTAMP")

final case class Column(name: String, kind: Kind, required: Boolean)

/** One table of a signals file.
  *
  * @param needed
  *   false for a table that a database may not have yet: it is then loaded empty
  * @param index
  *   the statements for the indexes the app's queries rely on
  * @param exported
  *   what is written in place of a column's own value
  */
final case class SignalTable(
    name: String,
    columns: List[Column],
    key: List[String],
    needed: Boolean,
    index: List[String] = Nil,
    exported: Map[String, String] = Map.empty
):
  val ddl: List[String] =
    val lines = columns.map(c => s"${c.name} ${c.kind.sql}${if c.required then " NOT NULL" else ""}")
    val keys = Option.when(key.nonEmpty)(s"PRIMARY KEY (${key.mkString(", ")})")
    s"CREATE TABLE IF NOT EXISTS $name (${(lines ++ keys).mkString(", ")})" :: index

/** The tables a signals file carries. The pipeline defines them (`medsignal.publish`); they are repeated here
  * because a hospital runs no pipeline, and because a file must never bring SQL of its own. A test compares
  * the two.
  *
  * Recalls are left out: every installation loads its own. Run metrics and change events are left out too:
  * they describe the machine that made the file.
  */
object SignalTables:

  import Kind.*

  extension (name: String)
    private def is(kind: Kind) = Column(name, kind, true)
    private def maybe(kind: Kind) = Column(name, kind, false)

  private val pair = List("rxcui".is(Text), "term".is(Text))
  private val pairKey = List("rxcui", "term")

  val all: List[SignalTable] = List(
    SignalTable(
      "drug",
      List("rxcui".is(Text), "name".is(Text), "drug_class".maybe(Text), "on_formulary".is(Flag)),
      List("rxcui"),
      needed = true
    ),
    SignalTable(
      "signal",
      pair ++ List("a", "b", "c", "d").map(_.is(Big)) ++
        List("prr", "chi_square", "ror", "ror_lower", "ror_upper", "serious_share", "growth4q", "score")
          .map(_.maybe(Number)) ++
        List(
          "first_flagged_quarter".maybe(Text),
          "indication_flag".is(Flag),
          "spike_flag".is(Flag),
          "labeled_status".is(Text),
          "deciding_set_id".maybe(Text),
          "deciding_version".maybe(Whole),
          "passage".maybe(Text),
          "sections_searched".is(Text),
          "triage_status".is(Text)
        ),
      pairKey,
      needed = true,
      index = List("CREATE INDEX IF NOT EXISTS signal_score ON signal(score DESC NULLS LAST, rxcui, term)"),
      // the decisions of whoever made the file are not the reader's
      exported = Map("triage_status" -> "'open'")
    ),
    SignalTable(
      "adverse_event_stat",
      pair ++ List(
        "quarter".is(Text),
        "cases".is(Big),
        "serious_cases".is(Big),
        "death_cases".is(Big),
        "cumulative_cases".is(Big)
      ),
      pairKey :+ "quarter",
      needed = true
    ),
    SignalTable(
      "labeled_reaction",
      List(
        "rxcui".is(Text),
        "set_id".is(Text),
        "version".is(Whole),
        "term".is(Text),
        "extractor_version".is(Text),
        "loinc".is(Text),
        "passage".is(Text),
        "start_offset".is(Whole),
        "end_offset".is(Whole),
        "negated".is(Flag)
      ),
      List("set_id", "version", "term", "extractor_version"),
      needed = true,
      index = List("CREATE INDEX IF NOT EXISTS labeled_reaction_rxcui ON labeled_reaction(rxcui)")
    ),
    SignalTable("term_category", List("term".is(Text), "category".is(Text)), List("term"), needed = true),
    SignalTable("set_aside", pair :+ "cases".is(Big), pairKey, needed = true),
    SignalTable(
      "set_aside_total",
      List("reason".is(Text), "cases".is(Big)),
      List("reason"),
      needed = true
    ),
    SignalTable(
      "pair_flag",
      pair ++ List("single_sender".maybe(Text), "copy_share".maybe(Number)),
      pairKey,
      needed = true
    ),
    SignalTable("term_group", List("term".is(Text), "members".is(Text)), List("term"), needed = true),
    SignalTable(
      "signal_priority",
      pair ++ List("tier".is(Whole), "queued".is(Flag)),
      pairKey,
      needed = true,
      // a signal dismissed by whoever made the file has left their queue; here it is put back, so that the
      // reader may see one more than the rules ask for and never one less
      exported = Map(
        "queued" -> """(queued OR EXISTS (SELECT 1 FROM signal s WHERE s.rxcui = signal_priority.rxcui
          AND s.term = signal_priority.term AND s.triage_status = 'dismiss'))"""
      )
    ),
    SignalTable(
      "trial_evidence",
      pair ++ List(
        "trials".is(Big),
        "affected".is(Big),
        "at_risk".is(Big),
        "serious_trials".is(Big),
        "example_nct_id".is(Text)
      ),
      pairKey,
      needed = false
    ),
    SignalTable(
      "signal_exposure",
      pair ++ List("data_year".is(Whole), "reports_per_100k_claims".maybe(Number)),
      pairKey,
      needed = false
    ),
    SignalTable(
      "extraction_score",
      List(
        "extractor_version".is(Text),
        "precision_score".maybe(Number),
        "recall_score".maybe(Number),
        "negation_accuracy".maybe(Number),
        "scored_at".maybe(Time)
      ),
      Nil,
      needed = false
    ),
    SignalTable(
      "ai_finding",
      pair ++ List(
        "set_id".is(Text),
        "version".is(Whole),
        "loinc".maybe(Text),
        "negated".is(Flag),
        "passage".maybe(Text),
        "start_offset".maybe(Whole),
        "end_offset".maybe(Whole),
        "comparison".is(Text),
        "model".is(Text),
        "prompt_version".is(Whole),
        "read_at".maybe(Time)
      ),
      pairKey,
      needed = false
    ),
    SignalTable(
      "ai_label_read",
      List(
        "rxcui".is(Text),
        "set_id".is(Text),
        "version".is(Whole),
        "sections_total".is(Whole),
        "sections_read".is(Whole),
        "sections_failed".is(Whole),
        "claims".is(Whole),
        "quotes_missing".is(Whole),
        "model".maybe(Text),
        "prompt_version".maybe(Whole),
        "cost_usd".maybe(Number),
        "read_at".maybe(Time)
      ),
      List("rxcui"),
      needed = false,
      // what the reading cost concerns whoever paid for it
      exported = Map("cost_usd" -> "CAST(NULL AS DOUBLE PRECISION)")
    ),
    SignalTable(
      "ai_score",
      List(
        "model".is(Text),
        "prompt_version".is(Whole),
        "checked_set".is(Text),
        "labels".is(Whole),
        "precision_score".maybe(Number),
        "recall_score".maybe(Number),
        "quotes_missing".maybe(Whole),
        "scored_at".maybe(Time)
      ),
      List("model", "prompt_version", "checked_set"),
      needed = false
    )
  )
