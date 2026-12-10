package medsignal.raw.trials

import java.nio.file.{Path, Paths}

import medsignal.common.{Reject, RunContext}
import org.apache.spark.sql.{Dataset, Row}
import org.apache.spark.sql.functions._
import org.apache.spark.storage.StorageLevel

private[trials] final case class ArmGroup(id: Option[String], title: Option[String])
private[trials] final case class ArmStat(
    groupId: Option[String],
    numAffected: Option[Long],
    numAtRisk: Option[Long]
)
private[trials] final case class TrialEvent(term: Option[String], stats: Option[Seq[ArmStat]])
private[trials] final case class Study(
    file: String,
    position: Int,
    nctId: Option[String],
    hasModule: Boolean,
    groups: Option[Seq[ArmGroup]],
    serious: Option[Seq[TrialEvent]],
    other: Option[Seq[TrialEvent]]
)

/** One stat with what is needed to make a row or a reject of it. */
private[trials] final case class StatLine(
    file: String,
    nctId: Option[String],
    term: Option[String],
    serious: Boolean,
    groupId: Option[String],
    numAffected: Option[Long],
    numAtRisk: Option[Long],
    intervention: Option[String],
    rxcui: Option[String],
    reason: String
)

/** Where the copy of a trial that is kept is, and the ingredients it was found under. */
private[trials] final case class Found(file: String, position: Int, rxcuis: Set[String])

final case class TrialCounts(
    rowsIn: Long,
    rowsOut: Long,
    rowsRejected: Long,
    trials: Long,
    withoutModule: Long,
    armsOfSeveralIngredients: Long
)

final case class TrialLoad(rows: Dataset[TrialAdverseEvent], rejects: Dataset[Reject], counts: TrialCounts)

/** Saved pages to rows and rejects. */
object TrialJsonReader {

  val Source = "trials"

  def read(rawDir: String, formulary: Seq[(String, String)], ctx: RunContext): TrialLoad = {
    val spark = ctx.spark
    import spark.implicits._

    val root = Paths.get(rawDir).toAbsolutePath.normalize
    val rootPath = root.toString
    val relative = udf((uri: String) => relativeTo(rootPath, uri))
    val pages = spark.read
      .schema(TrialAdverseEvent.pageSchema)
      .option("multiLine", "true")
      .json(s"$root/*/page-*.json")
      .withColumn("file", relative(input_file_name()))
      // folders of drugs that have left the formulary are not read
      .filter(substring_index($"file", "/", 1).isin(formulary.map(_._1): _*))

    val module = "study.resultsSection.adverseEventsModule"
    val studies = pages
      .select($"file", posexplode($"studies").as(Seq("position", "study")))
      .select(
        $"file",
        $"position",
        $"study.protocolSection.identificationModule.nctId".as("nctId"),
        col(module).isNotNull.as("hasModule"),
        col(s"$module.eventGroups").as("groups"),
        col(s"$module.seriousEvents").as("serious"),
        col(s"$module.otherEvents").as("other")
      )
      .as[Study]

    // a trial found under several ingredients is kept once
    val found: Map[String, Found] = studies
      .filter(_.nctId.nonEmpty)
      .map(s => (s.nctId.getOrElse(""), s.file, s.position))
      .collect()
      .groupBy(_._1)
      .map { case (nctId, copies) =>
        val (_, file, position) = copies.minBy { case (_, f, p) => (rxcuiOrder(folder(f)), f, p) }
        nctId -> Found(file, position, copies.map(c => folder(c._2)).toSet)
      }
    val kept = spark.sparkContext.broadcast(found)
    val names = spark.sparkContext.broadcast(formulary.map { case (r, n) => (r, n.toLowerCase) })

    val unique = studies.filter { s =>
      s.nctId.forall(id => kept.value.get(id).exists(f => f.file == s.file && f.position == s.position))
    }
    val withModule = unique.filter(_.hasModule)
    def candidates(s: Study): Seq[(String, String)] = {
      val rxcuis = s.nctId.flatMap(kept.value.get).map(_.rxcuis).getOrElse(Set.empty[String])
      names.value.filter { case (rxcui, _) => rxcuis(rxcui) }
    }

    val stats = withModule.flatMap(s => lines(s, candidates(s))).persist(StorageLevel.MEMORY_AND_DISK)
    val rows = stats
      .filter(_.reason.isEmpty)
      .map { s =>
        TrialAdverseEvent(
          s.nctId.getOrElse(""),
          s.intervention.getOrElse(""),
          s.rxcui,
          s.term.getOrElse(""),
          s.serious,
          s.numAffected.getOrElse(0L),
          s.numAtRisk.getOrElse(0L)
        )
      }
    val badStats = stats
      .filter(_.reason.nonEmpty)
      .select(
        lit(Source).as("source"),
        $"file",
        lit(0L).as("line"),
        to_json(struct($"nctId", $"term", $"serious", $"groupId", $"numAffected", $"numAtRisk")).as("raw"),
        $"reason",
        lit(ctx.runId).as("runId")
      )
      .as[Reject]
    val badPages = pages
      .filter($"studies".isNull)
      .map { (r: Row) => Reject(Source, r.getAs[String]("file"), 0L, "", "unparseable page", ctx.runId) }
    val rejects = badStats.union(badPages).persist()

    val counts = TrialCounts(
      rowsIn = stats.count() + badPages.count(), // a page that cannot be read counts as one
      rowsOut = rows.count(),
      rowsRejected = rejects.count(),
      trials = withModule.count(),
      withoutModule = unique.filter(!_.hasModule).count(),
      armsOfSeveralIngredients = withModule
        .flatMap(s => s.groups.getOrElse(Nil).flatMap(_.title).map(t => matching(t, candidates(s)).size))
        .filter(_ > 1)
        .count()
    )
    if (counts.rowsIn != counts.rowsOut + counts.rowsRejected)
      throw new IllegalStateException(s"raw.trials: rows in are not rows out plus rejects: $counts")
    TrialLoad(rows, rejects, counts)
  }

