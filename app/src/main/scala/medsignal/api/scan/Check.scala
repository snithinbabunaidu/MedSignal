package medsignal.api.scan

import medsignal.api.impact.{Answer, Finding, Impact, Item}
import medsignal.api.site.{Notice, NoticeCode}

/** A name the product goes by, with its rxcui when the drug table knows it. */
final case class Named(name: String, rxcui: Option[String])

/** One package asked about: every NDC it can stand for and every name it goes by.
  *
  * @param lots
  *   the lot, or the lots it may be when `lotCertain` is false
  * @param described
  *   whether a person gave a name. Without one the package is also put with no name at all, as a purchase
  *   line without a description is
  */
final case class Asked(
    ndcs: List[String],
    names: List[Named],
    lots: List[String],
    lotCertain: Boolean,
    described: Boolean = true
)

/** Puts the readings of one package to `Impact` and keeps, for each recall, the most serious answer. It adds
  * no rule of its own. Pure.
  */
object Check:

  private def items(asked: Asked, lot: Option[String]): List[Item] =
    val ndcs = if asked.ndcs.isEmpty then List(None) else asked.ndcs.map(Some(_))
    val unnamed = Option.when(asked.names.isEmpty || !asked.described && asked.ndcs.nonEmpty)(None)
    val names = unnamed.toList ++ asked.names.map(Some(_))
    for ndc <- ndcs; named <- names
    yield Item(ndc, lot, named.map(_.name), named.flatMap(_.rxcui))

  /** True when the recall names one of the NDCs. */
  def namesNdc(ndcs: List[String], codes: Seq[NoticeCode]): Boolean =
    ndcs.exists(n => codes.exists(Impact.sameProduct(n, _)))

  private def assessed(asked: Asked, notice: Notice, codes: Seq[NoticeCode]): Option[Finding] =
    def read(lot: Option[String]) =
      items(asked, lot).flatMap { item =>
        // a finding that rests on the NDC says more than one of the same rank that rests on the name
        val byNdc = namesNdc(item.ndc.toList, codes)
        Impact.assess(item, notice, codes).map(f => (f, if byNdc then 0 else 1))
      }
    val found =
      if asked.lotCertain then read(asked.lots.headOption)
      // an unsure lot may show that the recall applies, never that it does not
      else read(None) ++ asked.lots.flatMap(l => read(Some(l)).filter(_._1.answer != Answer.NoMatch))
    found.minByOption((f, order) => (f.answer.rank, order)).map(_._1)

  /** Every finding, in the order of `Impact.all`. */
  def findings(asked: Asked, open: Seq[Notice], codes: Map[String, Seq[NoticeCode]]): List[Finding] =
    val classOf = open.map(n => n.recallNumber -> n.classification.length).toMap
    open
      .flatMap(n => assessed(asked, n, codes.getOrElse(n.recallNumber, Nil)))
      .sortBy(f => (f.answer.rank, classOf(f.recallNumber), f.recallNumber))
      .toList
