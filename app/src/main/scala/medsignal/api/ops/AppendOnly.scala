package medsignal.api.ops

import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import medsignal.api.Database

/** The tables that record what people did only grow, and PostgreSQL itself enforces it: a trigger refuses
  * UPDATE, DELETE and TRUNCATE. H2 has no such trigger here, so nothing is installed on H2. The owner of a
  * table and a database superuser can still disable or drop a trigger; this stops mistakes and application
  * bugs, not a person who administers the database.
  */
object AppendOnly:

  val tables: List[String] = List(
    "triage_event",
    "recall_case_event",
    "audit_event",
    "alert_event",
    "alert_evidence",
    "recall_seen",
    "pull_event",
    "pull_task",
    "unit_event",
    "check_event",
    "site_upload",
    "purchase_upload",
    "ai_review_event",
    "signal_file_load"
  )

  val refuseFunction: String =
    """CREATE OR REPLACE FUNCTION medsignal_refuse_change() RETURNS trigger LANGUAGE plpgsql AS $medsignal$
      |BEGIN
      |  RAISE EXCEPTION 'table % only grows: % is refused', TG_TABLE_NAME, TG_OP
      |    USING ERRCODE = 'restrict_violation';
      |END
      |$medsignal$""".stripMargin

  /** One statement-level trigger per table; `OR REPLACE` makes a second start harmless. */
  def trigger(table: String): String =
    s"""CREATE OR REPLACE TRIGGER medsignal_only_grows
       |BEFORE UPDATE OR DELETE OR TRUNCATE ON $table
       |FOR EACH STATEMENT EXECUTE FUNCTION medsignal_refuse_change()""".stripMargin

  /** The statements to run for the tables that exist, in order. */
  def statements(present: List[String]): List[String] =
    if present.isEmpty then Nil else refuseFunction :: present.map(trigger)

  def supported(url: String): Boolean = url.startsWith("jdbc:postgresql:")

  /** Installs the triggers on the tables that exist and gives their names. Nothing on another database. */
  def install(url: String): ConnectionIO[List[String]] =
    if !supported(url) then List.empty[String].pure[ConnectionIO]
    else
      tables
        .filterA(Database.tablesExist(_))
        .flatTap(present => statements(present).traverse_(Fragment.const(_).update.run))

  def summary(url: String, guarded: List[String]): String =
    if !supported(url) then
      "warning: not PostgreSQL, so the database does not enforce that event tables only grow"
    else s"event tables that only grow: ${guarded.mkString(", ")}"
