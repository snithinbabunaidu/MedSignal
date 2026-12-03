package medsignal.raw.rxnorm

import scala.annotation.tailrec

import medsignal.common.{Delta, Reject, Rejects, RunContext, Settings, StageResult, Tables}
import org.apache.spark.sql.{Dataset, SparkSession}
import org.apache.spark.sql.functions.{coalesce, count, lit, sum}
import org.slf4j.LoggerFactory

/** A line of `RXNREL.RRF` after parsing: exactly one of `row` and `error` is set. `line` is 1-based. */
final case class ParsedRel(line: Long, raw: String, row: Option[RxRel], error: Option[String])

object ParsedRel {
  def from(line: Long, raw: String, result: Either[String, RxRel]): ParsedRel = result match {
    case Right(row)   => ParsedRel(line, raw, Some(row), None)
    case Left(reason) => ParsedRel(line, raw, None, Some(reason))
  }
}

/** One step towards an ingredient: whatever `to` leads to, `from` leads to as well. */
final case class IngredientEdge(from: String, to: String)

/** The term type of a concept. */
final case class ConceptType(rxcui: String, tty: String)

/** A concept and one ingredient it leads to, before the term type is attached. */
final case class IngredientLink(rxcui: String, ingredientRxcui: String)

/** How many concepts of a term type there are, how many of them reached an ingredient, and how many rows of
  * the map they make (a concept with two ingredients makes two).
  */
final case class TtyCoverage(tty: String, concepts: Long, withIngredient: Long, rows: Long)

/** The `raw.rxnorm_ingredient_map` part of the stage `raw.rxnorm`: follows the relationships in `RXNREL.RRF`
  * from every brand, salt and product concept to its ingredients.
  */
object IngredientMapBuilder {

  val FileName: String = "RXNREL.RRF"

  val IngredientType: String = "IN"

  /** The `RELA` values that lead one step towards an ingredient. A line reads "`RXCUI2` `RELA` `RXCUI1`", so
    * the concept that is one step further from the ingredient is `RXCUI2`:
    *
    *   - `tradename_of`: a brand name to its ingredient, and a branded form to its clinical form
    *   - `form_of`: a precise ingredient (salt) to its ingredient
    *   - `has_part`: a multiple ingredient to each ingredient
    *   - `has_ingredient`: a drug component (and other forms) to its ingredient or brand name
    *   - `consists_of`: a drug to its components
    */
  val Relationships: Set[String] = Set("tradename_of", "form_of", "has_part", "has_ingredient", "consists_of")

  /** When a concept has several term types, the first of these wins. */
  val PreferredTypes: Seq[String] = Seq("IN", "PIN", "MIN", "BN")

  /** Term types of extra names (synonyms, prescribable names), which every kind of concept can carry. They
    * say nothing about what the concept is, so they are used only when a concept has no other type.
    */
  val SynonymTypes: Set[String] = Set("SY", "TMSY", "PSN", "ET")

  private val log = LoggerFactory.getLogger("medsignal.raw.rxnorm.IngredientMapBuilder")

  /** The step a relationship line stands for, or `None` for a line that does not lead towards an ingredient
    * or that relates names instead of concepts.
    */
  def edge(rel: RxRel): Option[IngredientEdge] =
    if (Relationships(rel.rela) && rel.rxcui1.nonEmpty && rel.rxcui2.nonEmpty && rel.rxcui1 != rel.rxcui2)
      Some(IngredientEdge(from = rel.rxcui2, to = rel.rxcui1))
    else None

  /** One term type for a concept: `IN`, `PIN`, `MIN`, `BN` in that order, then any type that is not a synonym
    * type, then any; ties go to the alphabetically first. `None` only for no types at all.
    */
  def preferredType(types: Seq[String]): Option[String] =
    PreferredTypes
      .find(types.contains)
      .orElse(types.filterNot(SynonymTypes).sorted.headOption)
      .orElse(types.sorted.headOption)

