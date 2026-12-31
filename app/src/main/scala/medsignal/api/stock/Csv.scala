package medsignal.api.stock

/** Comma-separated text as spreadsheets write it: quoted fields, doubled quotes, line breaks inside quotes.
  */
object Csv:

  /** One record and the line of the file it starts on, the first line being 1. */
  final case class Record(line: Int, cells: Vector[String])

  /** Records in order, blank lines left out. */
  def parse(text: String): Either[String, Vector[Record]] =
    val s = text.stripPrefix("\uFEFF")
    val records = Vector.newBuilder[Record]
    val cell = new StringBuilder
    var cells = Vector.empty[String]
    var quoted = false
    var line = 1
    var startLine = 1
    var i = 0

    def endCell(): Unit =
      cells :+= cell.toString
      cell.clear()

    def endRecord(): Unit =
      endCell()
      if cells.exists(_.trim.nonEmpty) then records += Record(startLine, cells)
      cells = Vector.empty

    while i < s.length do
      val c = s.charAt(i)
      if quoted then
        if c == '"' && i + 1 < s.length && s.charAt(i + 1) == '"' then
          cell += '"'
          i += 1
        else if c == '"' then quoted = false
        else
          if c == '\n' then line += 1
          cell += c
      else if c == '"' && cell.toString.trim.isEmpty then
        cell.clear()
        quoted = true
      else if c == ',' then endCell()
      else if c == '\n' then
        endRecord()
        line += 1
        startLine = line
      else if c != '\r' then cell += c
      i += 1

    if quoted then Left(s"a quoted field starting on line $startLine is never closed")
    else
      if cell.nonEmpty || cells.nonEmpty then endRecord()
      Right(records.result())
