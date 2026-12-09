package medsignal.advanced.interactions

import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.stats.Disproportionality
import org.apache.spark.sql.{DataFrame, Dataset}
import org.apache.spark.sql.functions.{col, concat, lit, typedLit}
import org.graphframes.GraphFrame

/** The same selection as `Interactions.candidates`, written as a search for triangles in a graph.
  *
  * Vertices are the formulary drugs and the reactions. A pair and reaction is an edge from drug A to drug B
  * that carries the reaction and the pair PRR; a drug and reaction is an edge from the drug to the reaction
  * that carries the single-drug PRR. A candidate is a triangle: the pair edge, and the edges from both drugs
  * to the reaction of the pair edge.
  */
object InteractionGraph {

  val Motif: String = "(a)-[ab]->(b); (a)-[ar]->(r); (b)-[br]->(r)"

  /** The triangle is about one reaction; the pair passes the PRR screen and neither drug alone does. A
    * single-drug PRR that is not defined does not count against the pair, but one of the two must be defined,
    * as in `Interactions.isCandidate`.
    */
  val Condition: String =
    s"ab.term = r.term and ab.pairPrr >= ${Disproportionality.MinPrr} " +
      s"and (ar.prr is null or ar.prr < ${Disproportionality.MinPrr}) " +
      s"and (br.prr is null or br.prr < ${Disproportionality.MinPrr}) " +
      "and (ar.prr is not null or br.prr is not null)"

  private def reactionId(term: String = "term") = concat(lit("R:"), col(term))

  /** Edges for the rows that pass the chi-square screen, the same rows the join version starts from. */
  def edges(signals: Dataset[InteractionSignal]): DataFrame = {
    val screened = signals.filter(col("chiSquare") >= Disproportionality.MinChiSquare)
    val pair = screened.select(
      col("rxcuiA").as("src"),
      col("rxcuiB").as("dst"),
      lit("pair").as("kind"),
      col("term"),
      typedLit(Option.empty[Double]).as("prr"),
      col("pairPrr").cast("double").as("pairPrr")
    )
    def single(drug: String, prr: String): DataFrame =
      screened.select(
        col(drug).as("src"),
        reactionId().as("dst"),
        lit("single").as("kind"),
        col("term"),
        col(prr).as("prr"),
        typedLit(Option.empty[Double]).as("pairPrr")
      )
    pair.unionByName(single("rxcuiA", "prrA").unionByName(single("rxcuiB", "prrB")).distinct())
  }

  def vertices(signals: Dataset[InteractionSignal], formulary: Dataset[FormularyDrug]): DataFrame = {
    val drugs = formulary
      .select(col("rxcui").as("id"), lit("drug").as("kind"), typedLit(Option.empty[String]).as("term"))
      .distinct()
    val reactions = signals
      .select(col("term"))
      .distinct()
      .select(reactionId().as("id"), lit("reaction").as("kind"), col("term"))
    drugs.unionByName(reactions)
  }

  def graph(signals: Dataset[InteractionSignal], formulary: Dataset[FormularyDrug]): GraphFrame =
    GraphFrame(vertices(signals, formulary), edges(signals))

  /** `rxcuiA`, `rxcuiB`, `term` of every triangle that meets `Condition`. */
  def find(g: GraphFrame): DataFrame =
    g.find(Motif)
      .filter(Condition)
      .selectExpr("a.id as rxcuiA", "b.id as rxcuiB", "r.term as term")
      .distinct()
}
