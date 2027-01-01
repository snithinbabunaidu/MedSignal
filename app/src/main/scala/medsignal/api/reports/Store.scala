package medsignal.api.reports

import java.sql.{Date, Timestamp}
import java.time.{Instant, LocalDate, ZoneOffset}

import scala.util.Try

import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.Database

/** Reads what the reports need. Reports write nothing. Tables of other parts may be missing; those whose
  * columns are not fixed by a contract are read by the columns they turn out to have.
  */
object Store:

  /** TIMESTAMP columns hold UTC wall time. */
  private def instant(t: Timestamp): Instant = t.toLocalDateTime.toInstant(ZoneOffset.UTC)

  private def whenTables[A](names: String*)(query: ConnectionIO[List[A]]): ConnectionIO[List[A]] =
    Database.tablesExist(names*).flatMap(ok => if ok then query else List.empty[A].pure[ConnectionIO])

  private val columns: ConnectionIO[Map[String, Set[String]]] =
    sql"SELECT LOWER(table_name), LOWER(column_name) FROM information_schema.columns"
      .query[(String, String)]
      .to[List]
      .map(_.groupMap(_._1)(_._2).view.mapValues(_.toSet).toMap)

  private def columnsOf(table: String): ConnectionIO[Set[String]] =
    columns.map(_.getOrElse(table, Set.empty[String]))

  /** Reads every row of `table` as text: one value for each wanted thing, from the first of its candidate
    * column names that exists. The names come from the lists here, never from a request.
    */
  private def loose(
      table: String,
      found: Set[String],
      wanted: List[List[String]]
  ): ConnectionIO[List[Vector[Option[String]]]] =
    val select = wanted
      .map(_.find(found).fold("CAST(NULL AS VARCHAR)")(c => s"CAST($c AS VARCHAR)"))
      .mkString(", ")
    FC.raw { connection =>
      val statement = connection.createStatement()
      try
        val rows = statement.executeQuery(s"SELECT $select FROM $table")
        Iterator
          .continually(rows.next())
          .takeWhile(identity)
          .map(_ => wanted.indices.map(i => Option(rows.getString(i + 1)).filter(_.trim.nonEmpty)).toVector)
          .toList
      finally statement.close()
    }

  private val WholeRecallNumber = "[A-Z]-\\d{1,5}-\\d{4}"

  /** A recall's own alerts, and the grouped (`backlog`) alerts with the recalls still in them. An alert names
    * its recall in `recall_number` (else in `object_key`). Alerts about no recall, such as an early notice,
    * are left out.
    */
  private val alerts: ConnectionIO[(List[AlertRow], List[Group])] =
    Database.tablesExist("alert").flatMap {
      case false => (List.empty[AlertRow], List.empty[Group]).pure[ConnectionIO]
      case true  =>
        columnsOf("alert").flatMap { found =>
          val recall =
            if found("recall_number") then fr"COALESCE(recall_number, object_key)" else fr"object_key"
          val kind = if found("kind") then fr"kind" else fr"'recall'"
          val rows = (fr"SELECT alert_id," ++ kind ++ fr"," ++ recall ++
            fr", title, raised_at, due_at FROM alert")
            .query[(String, String, String, Option[String], Timestamp, Option[Timestamp])]
            .to[List]
          val covered = whenTables("alert_recall")(
            sql"SELECT alert_id, recall_number FROM alert_recall".query[(String, String)].to[List]
          )
          // a recall that turned to no match is no longer one that could not be told
          val cleared = whenTables("alert_cleared")(
            sql"SELECT alert_id, recall_number FROM alert_cleared".query[(String, String)].to[List]
          )
          (rows, covered, cleared).mapN { (all, extra, gone) =>
            val more = extra.diff(gone).groupMap(_._1)(_._2)
            val (backlog, single) = all.partition(_._2 == "backlog")
            val own = single.flatMap { (id, _, key, title, raised, due) =>
              Option(key)
                .filter(_.matches(WholeRecallNumber))
                .map(n => AlertRow(id, n, title, instant(raised), due.map(instant)))
            }
            val groups = backlog.map { (id, _, _, _, raised, due) =>
              Group(id, more.getOrElse(id, Nil).distinct.sorted, instant(raised), due.map(instant))
            }
            (own, groups.filter(_.recallNumbers.nonEmpty))
          }
        }
    }

  /** True once any purchase is stored: without one, "none match" would say nothing. */
  val purchasesLoaded: ConnectionIO[Boolean] =
    Database.tablesExist("purchase").flatMap {
      case false => false.pure[ConnectionIO]
      case true  => sql"SELECT COUNT(*) FROM purchase".query[Long].unique.map(_ > 0)
    }

  private val alertSteps: ConnectionIO[List[AlertStep]] =
    whenTables("alert", "alert_event")(
      sql"SELECT alert_id, step, user_name, note, recorded_at FROM alert_event ORDER BY event_no"
        .query[(String, String, Option[String], Option[String], Timestamp)]
        .map((id, step, user, note, at) => AlertStep(id, step, user.getOrElse(""), note, instant(at)))
        .to[List]
    )

  private val cases: ConnectionIO[List[CaseRow]] =
    whenTables("recall_case_event")(
      sql"""SELECT recall_number, step, assessment, note, user_name, recorded_at
            FROM recall_case_event ORDER BY event_no"""
        .query[(String, String, Option[String], Option[String], String, Timestamp)]
        .map((n, step, a, note, user, at) => CaseRow(n, step, a, note, user, instant(at)))
        .to[List]
    )

  private val pulls: ConnectionIO[List[PullRow]] =
    whenTables("pull_task")(
      sql"SELECT task_id, recall_number, unit_name, asked_by, asked_at, due_at FROM pull_task"
        .query[(String, String, Option[String], Option[String], Timestamp, Option[Timestamp])]
        .map((id, n, unit, by, asked, due) =>
          PullRow(id, n, unit.getOrElse("Unit not named"), by.getOrElse(""), instant(asked), due.map(instant))
        )
        .to[List]
    )

  private val pullSteps: ConnectionIO[List[PullStep]] =
    whenTables("pull_task", "pull_event")(
      sql"SELECT task_id, step, quantity, note, user_name, recorded_at FROM pull_event ORDER BY event_no"
        .query[(String, String, Option[Int], Option[String], Option[String], Timestamp)]
        .map((id, step, q, note, user, at) => PullStep(id, step, q, note, user.getOrElse(""), instant(at)))
        .to[List]
    )

  private val CheckRecalls = List("recall_number", "recall_numbers", "recalls", "recall_list")
  private val CheckTimes = List("checked_at", "recorded_at", "created_at", "scanned_at")

  /** Timestamps as the database writes them as text. */
  def parseTime(text: String): Option[Instant] =
    Try(Timestamp.valueOf(text.take(26).replace('T', ' '))).toOption.map(instant)

  private val RecallNumber = "D-\\d{1,5}-\\d{4}|[A-Z]-\\d+(?:-\\d+)?".r

  /** Checks that hit a recall. None when this installation keeps no checks that can be read. */
  private val checks: ConnectionIO[Option[List[CheckRow]]] =
    columnsOf("check_event").flatMap { found =>
      if !CheckRecalls.exists(found) || !CheckTimes.exists(found) then
        Option.empty[List[CheckRow]].pure[ConnectionIO]
      else
        loose(
          "check_event",
          found,
          List(
            CheckRecalls,
            CheckTimes,
            List("answer"),
            List("user_name", "checked_by"),
            List("code", "barcode", "input"),
            List("lot"),
            List("ndc"),
            List("name")
          )
        ).map { rows =>
          Some(rows.flatMap { r =>
            val at = r(1).flatMap(parseTime)
            val numbers = r(0).toList.flatMap(RecallNumber.findAllIn(_).toList).distinct
            val item = r(4).orElse(r(6)).orElse(r(7))
            val what = List(item, r(5).map(l => s"lot $l")).flatten.mkString(", ")
            at.toList.flatMap(t =>
              numbers.map(n => CheckRow(n, Some(what).filter(_.nonEmpty), r(2), r(3), t))
            )
          })
        }
    }

  /** Everything recorded, and whether package checks are kept. */
  val log: ConnectionIO[(Log, Boolean)] =
    (alerts, alertSteps, cases, pulls, pullSteps, checks).mapN { (a, as, c, p, ps, ch) =>
      (Log(a._1, as, c, p, ps, ch.getOrElse(Nil), a._2), ch.isDefined)
    }

  private def day(text: Option[String]): Option[LocalDate] =
    text.flatMap(t => Try(LocalDate.parse(t.take(10))).toOption)

  private type NoticeRow =
    (
        String,
        String,
        String,
        Option[String],
        Option[String],
        Option[String],
        Option[String],
        Date,
        Option[String],
        Boolean,
        Boolean
    )

  /** The published notice of each of `numbers` that has one. */
  def recalls(numbers: List[String]): ConnectionIO[Map[String, RecallInfo]] =
    Database.tablesExist("recall_notice").flatMap {
      case false => Map.empty[String, RecallInfo].pure[ConnectionIO]
      case true  =>
        numbers
          .traverse { number =>
            sql"""SELECT recall_number, classification, status, firm, reason, product_text, code_text,
                  report_date, source_url, all_lots, lot_range FROM recall_notice
                  WHERE recall_number = $number"""
              .query[NoticeRow]
              .option
              .map(_.map { (n, cls, status, firm, reason, product, code, reported, url, all, range) =>
                n -> RecallInfo(
                  n,
                  Some(cls),
                  Some(status),
                  firm,
                  reason,
                  product,
                  code,
                  Some(reported.toLocalDate),
                  sourceUrl = url,
                  allLots = all,
                  lotRange = range
                )
              })
          }
          .map(_.flatten.toMap)
    }

  /** One recall with the codes read from it and, where the `recall` table holds them, the FDA's other dates.
    */
  def recall(number: String): ConnectionIO[Option[RecallInfo]] =
    recalls(List(number)).flatMap(_.get(number) match
      case None       => Option.empty[RecallInfo].pure[ConnectionIO]
      case Some(info) =>
        val codes = whenTables("recall_code")(
          sql"SELECT kind, code FROM recall_code WHERE recall_number = $number ORDER BY code"
            .query[(String, String)]
            .to[List]
        )
        val dates = columnsOf("recall").flatMap { found =>
          if !found("recall_number") then (Option.empty[String], Option.empty[String]).pure[ConnectionIO]
          else
            sql"""SELECT CAST(initiation_date AS VARCHAR), CAST(termination_date AS VARCHAR) FROM recall
                  WHERE recall_number = $number"""
              .query[(Option[String], Option[String])]
              .option
              .map(_.getOrElse((None, None)))
        }
        (codes, dates).mapN { (read, own) =>
          Some(
            info.copy(
              initiationDate = day(own._1),
              terminationDate = day(own._2),
              ndcs = read.collect { case (kind, code) if kind.startsWith("ndc") => code }.distinct,
              lots = read.collect { case ("lot", code) => code }.distinct
            )
          )
        })

  /** The shortage table by whatever columns it has; None when there is none that names a drug. */
  val shortages: ConnectionIO[Option[List[ShortageRow]]] =
    columnsOf("shortage").flatMap { found =>
      val names = List("generic_name", "generic", "drug_name", "name", "proper_name", "product_name")
      val ndcs = List("ndc9", "ndc11", "package_ndc", "ndc", "product_ndc")
      if !names.exists(found) && !ndcs.exists(found) then Option.empty[List[ShortageRow]].pure[ConnectionIO]
      else
        loose(
          "shortage",
          found,
          List(
            names,
            ndcs,
            List("rxcui"),
            List("status"),
            List("company", "company_name", "firm"),
            List("availability"),
            List("update_date", "updated_date", "updated_at", "last_updated", "updated"),
            List("is_current")
          )
        ).map { rows =>
          // a row the shortage list no longer holds is kept by its table and is not current
          val held = rows.filterNot(_(7).exists(_.toLowerCase.startsWith("f")))
          Some(held.map(r => ShortageRow(r(0), r(1), r(2), r(3), r(4), r(5), r(6).map(_.take(10)))))
        }
    }

  /** Name, NDC and rxcui of each formulary line. */
  val formulary: ConnectionIO[List[(Option[String], Option[String], Option[String])]] =
    whenTables("site_formulary")(
      sql"SELECT name, ndc, rxcui FROM site_formulary ORDER BY line_no"
        .query[(Option[String], Option[String], Option[String])]
        .to[List]
    )

  private val Listed = 15

  private val drugNames: ConnectionIO[Map[String, String]] =
    whenTables("drug")(sql"SELECT rxcui, name FROM drug".query[(String, String)].to[List]).map(_.toMap)

  private val hasChanges: ConnectionIO[Boolean] =
    Database.tablesExist("change_event").flatMap {
      case false => false.pure[ConnectionIO]
      case true  => sql"SELECT COUNT(*) FROM change_event".query[Long].unique.map(_ > 0)
    }

  private def changes(kind: String, from: LocalDate, until: LocalDate) =
    sql"""SELECT run_date, object_key, rxcui, before_value, after_value FROM change_event
          WHERE kind = $kind AND run_date >= ${Date.valueOf(from)} AND run_date < ${Date.valueOf(until)}
          ORDER BY run_date DESC, object_key"""
      .query[(Date, String, Option[String], Option[String], Option[String])]
      .to[List]

  /** Label versions that changed in `[from, until)`; None when no change is published at all. */
  def labels(from: LocalDate, until: LocalDate): ConnectionIO[Option[LabelSection]] =
    hasChanges.flatMap {
      case false => Option.empty[LabelSection].pure[ConnectionIO]
      case true  =>
        (changes("label_updated", from, until), drugNames).mapN { (rows, names) =>
          Some(
            LabelSection(
              rows.size,
              rows.take(Listed).map { (date, _, rxcui, before, after) =>
                LabelChange(
                  date.toLocalDate.toString,
                  rxcui.map(r => names.getOrElse(r, s"RxCUI $r")),
                  before,
                  after
                )
              }
            )
          )
        }
    }

  /** Signals first seen in `[from, until)`, the highest score first; None without published signals. */
  def signals(from: LocalDate, until: LocalDate): ConnectionIO[Option[SignalSection]] =
    (hasChanges, Database.tablesExist("signal")).tupled.flatMap {
      case (true, true) =>
        sql"SELECT COUNT(*) FROM signal".query[Long].unique.flatMap {
          case 0L => Option.empty[SignalSection].pure[ConnectionIO]
          case _  =>
            (changes("new_signal", from, until), drugNames).mapN((rows, names) => (rows, names)).flatMap {
              (rows, names) =>
                // the key is `rxcui|term`; after_value is the score when first seen
                val top = rows.sortBy(r => -r._5.flatMap(_.toDoubleOption).getOrElse(0.0)).take(5)
                top
                  .traverse { (date, key, _, _, _) =>
                    val (rxcui, term) = key.span(_ != '|')
                    val reaction = term.drop(1)
                    sql"SELECT a FROM signal WHERE rxcui = $rxcui AND term = $reaction"
                      .query[Long]
                      .option
                      .map(a =>
                        NewSignal(
                          date.toLocalDate.toString,
                          names.getOrElse(rxcui, s"RxCUI $rxcui"),
                          reaction,
                          a
                        )
                      )
                  }
                  .map(items => Some(SignalSection(rows.size, items, "Reports are not proof of cause.")))
            }
        }
      case _ => Option.empty[SignalSection].pure[ConnectionIO]
    }
