package medsignal.api.auth

import java.security.{MessageDigest, SecureRandom}
import java.util.{Base64, Locale}
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

import scala.util.Try

/** A stored password: how it was hashed, with what, and the result. */
final case class StoredPassword(iterations: Int, salt: Array[Byte], hash: Array[Byte]):
  def text: String =
    val base64 = Base64.getEncoder
    s"${Passwords.Scheme}$$$iterations$$${base64.encodeToString(salt)}$$${base64.encodeToString(hash)}"

/** PBKDF2-HMAC-SHA256 from the JDK, and the rules for a new password. Hashing is slow on purpose: call it on
  * `IO.blocking`.
  */
object Passwords:

  val Scheme = "pbkdf2-sha256"
  val Iterations = 600000
  val MinLength = 12
  val MaxLength = 256

  private val SaltBytes = 16
  private val HashBytes = 32
  private val random = new SecureRandom()

  def randomBytes(count: Int): Array[Byte] =
    val bytes = new Array[Byte](count)
    random.nextBytes(bytes)
    bytes

  private def derive(password: String, salt: Array[Byte], iterations: Int): Array[Byte] =
    val spec = new PBEKeySpec(password.toCharArray, salt, iterations, HashBytes * 8)
    try SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded
    finally spec.clearPassword()

  def hash(password: String, iterations: Int = Iterations): StoredPassword =
    val salt = randomBytes(SaltBytes)
    StoredPassword(iterations, salt, derive(password, salt, iterations))

  /** Matches no password, yet costs as much to check as a real one: used for a username that does not exist.
    */
  def nobody(iterations: Int): StoredPassword =
    StoredPassword(iterations, randomBytes(SaltBytes), randomBytes(HashBytes))

  def parse(text: String): Option[StoredPassword] =
    text.split('$') match
      case Array(Scheme, iterations, salt, hash) =>
        Try {
          val base64 = Base64.getDecoder
          StoredPassword(iterations.toInt, base64.decode(salt), base64.decode(hash))
        }.toOption
      case _ => None

  def matches(password: String, stored: StoredPassword): Boolean =
    MessageDigest.isEqual(derive(password, stored.salt, stored.iterations), stored.hash)

  /** Why a new password is refused. Length and "not your username" only: no composition rules. */
  def refusal(password: String, username: String): Option[String] =
    if password.length < MinLength then Some(s"The password needs at least $MinLength characters.")
    else if password.length > MaxLength then Some(s"The password can have at most $MaxLength characters.")
    else if password.toLowerCase(Locale.ROOT).contains(username.toLowerCase(Locale.ROOT)) then
      Some("The password must not contain the username.")
    else None
