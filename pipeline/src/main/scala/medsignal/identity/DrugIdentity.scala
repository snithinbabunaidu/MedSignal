package medsignal.identity

import java.nio.file.Paths

import medsignal.common.{Delta, Settings, Tables}
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.rxnorm.{RxNormIngredientMap, RxNormName}
import org.apache.spark.sql.{Dataset, SparkSession}

/** What resolving needs, in one value that can be broadcast.
  *
  * @param ambiguousNames
  *   RxNorm names left out of the index because their concepts lead to different ingredients
  */
final case class ResolverData(index: NameIndex, overrides: Map[String, Seq[String]], ambiguousNames: Long)

/** What one call added to `clean.drug_xref`. */
final case class Resolution(newStrings: Long, rowsAppended: Long)

/** The only place where a drug name becomes an `rxcui`. FAERS (S2, S3), labels (S4) and recalls (S5) all go
  * through `clean.drug_xref`, which this object owns.
  *
  * A string already in the table is never resolved again, with two exceptions: a string that has a row in the
  * override file (`applyOverrides`) and, on request, the strings that did not resolve (`reresolveUnmatched`).
  */
object DrugIdentity {

  val StageName: String = "identity.drug_xref"

  def path: String = Tables.clean("drug_xref")

  /** The `rawName` under which a FAERS drug row is stored and joined: the drug name, or the active-ingredient
    * text when the name is empty. S3 builds its join key with this function.
    */
  def faersKey(drugname: String, prodAi: Option[String]): String = {
    val name = DrugNames.key(Option(drugname).getOrElse(""))
    if (name.nonEmpty) name else prodAi.map(DrugNames.key).getOrElse("")
  }

  /** Resolves the names not yet in `clean.drug_xref`, appends them, and returns every row of the given names.
    * Labels and recalls call this with their own strings.
    */
  def ensureResolved(names: Dataset[String])(implicit spark: SparkSession): Dataset[DrugXref] = {
    import spark.implicits._
    ensureResolvedCandidates(names.map(NameCandidate(_, None)))
  }

  /** The same for names that come with active-ingredient text. Overrides are applied first. */
  def ensureResolvedCandidates(
      candidates: Dataset[NameCandidate]
  )(implicit spark: SparkSession): Dataset[DrugXref] = {
    import spark.implicits._
    applyOverrides()
    resolveNew(candidates)
    val wanted = candidates.map(c => DrugNames.key(c.rawName)).filter(_.nonEmpty).distinct().toDF("rawName")
    Delta.read[DrugXref](path).join(wanted, Seq("rawName"), "left_semi").as[DrugXref]
  }

  /** Resolves the candidates whose name the table does not have and appends their rows. Appending only those
    * is what makes a second run add nothing. Creates the table when it does not exist.
    */
  def resolveNew(candidates: Dataset[NameCandidate])(implicit spark: SparkSession): Resolution = {
    import spark.implicits._
    val shared = spark.sparkContext.broadcast(loadData())
    val keyed = candidates
      .map(c => NameCandidate(DrugNames.key(c.rawName), c.prodAi.map(_.trim).filter(_.nonEmpty)))
      .filter(_.rawName.nonEmpty)
    val known = Delta.readOrEmpty[DrugXref](path).select($"rawName").distinct()
    val fresh = keyed
      .join(known, Seq("rawName"), "left_anti")
      .as[NameCandidate]
      .groupByKey(_.rawName)
      .reduceGroups(preferred _)
      .map(_._2)
    val resolved = fresh
      .flatMap(c => Resolver.resolve(c, shared.value.index, shared.value.overrides))
      .persist()
    try {
      val rows = resolved.count()
      val strings = resolved.select($"rawName").distinct().count()
      Delta.append(resolved, path)
      Resolution(strings, rows)
    } finally {
      resolved.unpersist()
      shared.unpersist()
    }
  }

