package medsignal.quality

import scala.jdk.CollectionConverters._
import scala.reflect.api
import scala.reflect.runtime.{universe => ru}
import scala.util.Try

import cats.syntax.all._
import com.typesafe.config.Config
import medsignal.common.Tables
import org.apache.spark.sql.{Encoder, Encoders}
import org.apache.spark.sql.types.StructType

/** What the checks need to know about a table, derived once from its case class. */
trait TableCheck[T] {
  def expectedSchema: StructType
  def keys: Seq[String]
}

object TableCheck {

  /** The schema is the encoder's, so a table's columns are stated once, in its case class. */
  def of[T <: Product: Encoder](keys: Seq[String]): TableCheck[T] = {
    val schema = implicitly[Encoder[T]].schema
    val keyColumns = keys
    new TableCheck[T] {
      val expectedSchema: StructType = schema
      val keys: Seq[String] = keyColumns
    }
  }

  def apply[T](implicit check: TableCheck[T]): TableCheck[T] = check
}

/** One table to check.
  *
  * There are two ways to build one. `TableSpec.of[T]` is the typed way, for a case class the code can import:
  * the schema and the keys come from its `TableCheck` instance. `TableSpec.fromConfig` is the way that needs
  * no import and no central list: the class is named in configuration and looked up when the stage starts, so
  * a table whose task is not merged yet is skipped, not a compile error.
  *
  * @param table
  *   layer and name, for example `clean.case` or `results.Signal`
  * @param expectedSchema
  *   the case class's schema, or the reason it is not known
  */
final case class TableSpec(table: String, keys: Seq[String], expectedSchema: Either[String, StructType])

object TableSpec {

  def of[T](table: String)(implicit check: TableCheck[T]): TableSpec =
    TableSpec(table, check.keys, Right(check.expectedSchema))

  /** Reads the list `tables` of `quality` (the `medsignal.quality` section). Each entry has `table`, and
    * optionally `class` and `keys`. A class that cannot be found is not an error here: its schema is unknown
    * and the schema check is skipped.
    */
  def fromConfig(quality: Config): Either[String, Seq[TableSpec]] =
    for {
      entries <- attempt(
        if (quality.hasPath("tables")) quality.getConfigList("tables").asScala.toList else Nil
      )
      specs <- entries.zipWithIndex.traverse { case (entry, index) =>
        fromEntry(entry).leftMap(problem => s"tables[$index]: $problem")
      }
      repeated = specs
        .groupBy(_.table)
        .collect { case (table, group) if group.size > 1 => table }
        .toSeq
        .sorted
      _ <- Either.cond(repeated.isEmpty, (), s"tables: listed more than once: ${repeated.mkString(", ")}")
    } yield specs

  private def fromEntry(entry: Config): Either[String, TableSpec] =
    for {
      table <- attempt(entry.getString("table"))
      _ <- path(table)
      keys <- attempt(if (entry.hasPath("keys")) entry.getStringList("keys").asScala.toList else Nil)
      className <- attempt(if (entry.hasPath("class")) Some(entry.getString("class")) else None)
    } yield TableSpec(
      table,
      keys,
      className.toRight("no class is configured for this table").flatMap(schemaOf)
    )

  /** Where a table such as `clean.case` lives, through `Tables`. */
  def path(table: String): Either[String, String] =
    table.split("\\.", 2) match {
      case Array("raw", name) if name.nonEmpty     => Right(Tables.raw(name))
      case Array("clean", name) if name.nonEmpty   => Right(Tables.clean(name))
      case Array("results", name) if name.nonEmpty => Right(Tables.results(name))
      case Array("ops", name) if name.nonEmpty     => Right(Tables.ops(name))
      case _ => Left(s"table '$table' must be raw.<name>, clean.<name>, results.<name> or ops.<name>")
    }

  /** The schema of a top-level case class known only by name.
    *
    * Spark's public `Encoders.product` needs a `TypeTag`, which the compiler normally supplies. Here the tag
    * is built from the class name with Scala reflection, and Spark resolves it in its own mirror.
    */
  def schemaOf(className: String): Either[String, StructType] =
    for {
      _ <- Try(Class.forName(className, false, classLoader)).toEither
        .leftMap(_ => s"class $className is not on the classpath")
      schema <- Try(Encoders.product[Product](productTag(className)).schema).toEither
        .leftMap(e => s"class $className has no table schema (${describe(e)})")
    } yield schema

  private def productTag(className: String): ru.TypeTag[Product] =
    ru.TypeTag[Product](
      ru.runtimeMirror(classLoader),
      new api.TypeCreator {
        def apply[U <: api.Universe with Singleton](mirror: api.Mirror[U]): U#Type =
          mirror.staticClass(className).toType
      }
    )

  private def classLoader: ClassLoader =
    Option(Thread.currentThread().getContextClassLoader).getOrElse(getClass.getClassLoader)

  private def attempt[A](read: => A): Either[String, A] = Try(read).toEither.leftMap(describe)

  private def describe(e: Throwable): String = Option(e.getMessage).getOrElse(e.getClass.getName)
}
