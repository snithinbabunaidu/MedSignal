package medsignal.common

/** An input row that failed to parse or validate.
  *
  * @param source
  *   the data source, for example `faers`
  * @param file
  *   the input file. For a stage that reads a table rather than a file, the input table name
  * @param line
  *   the 1-based line number in the file. 0 for a stage that reads a table
  * @param raw
  *   the input as it was read
  * @param reason
  *   why it was rejected; several reasons are joined with "; "
  * @param runId
  *   the run that rejected it
  */
final case class Reject(source: String, file: String, line: Long, raw: String, reason: String, runId: String)
