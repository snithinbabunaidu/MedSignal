package medsignal.identity

import cats.syntax.all._

/** Resolves one drug name to RxNorm ingredients. Pure: no Spark, no files.
  *
  * The steps are tried in a fixed order and the first that succeeds wins: the override file, the FAERS
  * active-ingredient text, the whole normalized name, the name with dose, form and salt words removed. Each
  * step is a function that returns ingredients or nothing, and `resolve` is `orElse` over them.
  */
object Resolver {

  val Override: String = "override"
  val ProdAi: String = "prod_ai"
  val Exact: String = "exact"
  val Stripped: String = "stripped"
  val Unmatched: String = "none"

  val methods: Seq[String] = Seq(Override, ProdAi, Exact, Stripped, Unmatched)

  val confidence: Map[String, Double] =
    Map(Override -> 1.0, ProdAi -> 0.95, Exact -> 0.90, Stripped -> 0.70, Unmatched -> 0.0)

  /** One row per ingredient, never an empty sequence: an unresolved name gives one row with `rxcui` empty.
    *
    * @param overrides
    *   from `DrugNames.key` of a raw name to its ingredients
    */
  def resolve(c: NameCandidate, index: NameIndex, overrides: Map[String, Seq[String]]): Seq[DrugXref] = {
    val rawName = DrugNames.key(c.rawName)
    def rows(method: String)(rxcuis: Seq[String]): Seq[DrugXref] =
      rxcuis.distinct.map(rxcui => DrugXref(rawName, Some(rxcui), method, confidence(method)))

    byOverride(rawName, overrides)
      .map(rows(Override))
      .orElse(byProdAi(c.prodAi, index).map(rows(ProdAi)))
      .orElse(ingredients(c.rawName, DrugNames.normalize, index).map(rows(Exact)))
      .orElse(ingredients(c.rawName, DrugNames.strip, index).map(rows(Stripped)))
      .getOrElse(Seq(DrugXref(rawName, None, Unmatched, confidence(Unmatched))))
  }

  def byOverride(rawName: String, overrides: Map[String, Seq[String]]): Option[Seq[String]] =
    overrides.get(rawName).filter(_.nonEmpty)

  /** The active-ingredient text as written, and failing that with salt and form words removed. */
  def byProdAi(prodAi: Option[String], index: NameIndex): Option[Seq[String]] =
    prodAi
      .filter(_.trim.nonEmpty)
      .flatMap(text =>
        ingredients(text, DrugNames.normalize, index).orElse(ingredients(text, DrugNames.strip, index))
      )

  /** The ingredients of `text` after `f`: the whole text first; when that misses, every part of a
    * combination, and only if every part is found.
    */
  def ingredients(text: String, f: String => String, index: NameIndex): Option[Seq[String]] =
    index
      .lookup(f(text))
      .orElse {
        val parts = DrugNames.splitCombination(text).toList
        if (parts.length < 2) None
        else parts.traverse(part => index.lookup(f(part))).map(_.flatten)
      }
      .map(_.distinct)
      .filter(_.nonEmpty)
}