  /** Replaces the table from `<rrfPath>/RXNREL.RRF` and the names already in `raw.rxnorm_names`. */
  def build(rrfPath: String, ctx: RunContext): StageResult = {
    implicit val spark: SparkSession = ctx.spark
    import spark.implicits._
    val runId = ctx.runId
    val maxHops = Settings.config.getInt("medsignal.rxnorm.maxIngredientHops")

    val parsed = spark.read
      .textFile(s"$rrfPath/$FileName")
      .rdd
      .zipWithIndex()
      .mapPartitions { lines =>
        val parse = RxRelParser.parser() // built on the executor, once per partition
        lines.map { case (line, index) => ParsedRel.from(index + 1, line, parse(line)) }
      }
      .toDS()
      .cache()

    val types = conceptTypes(Delta.read[RxNormName](Tables.raw("rxnorm_names"))).cache()

    try {
      val rejects =
        parsed.flatMap(p => p.error.map(Reject(RxNormNamesLoader.Source, FileName, p.line, p.raw, _, runId)))

      // an ingredient is its own ingredient, and is never mapped to another one
      val ingredients = types.filter(_.tty == IngredientType).map(t => IngredientLink(t.rxcui, t.rxcui))
      val steps = parsed.flatMap(_.row.flatMap(edge)).distinct()
      val edges = steps
        .join(ingredients, steps("from") === ingredients("rxcui"), "left_anti")
        .as[IngredientEdge]
        .cache()

      val links = expand(edges, ingredients, ingredients, maxHops)
      val map = links
        .joinWith(types, links("rxcui") === types("rxcui"))
        .map { case (link, concept) => RxNormIngredientMap(link.rxcui, link.ingredientRxcui, concept.tty) }
        .distinct()

      Delta.overwrite(map, Tables.raw("rxnorm_ingredient_map"))
      Rejects.write(rejects)

      // one pass: every line, the lines with a row, the lines with an error
      val (lines, read, rejected) =
        parsed.agg(count(lit(1)), count($"row"), count($"error")).as[(Long, Long, Long)].head()
      if (lines != read + rejected)
        throw new IllegalStateException(s"$FileName: $lines lines but $read rows and $rejected rejects")

      val written = Delta.read[RxNormIngredientMap](Tables.raw("rxnorm_ingredient_map"))
      val rowsOut = written.count()
      log.info(s"$FileName: $lines lines, ${edges.count()} steps towards an ingredient, $rejected rejects")
      log.info(s"rxnorm_ingredient_map: $rowsOut rows, at most $maxHops steps")
      coverage(types, written).foreach(c =>
        log.info(
          s"rxnorm_ingredient_map tty ${c.tty}: ${c.withIngredient} of ${c.concepts} concepts mapped, ${c.rows} rows"
        )
      )
      edges.unpersist()
      StageResult(rowsIn = lines, rowsOut = rowsOut, rowsRejected = rejected)
    } finally {
      parsed.unpersist()
      types.unpersist()
    }
  }

  /** One term type per concept, from its `RXNORM` names. */
  def conceptTypes(names: Dataset[RxNormName]): Dataset[ConceptType] = {
    import names.sparkSession.implicits._
    names
      .filter(_.sab == "RXNORM")
      .groupByKey(_.rxcui)
      .flatMapGroups((rxcui, rows) => preferredType(rows.map(_.tty).toSeq).map(ConceptType(rxcui, _)))
  }

  /** Concepts per term type, with how many of them are in the map. Sorted by term type. */
  def coverage(types: Dataset[ConceptType], map: Dataset[RxNormIngredientMap]): Seq[TtyCoverage] = {
    import types.sparkSession.implicits._
    val mapped = map.groupBy($"rxcui").agg(count(lit(1)).as("links"))
    types
      .join(mapped, Seq("rxcui"), "left")
      .groupBy($"tty")
      .agg(
        count(lit(1)).as("concepts"),
        count($"links").as("withIngredient"),
        coalesce(sum($"links"), lit(0L)).as("rows")
      )
      .as[TtyCoverage]
      .collect()
      .toSeq
      .sortBy(_.tty)
  }

  /** Maps the concepts one step further from the ingredient, `hopsLeft` times at most. Each pass joins only
    * the links added by the pass before it (`frontier`) with the edges, and the passes stop when one adds
    * nothing. A link already known is never added again, so a cycle in the relationships ends. Each pass is
    * materialized, so `known` stays a union of at most `hopsLeft` stored pieces.
    */
  @tailrec
  private def expand(
      edges: Dataset[IngredientEdge],
      known: Dataset[IngredientLink],
      frontier: Dataset[IngredientLink],
      hopsLeft: Int
  ): Dataset[IngredientLink] =
    if (hopsLeft <= 0) known
    else {
      import edges.sparkSession.implicits._
      val added = edges
        .joinWith(frontier, edges("to") === frontier("rxcui"))
        .map { case (step, link) => IngredientLink(step.from, link.ingredientRxcui) }
        .except(known)
        .localCheckpoint()
      if (added.isEmpty) known
      else expand(edges, known.union(added), added, hopsLeft - 1)
    }
}
