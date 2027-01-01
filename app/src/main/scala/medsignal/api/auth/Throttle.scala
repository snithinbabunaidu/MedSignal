package medsignal.api.auth

import java.time.{Duration, Instant}
import java.util.concurrent.TimeoutException

import scala.concurrent.duration.{DurationInt, FiniteDuration}

import cats.effect.std.Semaphore
import cats.effect.{IO, Ref, SyncIO}

/** What failures are counted against. */
enum ThrottleKey:
  case Pair(username: String, address: String)
  case Address(address: String)
  case Username(username: String)

final case class Attempts(count: Int, last: Instant)

final case class ThrottleState(entries: Map[ThrottleKey, Attempts])

/** Slows password guessing without letting a stranger shut others out. Pure: the rules.
  *
  *   - One username from one address: after 5 failures it waits 1 minute, then 2, 4, 8 and at most 15.
  *   - One address, over all usernames: the same waits after 20 failures.
  *   - A username failed 20 times from anywhere: an address that fails on it gets one try, not five. An
  *     address that has not failed on it is never held back, so the real owner still gets in.
  *
  * Unknown usernames count like known ones, so the answer does not say which exist.
  */
object ThrottleRules:

  val PairFree = 5
  val AddressFree = 20
  val UsernameCrowded = 20
  val MaxLockMinutes = 15L
  private val Forget = Duration.ofHours(1)

  val empty: ThrottleState = ThrottleState(Map.empty)

  def lock(count: Int, free: Int): Duration =
    if count < free then Duration.ZERO
    else Duration.ofMinutes(math.min(MaxLockMinutes, 1L << math.min(count - free, 10)))

  private def keys(username: String, address: String): List[ThrottleKey] =
    List(
      ThrottleKey.Pair(username, address),
      ThrottleKey.Address(address),
      ThrottleKey.Username(username)
    )

  /** Counts the attempt as a failure before the password is checked, so that parallel guesses cannot all
    * pass. `Left` is how long to wait.
    */
  def admit(
      state: ThrottleState,
      username: String,
      address: String,
      now: Instant
  ): (ThrottleState, Either[Duration, Unit]) =
    val kept = state.entries.filter((_, a) => a.last.plus(Forget).isAfter(now))
    val crowded = kept.get(ThrottleKey.Username(username)).exists(_.count >= UsernameCrowded)

    def wait(key: ThrottleKey, free: Int): Option[Duration] =
      kept
        .get(key)
        .map(a => Duration.between(now, a.last.plus(lock(a.count, free))))
        .filter(d => !d.isNegative && !d.isZero)

    val held = List(
      wait(ThrottleKey.Pair(username, address), if crowded then 1 else PairFree),
      wait(ThrottleKey.Address(address), AddressFree)
    ).flatten
    held.maxOption match
      case Some(longest) => (ThrottleState(kept), Left(longest))
      case None          =>
        val counted = keys(username, address).foldLeft(kept) { (map, key) =>
          map.updated(key, Attempts(map.get(key).fold(1)(_.count + 1), now))
        }
        (ThrottleState(counted), Right(()))

  private def lessOne(
      entries: Map[ThrottleKey, Attempts],
      key: ThrottleKey
  ): Map[ThrottleKey, Attempts] =
    entries.updatedWith(key)(_.map(a => a.copy(count = a.count - 1)).filter(_.count > 0))

  /** The admitted attempt turned out right. The address keeps its other failures, so that signing in to one
    * account does not buy more guesses at others.
    */
  def succeeded(state: ThrottleState, username: String, address: String): ThrottleState =
    val others = List(ThrottleKey.Address(address), ThrottleKey.Username(username))
    ThrottleState(
      others.foldLeft(state.entries - ThrottleKey.Pair(username, address))(lessOne)
    )

  /** The admitted attempt was never checked. */
  def withdraw(state: ThrottleState, username: String, address: String): ThrottleState =
    ThrottleState(keys(username, address).foldLeft(state.entries)(lessOne))

  def clear(state: ThrottleState, username: String): ThrottleState =
    ThrottleState(state.entries.filter {
      case (ThrottleKey.Pair(u, _), _)  => u != username
      case (ThrottleKey.Username(u), _) => u != username
      case _                            => true
    })

/** Too many passwords are being hashed at once. */
final class Busy extends RuntimeException("password hashing is busy")

/** The counters, which live in memory (a restart forgets them), and the limit on hashing at once. */
final class Throttle private (
    state: Ref[IO, ThrottleState],
    hashing: Semaphore[IO],
    patience: FiniteDuration
):

  def admit(username: String, address: String, now: Instant): IO[Either[Duration, Unit]] =
    state.modify(ThrottleRules.admit(_, username, address, now))

  def succeeded(username: String, address: String): IO[Unit] =
    state.update(ThrottleRules.succeeded(_, username, address))

  def withdraw(username: String, address: String): IO[Unit] =
    state.update(ThrottleRules.withdraw(_, username, address))

  /** After an admin sets a new password. */
  def clear(username: String): IO[Unit] = state.update(ThrottleRules.clear(_, username))

  /** Runs password work with few others; waits a short while for its turn, then fails with `Busy`. */
  def limited[A](work: IO[A]): IO[A] =
    IO.uncancelable { poll =>
      poll(hashing.acquire)
        .timeout(patience)
        .adaptError { case _: TimeoutException => new Busy }
        .flatMap(_ => poll(work).guarantee(hashing.release))
    }

object Throttle:
  val AtOnce = 4

  def create(atOnce: Int = AtOnce, patience: FiniteDuration = 10.seconds): Throttle =
    new Throttle(
      Ref.unsafe[IO, ThrottleState](ThrottleRules.empty),
      Semaphore.in[SyncIO, IO](atOnce.toLong).unsafeRunSync(),
      patience
    )
