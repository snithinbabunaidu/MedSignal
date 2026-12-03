package medsignal.common

import java.io.FileInputStream
import java.security.MessageDigest

import scala.util.Using

object Checksum {

  /** SHA-256 of the file at `path`, as lower-case hex. The file is streamed, not loaded. */
  def sha256(path: String): String = {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = new Array[Byte](64 * 1024)
    Using.resource(new FileInputStream(path)) { in =>
      Iterator.continually(in.read(buffer)).takeWhile(_ != -1).foreach(n => digest.update(buffer, 0, n))
    }
    digest.digest().map(b => f"${b & 0xff}%02x").mkString
  }
}
