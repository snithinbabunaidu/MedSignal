package medsignal.api.signalfile

import java.sql.SQLException

/** Runs a command-line tool: a problem is one line for its reader, and the exit code says it failed. */
private[signalfile] object Command:

  def run(name: String)(body: => Unit): Unit =
    try body
    catch
      case e: SignalFileProblem           => fail(name, e.getMessage)
      case _: java.time.DateTimeException => fail(name, "the file's description cannot be read")
      case e: SQLException                =>
        fail(name, s"the database refused: ${Option(e.getMessage).getOrElse("no reason")}")

  private def fail(name: String, message: String): Unit =
    System.err.println(s"$name: $message")
    sys.exit(1)
