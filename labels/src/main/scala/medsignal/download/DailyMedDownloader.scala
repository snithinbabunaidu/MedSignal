package medsignal.download

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.security.MessageDigest
import java.time.Instant
import java.util.zip.{ZipEntry, ZipInputStream}
import scala.util.Try

final case class Options(
    dataDir: Path,
    listOnly: Boolean = false,
    ingredient: Option[String] = None,
    maxSetIds: Int = 0,
    perIngredient: Int = 10,
    requestsPerSecond: Int = 4
)

/** A version or call that could not be fetched, and why. */
final case class FailedItem(item: String, reason: String)

final case class Summary(
    ingredients: Int = 0,
    setIds: Int = 0,
    versionsListed: Int = 0,
    downloaded: Int = 0,
    alreadyPresent: Int = 0,
    skipped: Int = 0,
    failed: Seq[FailedItem] = Vector.empty,
    noLabel: Seq[String] = Vector.empty,
    labelsFound: Int = 0
):
  def unavailable: Int = failed.count(_.reason.startsWith(Http.notFound))

  def report: String =
    (Seq(
      s"ingredients=$ingredients labelsFound=$labelsFound setIds=$setIds versionsListed=$versionsListed " +
        s"downloaded=$downloaded alreadyPresent=$alreadyPresent skipped=$skipped " +
        s"failed=${failed.size} (of which HTTP 404: $unavailable)",
      s"no prescription label: ${if noLabel.isEmpty then "none" else noLabel.mkString(", ")}"
    ) ++ failed.map(f => s"failed ${f.item}: ${f.reason}")).mkString("\n")