  /** For each string in the override file that the table has with other rows than the override rows: drops
    * that string's rows and writes the override rows. This is how adding an override re-resolves a string.
    * Writes nothing when nothing differs. Returns the rows written for changed strings.
    */
  def applyOverrides()(implicit spark: SparkSession): Long =
    if (!Delta.exists(path)) 0L
    else {
      import spark.implicits._
      val wanted: Map[String, Set[DrugXref]] = readOverrides().map { case (name, rxcuis) =>
        name -> rxcuis
          .map(rxcui =>
            DrugXref(name, Some(rxcui), Resolver.Override, Resolver.confidence(Resolver.Override))
          )
          .toSet
      }
      if (wanted.isEmpty) 0L
      else {
        val table = Delta.read[DrugXref](path)
        val current = table.filter($"rawName".isin(wanted.keys.toSeq: _*)).collect().groupBy(_.rawName)
        val changed = current.collect { case (name, rows) if rows.toSet != wanted(name) => name }.toSeq
        if (changed.isEmpty) 0L
        else {
          val replacement = changed.flatMap(wanted)
          rewrite(table.filter(!$"rawName".isin(changed: _*)).union(replacement.toDS()))
          replacement.length.toLong
        }
      }
    }

  /** After a new RxNorm release: resolves the strings with method `none` again, by name only, and rewrites
    * the table. Rows that were resolved are passed through unchanged. Returns the rows that now carry an
    * `rxcui`.
    */
  def reresolveUnmatched()(implicit spark: SparkSession): Long =
    if (!Delta.exists(path)) 0L
    else {
      import spark.implicits._
      val shared = spark.sparkContext.broadcast(loadData())
      val table = Delta.read[DrugXref](path)
      val again = table
        .filter($"method" === Resolver.Unmatched)
        .flatMap(x =>
          Resolver.resolve(NameCandidate(x.rawName, None), shared.value.index, shared.value.overrides)
        )
        .persist()
      try {
        val found = again.filter($"rxcui".isNotNull).count()
        if (found > 0L) rewrite(table.filter($"method" =!= Resolver.Unmatched).union(again))
        found
      } finally {
        again.unpersist()
        shared.unpersist()
      }
    }

  /** The name index and the overrides. A formulary ingredient that the RxNorm release does not hold at all
    * (one with no product on the market) is indexed under its formulary name, so that it can still resolve.
    */
  def loadData()(implicit spark: SparkSession): ResolverData = {
    val built = loadIndex()
    ResolverData(built.index, readOverrides(), built.ambiguous)
  }

  /** The name index with the names it left out. */
  def loadIndex()(implicit spark: SparkSession): NameIndex.Built = {
    import spark.implicits._
    val names = Delta.read[RxNormName](Tables.raw("rxnorm_names"))
    val ingredientMap = Delta.read[RxNormIngredientMap](Tables.raw("rxnorm_ingredient_map"))
    val absent = Delta
      .readOrEmpty[FormularyDrug](Tables.raw("formulary"))
      .join(names.select($"rxcui").distinct(), Seq("rxcui"), "left_anti")
      .as[FormularyDrug]
    NameIndex.buildCounted(
      names.union(absent.map(f => RxNormName(f.rxcui, "IN", f.ingredient, "FORMULARY"))),
      ingredientMap.union(absent.map(f => RxNormIngredientMap(f.rxcui, f.rxcui, "IN")))
    )
  }

  /** The override file, `<dataDir>/reference/drug_overrides.csv`. A file that cannot be read stops the run.
    */
  def readOverrides(): Map[String, Seq[String]] =
    Overrides
      .read(Paths.get(Settings.referenceDir, Overrides.FileName))
      .fold(message => throw new IllegalStateException(s"$StageName: $message"), identity)

  /** Of two candidates for one name, the one with active-ingredient text; of two with text, the first
    * alphabetically, so that the choice does not depend on row order.
    */
  private def preferred(a: NameCandidate, b: NameCandidate): NameCandidate =
    (a.prodAi, b.prodAi) match {
      case (Some(x), Some(y)) => if (x <= y) a else b
      case (Some(_), None)    => a
      case _                  => b
    }

  /** Replaces the table with `rows`, which were read from it: they are held in memory first, so the write
    * does not read the files it replaces.
    */
  private def rewrite(rows: Dataset[DrugXref]): Unit = {
    val held = rows.persist()
    try {
      held.count()
      Delta.overwrite(held, path)
    } finally {
      held.unpersist()
      ()
    }
  }
}
