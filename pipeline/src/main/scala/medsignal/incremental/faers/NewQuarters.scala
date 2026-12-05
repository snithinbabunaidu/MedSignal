package medsignal.incremental.faers

/** Which FAERS quarters the incremental load has to handle. Pure. Quarter strings such as `2024Q3` sort
  * correctly as text.
  */
object NewQuarters {

  /** The quarters that are downloaded and not yet handled, oldest first.
    *
    * @param downloaded
    *   the quarter folders on disk
    * @param inRaw
    *   the quarters already in the raw tables. It does not change which quarters are pending: a quarter that
    *   is in raw but not `done` still has to be merged; only its parsing is skipped
    * @param done
    *   the quarters the incremental load, or a full rebuild, already covered
    */
  def pending(downloaded: Set[String], inRaw: Set[String], done: Set[String]): Seq[String] =
    (downloaded -- done).toSeq.sorted

  /** With an as-of quarter, only the quarters up to and including it. */
  def upTo(asOfQuarter: Option[String], quarters: Seq[String]): Seq[String] =
    asOfQuarter.fold(quarters)(limit => quarters.filter(_ <= limit))

  /** The quarters a full rebuild has just covered: everything in raw that is not yet marked as done. */
  def baseline(inRaw: Set[String], done: Set[String]): Seq[String] = (inRaw -- done).toSeq.sorted
}
