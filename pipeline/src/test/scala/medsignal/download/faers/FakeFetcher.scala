package medsignal.download.faers

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, InputStream}
import java.nio.file.{Files, Paths}
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.{ZipEntry, ZipOutputStream}

/** Serves fixed bytes per URL and records every request, so the downloader is tested with no network. A URL
  * can be given several responses; they are used in order and the last one repeats.
  */
class FakeFetcher(responses: Map[String, Seq[Either[String, Array[Byte]]]]) extends Fetcher {

  private val seen = new AtomicReference(Vector.empty[String])

  def requests: Vector[String] = seen.get()

  def get(url: String): Either[String, InputStream] = {
    val earlier = seen.getAndUpdate(urls => urls :+ url).count(_ == url)
    responses.get(url) match {
      case None           => Left(s"$url: HTTP 404")
      case Some(sequence) =>
        sequence(math.min(earlier, sequence.length - 1)).map(bytes => new ByteArrayInputStream(bytes))
    }
  }
}

object FakeFetcher {

  val Page: String = "https://example.test/faers/listing.html"

  def zipUrl(fileName: String): String = s"https://example.test/content/Exports/$fileName"

  /** A listing page with one link per file name. */
  def page(fileNames: String*): Array[Byte] =
    fileNames
      .map(name => s"""<a href="${zipUrl(name)}">ASCII</a>""")
      .mkString("<html><body>", "\n", "</body></html>")
      .getBytes("UTF-8")

  /** The bytes of a fixture under `I1/`. */
  def fixture(name: String): Array[Byte] =
    Files.readAllBytes(Paths.get(getClass.getClassLoader.getResource(s"I1/$name").toURI))

  /** A zip built in memory from entry names and text. */
  def zipOf(entries: (String, String)*): Array[Byte] = {
    val buffer = new ByteArrayOutputStream()
    val out = new ZipOutputStream(buffer)
    entries.foreach { case (name, text) =>
      out.putNextEntry(new ZipEntry(name))
      out.write(text.getBytes("UTF-8"))
      out.closeEntry()
    }
    out.close()
    buffer.toByteArray
  }

  def apply(responses: (String, Array[Byte])*): FakeFetcher =
    new FakeFetcher(responses.map { case (url, bytes) =>
      url -> Seq(Right(bytes): Either[String, Array[Byte]])
    }.toMap)
}
