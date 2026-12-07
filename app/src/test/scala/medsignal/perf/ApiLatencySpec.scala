package medsignal.perf

import scala.util.Random

import io.circe.parser.parse
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** A5: request latency against a running app. Cancelled unless `MEDSIGNAL_PERF_URL` is set, so it never runs
  * in CI. Run by hand:
  * {{{MEDSIGNAL_PERF_URL=http://localhost:8080 sbt "app/testOnly medsignal.perf.ApiLatencySpec"}}}
  */
class ApiLatencySpec extends AnyFlatSpec with should.Matchers:

  private val base = sys.env.get("MEDSIGNAL_PERF_URL").map(_.stripSuffix("/"))
  private val perType = sys.env.get("MEDSIGNAL_PERF_REQUESTS").flatMap(_.toIntOption).getOrElse(200)
  private val concurrency = sys.env.get("MEDSIGNAL_PERF_CONCURRENCY").flatMap(_.toIntOption).getOrElse(8)
  private val Warmup = 20

  private def enc(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")

  /** Request types: a label and the paths it cycles through. Each page's requests are in A5's brief. */
  private def requestTypes(url: String): Vector[(String, Vector[String])] =
    val json = parse(LoadRunner.body(LoadRunner.client(), url, "/api/signals?limit=1000")).toOption.get
    val rows = json.asArray.get
    val classes = rows.flatMap(_.hcursor.downField("drugClass").as[String].toOption).distinct.sorted
    val rxcuis =
      rows.flatMap(_.hcursor.downField("signal").downField("rxcui").as[String].toOption).distinct.sorted
    Vector(
      "GET /index.html" -> Vector("/index.html"),
      "GET /signals.html" -> Vector("/signals.html"),
      "GET /drug.html" -> Vector("/drug.html"),
      "GET /recalls.html" -> Vector("/recalls.html"),
      "GET /health.html" -> Vector("/health.html"),
      "GET /api/changes" -> Vector("/api/changes"),
      "GET /api/health" -> Vector("/api/health"),
      "GET /api/recalls?status=open" -> Vector("/api/recalls?status=open"),
      "GET /api/signals?labeled=unlabeled&status=open" -> Vector(
        "/api/signals?labeled=unlabeled&status=open"
      ),
      "GET /api/signals?limit=1000" -> Vector("/api/signals?limit=1000"),
      "GET /api/signals?class=<class>" -> classes.map(c => s"/api/signals?class=${enc(c)}"),
      "GET /api/drugs/<rxcui>" -> rxcuis.map(r => s"/api/drugs/${enc(r)}")
    ).filter(_._2.nonEmpty)

  /** `n` requests of each type, cycling through its paths so every path is hit when `n` allows. */
  private def plan(types: Vector[(String, Vector[String])], n: Int): Vector[(String, String)] =
    types.flatMap((label, paths) =>
      Vector.tabulate(math.max(n, if n > 0 then paths.size else 0))(i => label -> paths(i % paths.size))
    )

  private def row(label: String, ts: Vector[Timing]): String =
    val ms = ts.map(_.millis).sorted
    def p(q: Double) = Percentiles.percentile(ms, q).fold("-")(_.toString)
    f"| $label | ${ts.size} | ${ts.count(_.status != 200)} | ${p(50)} | ${p(95)} | ${p(99)} | ${p(100)} |"

  private def table(title: String, labels: Vector[String], ts: Vector[Timing]): String =
    val byLabel = ts.groupBy(_.label)
    val lines = labels.filter(byLabel.contains).map(l => row(s"`$l`", byLabel(l))) :+ row("**All**", ts)
    val share = Percentiles.shareUnder(ts.map(_.millis), 1000)
    (s"### $title" +: "" +: "| Request | Count | Errors | p50 ms | p95 ms | p99 ms | Max ms |" +:
      "|---|---:|---:|---:|---:|---:|---:|" +: lines :+ "" :+
      f"Under 1000 ms: ${share * 100}%.2f%% of ${ts.size} requests.").mkString("\n")

  behavior of "API latency"

  it should "report percentiles for every request type" in {
    assume(base.isDefined, "MEDSIGNAL_PERF_URL is not set")
    val url = base.get
    val types = requestTypes(url)
    val labels = types.map(_._1)

    LoadRunner.run(url, plan(types, Warmup), concurrency)
    val sequential = LoadRunner.run(url, plan(types, perType), 1)
    val concurrent = LoadRunner.run(url, new Random(42).shuffle(plan(types, perType)), concurrency)

    println(table("Sequential", labels, sequential))
    println()
    println(table(s"Concurrent ($concurrency threads)", labels, concurrent))
    val all = sequential ++ concurrent
    println(
      f"%nAll passes: ${Percentiles.shareUnder(all.map(_.millis), 1000) * 100}%.2f%% of ${all.size} requests under 1000 ms"
    )

    val errors = all.filter(_.status != 200)
    errors.distinctBy(e => (e.path, e.status)).foreach(e => println(s"error ${e.status} ${e.path}"))
    all should not be empty
    errors shouldBe empty
  }