  private def lines(s: Study, candidates: Seq[(String, String)]): Seq[StatLine] = {
    val titles = s.groups.getOrElse(Nil).flatMap(g => g.id.map(_ -> g.title)).toMap
    def of(events: Option[Seq[TrialEvent]], serious: Boolean): Seq[StatLine] =
      for {
        event <- events.getOrElse(Nil)
        stat <- event.stats.getOrElse(Nil)
      } yield {
        val title = stat.groupId.flatMap(titles.get).flatten
        val reasons = Seq(
          "missing nctId" -> s.nctId.isEmpty,
          "missing term" -> event.term.isEmpty,
          "missing numAffected" -> stat.numAffected.isEmpty,
          "missing numAtRisk" -> stat.numAtRisk.isEmpty,
          "unknown groupId" -> !stat.groupId.exists(titles.contains),
          "missing arm title" -> (stat.groupId.exists(titles.contains) && title.isEmpty)
        ).collect { case (reason, true) => reason }
        StatLine(
          s.file,
          s.nctId,
          event.term,
          serious,
          stat.groupId,
          stat.numAffected,
          stat.numAtRisk,
          title,
          title.flatMap(t => matching(t, candidates).headOption),
          reasons.mkString("; ")
        )
      }
    of(s.serious, serious = true) ++ of(s.other, serious = false)
  }

  /** The ingredients an arm title names as whole words, longest name first, then smallest rxcui. A name
    * inside a longer word does not count: an escitalopram arm is not a citalopram arm, nor esomeprazole
    * omeprazole, nor levofloxacin ofloxacin.
    */
  private[trials] def matching(title: String, candidates: Seq[(String, String)]): Seq[String] = {
    val lower = title.toLowerCase
    candidates
      .filter { case (_, name) => namesWhole(lower, name) }
      .sortBy { case (rxcui, name) => (-name.length, rxcuiOrder(rxcui)) }
      .map(_._1)
  }

  /** True when `name` stands in `text` with no letter directly before or after it. A digit may follow, as in
    * "citalopram20mg".
    */
  private[trials] def namesWhole(text: String, name: String): Boolean = {
    def edge(i: Int): Boolean = i < 0 || i >= text.length || !Character.isLetter(text.charAt(i))
    name.nonEmpty && Iterator
      .iterate(text.indexOf(name))(i => text.indexOf(name, i + 1))
      .takeWhile(_ >= 0)
      .exists(i => edge(i - 1) && edge(i + name.length))
  }

  /** Orders identifiers as numbers. */
  private def rxcuiOrder(rxcui: String): (Int, String) = (rxcui.length, rxcui)

  private def folder(file: String): String = file.takeWhile(_ != '/')

  private def relativeTo(root: String, uri: String): String = {
    val path: Path = Paths.get(new java.net.URI(uri).getPath)
    Paths.get(root).relativize(path).toString
  }
}
