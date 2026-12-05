package medsignal.identity

import medsignal.raw.rxnorm.{RxNormIngredientMap, RxNormName}
import org.apache.spark.sql.Dataset
import org.apache.spark.sql.functions.{collect_set, sort_array}

/** From a normalized RxNorm name (ingredient, brand, salt or product) to the `rxcui`s of its ingredients:
  * more than one for a combination. Serializable, so it can be broadcast.
  */
final class NameIndex(byName: Map[String, Seq[String]]) extends Serializable {

  /** `normalized` must come from `DrugNames.normalize` or `DrugNames.strip`. */
  def lookup(normalized: String): Option[Seq[String]] = byName.get(normalized)

  def size: Int = byName.size
}

object NameIndex {

  /** An index, and the names left out of it because they were ambiguous, each with the ingredient sets its
    * concepts lead to.
    */
  final case class Built(index: NameIndex, ambiguousNames: Map[String, Seq[Seq[String]]]) {
    def ambiguous: Long = ambiguousNames.size.toLong
  }

  def apply(byName: Map[String, Seq[String]]): NameIndex = new NameIndex(byName)

  /** Builds the index from (normalized name, ingredients of one concept with that name) pairs. A name whose
    * concepts lead to different ingredient sets is ambiguous: it is left out and counted. Pure.
    */
  def fromPairs(pairs: Seq[(String, Seq[String])]): Built = {
    val byName = pairs
      .filter { case (name, ingredients) => name.nonEmpty && ingredients.nonEmpty }
      .groupMap(_._1)(_._2.distinct.sorted)
      .view
      .mapValues(_.distinct)
      .toMap
    val (clear, ambiguous) = byName.partition { case (_, sets) => sets.length == 1 }
    Built(new NameIndex(clear.view.mapValues(_.head).toMap), ambiguous)
  }

  /** Every name of a concept that `ingredientMap` leads to an ingredient is indexed under
    * `DrugNames.normalize(name)`. The map holds each ingredient as itself, so ingredient names need no
    * special case; a concept with no map row (a pack, a dose form) is left out.
    */
  def build(names: Dataset[RxNormName], ingredientMap: Dataset[RxNormIngredientMap]): NameIndex =
    buildCounted(names, ingredientMap).index

  def buildCounted(names: Dataset[RxNormName], ingredientMap: Dataset[RxNormIngredientMap]): Built = {
    val spark = names.sparkSession
    import spark.implicits._

    val ingredientsOfConcept = ingredientMap
      .groupBy($"rxcui")
      .agg(sort_array(collect_set($"ingredientRxcui")).as("ingredients"))
    val namedConcepts = names
      .map(n => (DrugNames.normalize(n.name), n.rxcui))
      .toDF("name", "rxcui")
      .where($"name" =!= "")
      .distinct()
    val pairs = namedConcepts
      .join(ingredientsOfConcept, "rxcui")
      .select($"name", $"ingredients")
      .distinct()
      .as[(String, Seq[String])]
      .collect()
      .toSeq
    fromPairs(pairs)
  }
}
