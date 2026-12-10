package medsignal.advanced.ranking

import medsignal.advanced.interactions.InteractionSignal
import org.apache.spark.ml.{Pipeline, PipelineModel}
import org.apache.spark.ml.classification.{
  GBTClassificationModel,
  GBTClassifier,
  LogisticRegression,
  LogisticRegressionModel
}
import org.apache.spark.ml.feature.{StandardScaler, VectorAssembler}
import org.apache.spark.ml.functions.vector_to_array
import org.apache.spark.sql.{DataFrame, Dataset}
import org.apache.spark.sql.functions.{col, lit, max, when}

/** The rankers that are compared: the transparent score as it stands, and two small Spark MLlib models.
  *
  * The models are kept small on purpose (shallow trees, a regularised regression): with few positives a large
  * model memorises them. Nothing here is tuned, and nothing looks at the test set.
  */
object Rankers {

  val Score: String = "score"
  val Logistic: String = "logistic"
  val Gbt: String = "gbt"
  val GbtWithInteractions: String = "gbt_with_interactions"

  /** The model features. `score` is not among them: it is the baseline. */
  val Features: Seq[String] = Seq(
    "logCases",
    "prr",
    "chiSquare",
    "rorLower",
    "seriousShare",
    "growth4q",
    "indicationFlag",
    "spikeFlag",
    "classPeers"
  )

  /** The extra feature of the variant `gbt_with_interactions`. It is computed from all data, quarters after
    * the example's included, so it leaks the future.
    */
  val InteractionRatio: String = "interactionRatio"

  private def isPositive(label: Double): Boolean = label > 0.5

  /** The weight of a positive training example, negatives over positives, so that both classes weigh the same
    * in total. `None` when the training set has no positive.
    */
  def positiveWeight(positives: Long, negatives: Long): Option[Double] =
    if (positives <= 0L) None else Some(negatives.toDouble / positives.toDouble)

  /** Adds the column `weight`: 1.0 for a negative, `positiveWeight` for a positive. For the training set
    * only.
    */
  def weighted(train: DataFrame, positiveWeight: Double): DataFrame =
    train.withColumn("weight", when(col("label") > lit(0.5), lit(positiveWeight)).otherwise(lit(1.0)))

  private def assembler(features: Seq[String]): VectorAssembler =
    new VectorAssembler().setInputCols(features.toArray).setOutputCol("features")

  /** Logistic regression on standardised features, fitted on a weighted training set. */
  def logistic(train: DataFrame, features: Seq[String] = Features): PipelineModel = {
    val scaler = new StandardScaler().setInputCol("features").setOutputCol("scaled")
    val regression = new LogisticRegression()
      .setFeaturesCol("scaled")
      .setLabelCol("label")
      .setWeightCol("weight")
      .setRegParam(0.1)
      .setMaxIter(100)
    new Pipeline().setStages(Array(assembler(features), scaler, regression)).fit(train)
  }

  /** Gradient-boosted trees of depth 3, fitted on a weighted training set. */
  def gbt(train: DataFrame, seed: Long, features: Seq[String] = Features): PipelineModel = {
    val trees = new GBTClassifier()
      .setFeaturesCol("features")
      .setLabelCol("label")
      .setWeightCol("weight")
      .setMaxDepth(3)
      .setMaxIter(50)
      .setStepSize(0.1)
      .setSeed(seed)
    new Pipeline().setStages(Array(assembler(features), trees)).fit(train)
  }

  /** (prediction, label) for every row: the model's probability of the positive class. */
  def scored(model: PipelineModel, data: DataFrame): Seq[(Double, Double)] = {
    import data.sparkSession.implicits._
    model
      .transform(data)
      .select(vector_to_array(col("probability")).getItem(1).as("prediction"), col("label"))
      .as[(Double, Double)]
      .collect()
      .toSeq
  }

  /** (prediction, label) of the baseline: the transparent score itself. */
  def baseline(data: Dataset[RankingExample]): Seq[(Double, Double)] = {
    import data.sparkSession.implicits._
    data.map(e => (e.score, e.label)).collect().toSeq
  }

  /** The coefficient of each standardised feature in a fitted logistic pipeline. */
  def coefficients(model: PipelineModel, features: Seq[String] = Features): Seq[(String, Double)] =
    model.stages.toSeq.collect { case m: LogisticRegressionModel =>
      features.zip(m.coefficients.toArray.toSeq)
    }.flatten

  /** The importance of each feature in a fitted boosted-tree pipeline; the importances add up to 1. */
  def importances(model: PipelineModel, features: Seq[String] = Features): Seq[(String, Double)] =
    model.stages.toSeq.collect { case m: GBTClassificationModel =>
      features.zip(m.featureImportances.toArray.toSeq)
    }.flatten

  /** For every drug and reaction, the highest interaction ratio over the partner drugs: the columns `rxcui`,
    * `term` and `interactionRatio`. Ratios that are not defined or not finite are left out.
    */
  def bestInteraction(signals: Dataset[InteractionSignal]): DataFrame = {
    import signals.sparkSession.implicits._
    signals
      .flatMap { s =>
        s.interactionRatio.filter(r => !r.isNaN && !r.isInfinite).toSeq.flatMap { ratio =>
          Seq((s.rxcuiA, s.term, ratio), (s.rxcuiB, s.term, ratio))
        }
      }
      .toDF("rxcui", "term", InteractionRatio)
      .groupBy(col("rxcui"), col("term"))
      .agg(max(col(InteractionRatio)).as(InteractionRatio))
  }

  /** Adds the column `interactionRatio` to examples, 0.0 where the pair has none. */
  def withInteractions(examples: DataFrame, best: DataFrame): DataFrame =
    examples.join(best, Seq("rxcui", "term"), "left").na.fill(0.0, Seq(InteractionRatio))

  /** The places of the positives in the ranking, 1 being the top; examples with the same prediction share the
    * last place of their group.
    */
  def positiveRanks(pairs: Seq[(Double, Double)]): Seq[Int] = {
    val below = pairs.map(_._1).groupBy(identity).map { case (value, same) => value -> same.length }
    val places =
      below.toSeq.sortBy(-_._1).scanLeft((0.0, 0)) { case ((_, seen), (value, size)) => (value, seen + size) }
    val placeOf = places.drop(1).toMap
    pairs.collect { case (prediction, label) if isPositive(label) => placeOf.getOrElse(prediction, 0) }.sorted
  }
}