/** Saves the versions of the prescription labels of every formulary ingredient. */
object DailyMedDownloader:

  private final case class Skip(setId: String, ingredient: String, reason: String)

  private final case class State(
      manifest: Map[(String, Int), ManifestRow],
      skips: Map[String, Skip],
      seen: Set[String],
      summary: Summary
  ):
    def update(f: Summary => Summary): State = copy(summary = f(summary))
    def fail(item: String, reason: String): State =
      update(s => s.copy(failed = s.failed :+ FailedItem(item, reason)))

  private enum Fetched:
    case Saved(row: ManifestRow)
    case NotPrescription(code: String)

  private val skipHeader = Seq("setId", "ingredient", "reason")

  /** Left when the local files cannot be read or written; a failed download is counted in the summary. */
  def run(
      http: Http,
      dataDir: Path,
      options: Options,
      log: String => Unit = _ => ()
  ): Either[String, Summary] =
    val folder = dataDir.resolve("raw").resolve("dailymed")
    for
      all <- Formulary.read(dataDir.resolve("reference").resolve("formulary.csv"))
      rows = all.filter(r => options.ingredient.forall(_.equalsIgnoreCase(r.ingredient)))
      _ <- Either.cond(rows.nonEmpty, (), "no formulary ingredient to download")
      manifest <- LabelManifest.read(folder.resolve("manifest.tsv"))
      skips <- LabelManifest.readTsv(folder.resolve("skipped.tsv"), skipHeader)
      start = State(
        manifest.map(r => (r.setId, r.version) -> r).toMap,
        skips.collect { case Seq(id, ingredient, reason) => id -> Skip(id, ingredient, reason) }.toMap,
        Set.empty,
        Summary(ingredients = rows.size)
      )
      end <- foldEither(rows, start)(ingredient(http, folder, options, log))
    yield end.summary

  private def foldEither[A, S](items: Iterable[A], start: S)(
      f: (S, A) => Either[String, S]
  ): Either[String, S] =
    items.foldLeft[Either[String, S]](Right(start))((acc, a) => acc.flatMap(f(_, a)))

  private def ingredient(http: Http, folder: Path, options: Options, log: String => Unit)(
      state: State,
      row: FormularyRow
  ): Either[String, State] =
    val held = state.manifest.valuesIterator.filter(_.rxcui == row.rxcui).map(_.setId).toSet
    chooseLabels(http, row, options, held) match
      case Left(reason)           => Right(state.fail(row.ingredient, reason))
      case Right((found, chosen)) =>
        val fresh = chosen.filterNot(r => state.seen(r.setId))
        val room = if options.maxSetIds > 0 then options.maxSetIds - state.seen.size else fresh.size
        val todo = fresh.take(math.max(0, room))
        val begun = state
          .copy(seen = state.seen ++ todo.map(_.setId))
          .update(s =>
            s.copy(
              setIds = s.setIds + todo.size,
              labelsFound = s.labelsFound + found,
              noLabel = if found == 0 then s.noLabel :+ row.ingredient else s.noLabel
            )
          )
        foldEither(todo, begun)(label(http, folder, options, row)).map { end =>
          val versions = end.summary.versionsListed - state.summary.versionsListed
          val downloaded = end.summary.downloaded - state.summary.downloaded
          // the choice can be read before anything is downloaded
          if options.listOnly then
            todo.foreach(r => log(s"  ${r.setId} v${r.currentVersion} ${r.publishedDate} ${r.title}"))
          log(
            s"${row.ingredient}: labels found $found, new set ids ${todo.size}, " +
              s"versions $versions, downloaded $downloaded"
          )
          end
        }

  /** The number of labels found, and the ones to download. The labels are looked up by the RxNorm id; the
    * name is used only when the id finds none, because a name search misses labels (valproate by name gives
    * the injections and no Depakote).
    */
  private def chooseLabels(
      http: Http,
      row: FormularyRow,
      options: Options,
      held: Set[String]
  ): Either[String, (Int, Seq[SplRef])] =
    val byId: Int => String = DailyMedApi.rxcuiListUrl(row.rxcui, _)
    val byName: Int => String = DailyMedApi.listUrl(row.ingredient, _)
    for
      found <- allPages(http, byId)
      refs <- if found.nonEmpty then Right(found) else allPages(http, byName)
      search = if found.nonEmpty then byId else byName
      brands <-
        if options.perIngredient <= 0 || refs.size <= options.perIngredient then Right(Seq.empty[SplRef])
        else
          foldEither(DailyMedApi.brandCategories, Seq.empty[SplRef])((done, category) =>
            allPages(http, page => DailyMedApi.brandListUrl(search(page), category)).map(done ++ _)
          )
    yield (
      refs.size,
      LabelChoice.choose(
        row.ingredient,
        brands.map(_.setId).toSet,
        refs,
        options.perIngredient,
        sameIngredient = found.nonEmpty,
        held = held
      )
    )

  private def allPages(http: Http, url: Int => String): Either[String, Seq[SplRef]] =
    def page(n: Int): Either[String, (Seq[SplRef], Int)] =
      http.get(url(n)).flatMap(b => DailyMedApi.decodeList(text(b)))
    page(1).flatMap { case (first, pages) =>
      foldEither(2 to pages, first)((done, n) => page(n).map(p => done ++ p._1)).map(_.distinctBy(_.setId))
    }

  private def label(http: Http, folder: Path, options: Options, row: FormularyRow)(
      state: State,
      ref: SplRef
  ): Either[String, State] =
    if state.skips.contains(ref.setId) then Right(state.update(s => s.copy(skipped = s.skipped + 1)))
    else
      http.get(DailyMedApi.historyUrl(ref.setId)).flatMap(b => DailyMedApi.decodeHistory(text(b))) match
        case Left(reason)   => Right(state.fail(ref.setId, reason))
        case Right(history) =>
          val listed = state.update(s => s.copy(versionsListed = s.versionsListed + history.size))
          if options.listOnly then Right(listed)
          else
            // newest first: the prescription check is made on the current version
            val end = history.reverse.foldLeft(listed)(version(http, folder, row, ref.setId))
            save(folder, state, end)

  private def version(http: Http, folder: Path, row: FormularyRow, setId: String)(
      state: State,
      v: SplVersion
  ): State =
    val present =
      state.manifest.get((setId, v.version)).exists(r => Files.exists(folder.resolve(r.file)))
    if state.skips.contains(setId) then state
    else if present then state.update(s => s.copy(alreadyPresent = s.alreadyPresent + 1))
    else
      fetch(http, folder, row, setId, v) match
        case Right(Fetched.Saved(r)) =>
          state
            .copy(manifest = state.manifest.updated((setId, v.version), r))
            .update(s => s.copy(downloaded = s.downloaded + 1))
        case Right(Fetched.NotPrescription(code)) =>
          // an older version of a label already saved as prescription is only a failed version
          if state.manifest.keysIterator.exists(_._1 == setId) then
            state.fail(s"$setId/${v.version}", s"document type $code")
          else
            state
              .copy(skips = state.skips.updated(setId, Skip(setId, row.ingredient, s"document type $code")))
              .update(s => s.copy(skipped = s.skipped + 1))
        case Left(reason) => state.fail(s"$setId/${v.version}", reason)

  private def fetch(
      http: Http,
      folder: Path,
      row: FormularyRow,
      setId: String,
      v: SplVersion
  ): Either[String, Fetched] =
    for
      body <- http.get(DailyMedApi.versionUrl(setId, v.version))
      xml <- if isZip(body) then xmlInZip(body) else Right(body)
      code <- checkHeader(xml, setId, v.version)
      result <-
        if !DailyMedApi.prescriptionCodes(code) then Right(Fetched.NotPrescription(code))
        else
          val file = s"$setId/${v.version}.xml"
          saveFile(folder.resolve(file), xml).map { _ =>
            Fetched.Saved(
              ManifestRow(
                setId,
                v.version,
                row.rxcui,
                row.ingredient,
                v.publishedDate,
                xml.length.toLong,
                sha256(xml),
                Instant.now.toString,
                file
              )
            )
          }
    yield result

  private def isZip(bytes: Array[Byte]): Boolean =
    bytes.length > 3 && bytes(0) == 'P' && bytes(1) == 'K'

  /** The one XML file of a zip; everything else in it is dropped. */
  private[download] def xmlInZip(bytes: Array[Byte]): Either[String, Array[Byte]] =
    Try {
      val zip = new ZipInputStream(new ByteArrayInputStream(bytes))
      Iterator
        .continually(Option(zip.getNextEntry))
        .takeWhile(_.isDefined)
        .flatten
        .flatMap((e: ZipEntry) =>
          if !e.isDirectory && e.getName.toLowerCase.endsWith(".xml") then Some(zip.readAllBytes()) else None
        )
        .toVector
    }.toEither.left
      .map(e => s"bad zip: $e")
      .flatMap {
        case Vector(xml) => Right(xml)
        case found       => Left(s"${found.size} XML files in the zip")
      }

  private val documentCode = """<code\b[^>]*?\bcode\s*=\s*["']([^"']+)["']""".r
  private val setIdRoot = """<setId\b[^>]*?\broot\s*=\s*["']([^"']+)["']""".r
  private val versionValue = """<versionNumber\b[^>]*?\bvalue\s*=\s*["']([^"']+)["']""".r

  /** The document type code, if the file is the label version asked for. */
  private[download] def checkHeader(xml: Array[Byte], setId: String, version: Int): Either[String, String] =
    val s = new String(xml, StandardCharsets.ISO_8859_1) // the header is ASCII
    val header = s.substring(0, math.max(0, Seq(s.indexOf("<component"), s.length).filter(_ >= 0).min))
    def first(r: scala.util.matching.Regex): Option[String] = r.findFirstMatchIn(header).map(_.group(1))
    for
      id <- first(setIdRoot).toRight("no setId in the file")
      number <- first(versionValue).toRight("no versionNumber in the file")
      _ <- Either.cond(id.equalsIgnoreCase(setId), (), s"the file has setId $id")
      _ <- Either.cond(number.toIntOption.contains(version), (), s"the file has version $number")
      code <- first(documentCode).toRight("no document type in the file")
    yield code

  private def saveFile(path: Path, bytes: Array[Byte]): Either[String, Unit] =
    Try {
      Files.createDirectories(path.getParent)
      val temporary = path.resolveSibling(s"${path.getFileName}.tmp")
      Files.write(temporary, bytes)
      Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      ()
    }.toEither.left.map(e => s"cannot write $path: $e")

  private def save(folder: Path, before: State, after: State): Either[String, State] =
    val rows = after.manifest.values.toSeq.sortBy(r => (r.setId, r.version))
    for
      _ <-
        if after.manifest == before.manifest then Right(())
        else LabelManifest.write(folder.resolve("manifest.tsv"), rows)
      _ <-
        if after.skips == before.skips then Right(())
        else
          val skips = after.skips.values.toSeq.sortBy(_.setId)
          LabelManifest.writeTsv(
            folder.resolve("skipped.tsv"),
            skipHeader,
            skips.map(k => Seq(k.setId, k.ingredient, k.reason))
          )
    yield after

  private def sha256(bytes: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  private def text(bytes: Array[Byte]): String = new String(bytes, StandardCharsets.UTF_8)

  private def defaultDataDir: Path = Paths.get(
    sys.props
      .get("medsignal.dataDir")
      .orElse(sys.env.get("MEDSIGNAL_DATA_DIR"))
      .getOrElse("data")
  )

  private[download] def parse(args: List[String], options: Options): Either[String, Options] = args match
    case Nil                            => Right(options)
    case "--data-dir" :: dir :: rest    => parse(rest, options.copy(dataDir = Paths.get(dir)))
    case "--list-only" :: rest          => parse(rest, options.copy(listOnly = true))
    case "--ingredient" :: name :: rest => parse(rest, options.copy(ingredient = Some(name)))
    case "--max-setids" :: n :: rest    =>
      number(n, 0).flatMap(v => parse(rest, options.copy(maxSetIds = v)))
    case "--per-ingredient" :: n :: rest =>
      number(n, 0).flatMap(v => parse(rest, options.copy(perIngredient = v)))
    case "--requests-per-second" :: n :: rest =>
      number(n, 1).flatMap(v => parse(rest, options.copy(requestsPerSecond = v)))
    case other :: _ => Left(s"unknown or incomplete option: $other")

  private def number(s: String, least: Int): Either[String, Int] =
    s.toIntOption.filter(_ >= least).toRight(s"not a number from $least up: $s")

  def main(args: Array[String]): Unit =
    val started = System.nanoTime
    val result = parse(args.toList, Options(defaultDataDir)).flatMap { o =>
      run(Http(o.requestsPerSecond), o.dataDir, o, println(_))
    }
    val ok = result match
      case Right(summary) =>
        println(summary.report)
        println(s"seconds: ${(System.nanoTime - started) / 1_000_000_000L}")
        summary.failed.isEmpty
      case Left(message) =>
        Console.err.println(message)
        false
    if !ok then sys.exit(1)
