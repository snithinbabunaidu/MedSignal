package medsignal.labeltext.second

import com.fasterxml.jackson.databind.ObjectMapper
import medsignal.labeltext.dictionary.ReactionDictionary

/** One candidate reaction a person is asked about. Nothing in it says who proposed it. */
final case class Candidate(
    setId: String,
    version: Int,
    loinc: String,
    drug: String,
    term: String,
    passage: String,
    reaction: String = "",
    negated: String = "",
    note: String = ""
)

/** What the person wrote in one row; `reaction` and `negated` are blank until answered. */
final case class Answer(
    setId: String,
    version: Int,
    loinc: String,
    term: String,
    reaction: String,
    negated: String
)

/** The review sheet as CSV, and the checked files a filled sheet becomes. Pure. */
object Review {

  val Header: Seq[String] =
    Seq("drug", "section", "term", "passage", "reaction (y/n)", "negated (y/n)", "note", "setId", "version")

  /** Line breaks become spaces, and a field a spreadsheet would read as a formula is led by an apostrophe. */
  def field(s: String): String = {
    val flat = s.replaceAll("\\s+", " ").trim
    val safe = if (flat.nonEmpty && "=+-@".indexOf(flat.charAt(0)) >= 0) "'" + flat else flat
    "\"" + safe.replace("\"", "\"\"") + "\""
  }

  /** Ordered by label, section and term, so that the order says nothing about the source. Starts with a byte
    * order mark for Excel.
    */
  def sheet(candidates: Seq[Candidate]): String = {
    val rows = candidates
      .sortBy(c => (c.drug, c.setId, c.loinc, c.term))
      .map(c =>
        Seq(c.drug, c.loinc, c.term, c.passage, c.reaction, c.negated, c.note, c.setId, c.version.toString)
      )
    (Header +: rows).map(_.map(field).mkString(",")).mkString("\uFEFF", "\r\n", "\r\n")
  }

  /** For a shorter check. `agreed` are the candidates every source proposed alike, with that answer filled
    * in; `differing` are the rest. A fixed sample of `agreed`, picked by the hash of each row, is asked again
    * with the answer blanked. Returns the rows to ask and the rows taken on trust.
    */
  def shorter(
      differing: Seq[Candidate],
      agreed: Seq[Candidate],
      sample: Int
  ): (Seq[Candidate], Seq[Candidate]) = {
    val (picked, trusted) = agreed
      .sortBy(c =>
        ReactionDictionary.sha256Hex(s"${c.setId}|${c.version}|${c.loinc}|${c.term}".getBytes("UTF-8"))
      )
      .splitAt(sample)
    (
      differing ++ picked.map(_.copy(reaction = "", negated = "", note = "")),
      trusted.map(_.copy(note = "not checked"))
    )
  }

  /** CSV as spreadsheets write it: quoted fields may hold separators, quotes and line breaks. */
  def csv(text: String): Seq[Seq[String]] = {
    val rows = Vector.newBuilder[Seq[String]]
    var row = Vector.empty[String]
    val cell = new StringBuilder
    var quoted = false
    var i = if (text.startsWith("\uFEFF")) 1 else 0
    def endCell(): Unit = { row :+= cell.toString; cell.clear() }
    def endRow(): Unit = { endCell(); if (row.exists(_.nonEmpty)) rows += row; row = Vector.empty }
    while (i < text.length) {
      val c = text.charAt(i)
      if (quoted) {
        if (c != '"') cell += c
        else if (i + 1 < text.length && text.charAt(i + 1) == '"') { cell += '"'; i += 1 }
        else quoted = false
      } else
        c match {
          case '"'   => quoted = true
          case ','   => endCell()
          case '\n'  => endRow()
          case '\r'  => ()
          case other => cell += other
        }
      i += 1
    }
    if (cell.nonEmpty || row.nonEmpty) endRow()
    rows.result()
  }

  /** The rows of a filled sheet. Every row needs y or n, and a reaction needs y or n for negated too (blank
    * means n). A row the person added for a missed reaction has the same columns.
    */
  def answers(text: String): Either[Seq[String], Seq[Answer]] = {
    val rows = csv(text)
    val columns = rows.headOption.getOrElse(Nil).map(_.trim)
    val missing = Header.filterNot(columns.contains)
    if (missing.nonEmpty) Left(Seq(s"missing columns: ${missing.mkString(", ")}"))
    else {
      val checked = rows.tail.zipWithIndex.map { case (r, i) =>
        def get(name: String) = r.lift(columns.indexOf(name)).getOrElse("").trim
        val reaction = get("reaction (y/n)").toLowerCase
        val negated = get("negated (y/n)").toLowerCase
        val version = get("version").toIntOption
        if (reaction != "y" && reaction != "n") Left(s"line ${i + 2}: reaction is not y or n")
        else if (!Set("", "y", "n")(negated)) Left(s"line ${i + 2}: negated is not y or n")
        else if (Seq("setId", "section", "term").exists(get(_).isEmpty) || version.isEmpty)
          Left(s"line ${i + 2}: setId, version, section and term are needed")
        else
          Right(
            Answer(get("setId"), version.get, get("section"), get("term").toUpperCase, reaction, negated)
          )
      }
      val errors = checked.collect { case Left(e) => e }
      if (errors.nonEmpty) Left(errors) else Right(checked.collect { case Right(a) => a })
    }
  }

  private val json = new ObjectMapper()

  /** One checked file per label, in the format of `GUIDELINES.md`, under the person's annotator letter.
    * `sections` is what each label has to be scored on.
    */
  def checkedFiles(
      answers: Seq[Answer],
      sections: Map[(String, Int), Seq[String]],
      annotator: String
  ): Seq[(String, String)] =
    sections.toSeq.sortBy(_._1).map { case ((setId, version), loincs) =>
      val root = json.createObjectNode()
      root.put("setId", setId)
      root.put("version", version)
      root.put("annotator", annotator)
      val codes = root.putArray("sectionsAnnotated")
      loincs.sorted.foreach(codes.add(_))
      val reactions = root.putArray("reactions")
      answers
        .filter(a => a.setId == setId && a.version == version && a.reaction == "y")
        .groupBy(a => (a.term, a.loinc))
        .toSeq
        .sortBy(_._1)
        .foreach { case ((term, loinc), group) =>
          val r = reactions.addObject()
          r.put("term", term)
          r.put("loinc", loinc)
          r.put("negated", group.forall(_.negated == "y"))
        }
      s"${setId}_v${version}_$annotator.json" -> json
        .writerWithDefaultPrettyPrinter()
        .writeValueAsString(root)
    }
}
