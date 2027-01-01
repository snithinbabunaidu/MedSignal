package medsignal.api.auth

import cats.effect.SyncIO
import org.http4s.Request
import org.typelevel.vault.Key

/** What a signed-in person may do. Each role may do everything the one before it may. */
enum Role(val text: String, val level: Int):
  case Viewer extends Role("viewer", 1)
  case Pharmacist extends Role("pharmacist", 2)
  case Admin extends Role("admin", 3)

  def atLeast(other: Role): Boolean = level >= other.level

object Role:
  def parse(text: String): Option[Role] = values.find(_.text == text)

/** The signed-in person behind a request. */
final case class Identity(userId: String, name: String, role: Role)

/** `Auth.protect` puts the identity on each request it lets through; routes read it here. */
object Identity:

  val key: Key[Identity] = Key.newKey[SyncIO, Identity].unsafeRunSync()

  def of[F[_]](request: Request[F]): Option[Identity] = request.attributes.lookup(key)

  /** The name to record. A signed-in name always wins over one typed into the body; the typed one counts only
    * where no sign-in protects the routes, as in tests that call them directly.
    */
  def name[F[_]](request: Request[F], typed: String): String = of(request).fold(typed)(_.name)
