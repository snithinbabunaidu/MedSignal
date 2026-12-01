package medsignal.stats

import cats.kernel.CommutativeGroup

/**
 * The 2x2 table for one drug and one reaction, in cases.
 *
 * {{{
 *                | Reaction | No reaction
 *   Drug         |    a     |     b
 *   Other drugs  |    c     |     d
 * }}}
 */
final case class TwoByTwo(a: Long, b: Long, c: Long, d: Long) {

  /** All cases. */
  def n: Long = a + b + c + d
}

object TwoByTwo {

  /**
   * The table from the four totals: all cases, cases with the drug, cases with the reaction, cases
   * with both. `None` when any cell would be negative.
   *
   * a = both, b = drug - both, c = reaction - both, d = total - drug - reaction + both
   */
  def fromMarginals(total: Long, drug: Long, reaction: Long, both: Long): Option[TwoByTwo] = {
    val table = TwoByTwo(both, drug - both, reaction - both, total - drug - reaction + both)
    if (table.a < 0 || table.b < 0 || table.c < 0 || table.d < 0) None else Some(table)
  }

  /**
   * Tables add cell by cell, so counts from separate quarters or partitions can be combined in any
   * order and grouping. The inverse negates each cell: a corrected case is handled by removing its
   * old contribution and adding its new one. The statistics are only meaningful for a table with no
   * negative cell.
   */
  implicit val group: CommutativeGroup[TwoByTwo] = new CommutativeGroup[TwoByTwo] {
    val empty: TwoByTwo = TwoByTwo(0L, 0L, 0L, 0L)
    def combine(x: TwoByTwo, y: TwoByTwo): TwoByTwo = TwoByTwo(x.a + y.a, x.b + y.b, x.c + y.c, x.d + y.d)
    def inverse(x: TwoByTwo): TwoByTwo = TwoByTwo(-x.a, -x.b, -x.c, -x.d)
  }
}
