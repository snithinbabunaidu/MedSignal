package medsignal.common

import scala.annotation.tailrec
import scala.util.Try

import cats.Monad

/** Why a piece of a run failed. */
final case class StageError(stage: String, message: String)

/** A piece of a run: it needs the run context, it can fail, and it gives a value.
  *
  * Steps compose with `flatMap`. The first `Left` ends the composition, so nothing after a failed stage or a
  * failed quality check runs. `Step.of` wraps a `Stage`; the `Stage` trait is unchanged.
  */
final case class Step[A](run: RunContext => Either[StageError, A]) {

  def map[B](f: A => B): Step[B] = Step(ctx => run(ctx).map(f))

  def flatMap[B](f: A => Step[B]): Step[B] = Step(ctx => run(ctx).flatMap(a => f(a).run(ctx)))

  /** Never fails: the failure becomes a value, so a caller can record it and then stop. */
  def attempt: Step[Either[StageError, A]] = Step(ctx => Right(run(ctx)))
}

object Step {

  def pure[A](a: A): Step[A] = Step(_ => Right(a))

  def fail[A](error: StageError): Step[A] = Step(_ => Left(error))

  /** Runs the stage through `StageRunner.run`. An exception becomes a `Left` carrying the stage name. */
  def of(stage: Stage): Step[StageResult] = Step { ctx =>
    Try(StageRunner.run(stage, ctx)).toEither.left
      .map(e => StageError(stage.name, Option(e.getMessage).getOrElse(e.getClass.getName)))
  }

  implicit val monad: Monad[Step] = new Monad[Step] {

    def pure[A](a: A): Step[A] = Step.pure(a)

    def flatMap[A, B](fa: Step[A])(f: A => Step[B]): Step[B] = fa.flatMap(f)

    override def map[A, B](fa: Step[A])(f: A => B): Step[B] = fa.map(f)

    def tailRecM[A, B](a: A)(f: A => Step[Either[A, B]]): Step[B] = Step { ctx =>
      @tailrec
      def loop(current: A): Either[StageError, B] = f(current).run(ctx) match {
        case Left(error)        => Left(error)
        case Right(Left(next))  => loop(next)
        case Right(Right(done)) => Right(done)
      }
      loop(a)
    }
  }
}
