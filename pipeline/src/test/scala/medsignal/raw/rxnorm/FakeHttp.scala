package medsignal.raw.rxnorm

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InputStream}
import java.nio.file.{Files, Paths}
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.{ZipEntry, ZipOutputStream}

/** Serves fixed bytes per URL and records every request, so the stage is tested with no network. A URL that
  * was not given a response answers with an error.
  */
final class FakeHttp(responses: Map[String, Either[String, Array[Byte]]]) extends HttpSource {

  private val seen = new AtomicReference(Vector.empty[String])

  def requests: Vector[String] = seen.get()

  def get(url: String): Either[String, InputStream] = {
    seen.getAndUpdate(urls => urls :+ url)
    responses.getOrElse(url, Left(s"$url: HTTP 404")).map(bytes => new ByteArrayInputStream(bytes))
  }
}

object FakeHttp {

  def apply(responses: (String, Array[Byte])*): FakeHttp =
    new FakeHttp(responses.map { case (url, bytes) =>
      url -> (Right(bytes): Either[String, Array[Byte]])
    }.toMap)

  /** The bytes of a fixture under `I3/`. */
  def fixture(name: String): Array[Byte] =
    Files.readAllBytes(Paths.get(getClass.getClassLoader.getResource(s"I3/$name").toURI))

  /** A zip built in memory from entry names and bytes. */
  def zipOf(entries: (String, Array[Byte])*): Array[Byte] = {
    val buffer = new ByteArrayOutputStream()
    val out = new ZipOutputStream(buffer)
    entries.foreach { case (name, bytes) =>
      val entry = new ZipEntry(name)
      entry.setTime(0L) // the same entries always give the same bytes, whenever the zip is built
      out.putNextEntry(entry)
      out.write(bytes)
      out.closeEntry()
    }
    out.close()
    buffer.toByteArray
  }

  /** A release zip laid out like the published one, with one file the stage must leave alone. */
  def release(conso: Array[Byte], rel: Array[Byte]): Array[Byte] =
    zipOf(
      "Readme_Full_Prescribe.txt" -> "not unpacked".getBytes("UTF-8"),
      "rrf/RXNCONSO.RRF" -> conso,
      "rrf/RXNREL.RRF" -> rel,
      "rrf/RXNSAT.RRF" -> "not unpacked".getBytes("UTF-8")
    )
}
