package medsignal.run

import scala.annotation.tailrec

import medsignal.common.Cadence

/** Decides which stages a run includes and in what order. Pure: no Spark, no files. */
object StagePlan {

  /** The stages of `cadence`, ordered so that every stage comes after the stages its `after` names, together
    * with warnings. A `Left` reports a cycle.
    *
    * `after` is a soft constraint. A name that is registered but not part of this run is ignored. A name that
    * is not registered at all is ignored with a warning, because a stage often has to list one that a later
    * task will add. Among stages that are ready, the alphabetically first name goes first, so the order is
    * the same on every run.
    */
  def order(all: Seq[Registered], cadence: Cadence): Either[String, (Seq[Registered], Seq[String])] = {
    val selected = all.filter(_.stage.cadences.contains(cadence))
    val byName = selected.map(r => r.stage.name -> r).toMap
    val registeredNames = all.map(_.stage.name).toSet

    val warnings = for {
      r <- selected.sortBy(_.stage.name)
      name <- r.after.distinct.sorted if !registeredNames.contains(name)
    } yield s"${r.stage.name}: 'after' names '$name', which is not a registered stage; ignored"

    val waitingOn = selected.map(r => r.stage.name -> r.after.filter(byName.contains).toSet).toMap
    sort(waitingOn, Vector.empty).map(names => (names.map(byName), warnings))
  }

  /** The `after` names of a stage that are part of the same plan. */
  def upstream(registered: Registered, plan: Seq[Registered]): Seq[String] = {
    val inPlan = plan.map(_.stage.name).toSet
    registered.after.filter(inPlan.contains)
  }

  /** Kahn's algorithm: repeatedly take the first stage, by name, that waits on nothing. */
  @tailrec
  private def sort(
      waitingOn: Map[String, Set[String]],
      ordered: Vector[String]
  ): Either[String, Vector[String]] =
    if (waitingOn.isEmpty) Right(ordered)
    else
      waitingOn.collect { case (name, needs) if needs.isEmpty => name }.toSeq.sorted.headOption match {
        case None       => Left(s"stages wait on each other in a cycle: ${inCycle(waitingOn).mkString(", ")}")
        case Some(next) =>
          sort((waitingOn - next).map { case (name, needs) => name -> (needs - next) }, ordered :+ next)
      }

  /** What is left when nothing is ready also holds stages that merely wait on the cycle. Drop those. */
  @tailrec
  private def inCycle(waitingOn: Map[String, Set[String]]): Seq[String] = {
    val neededBySomeone = waitingOn.values.flatten.toSet
    val leaves = waitingOn.keySet -- neededBySomeone
    if (leaves.isEmpty) waitingOn.keys.toSeq.sorted else inCycle(waitingOn -- leaves)
  }
}
