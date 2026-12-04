package medsignal.download

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.Try

final case class FormularyRow(rxcui: String, ingredient: String)

object Formulary:

  /** The committed formulary file. Only its first two columns are used. */
  def read(path: Path): Either[String, Seq[FormularyRow]] =
    Try(Files.readAllLines(path, StandardCharsets.UTF_8).asScala.toSeq).toEither.left
      .map(e => s"cannot read $path: $e")
      .flatMap {
        case header +: rows if header.startsWith("rxcui,ingredient,") =>
          rows.filter(_.trim.nonEmpty).foldLeft[Either[String, Seq[FormularyRow]]](Right(Vector.empty)) {
            (acc, line) => acc.flatMap(done => parse(line).map(done :+ _))
          }
        case _ => Left(s"$path has no rxcui,ingredient header")
      }

  private def parse(line: String): Either[String, FormularyRow] =
    line.split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)", -1).map(_.trim.stripPrefix("\"").stripSuffix("\"")) match
      case Array(rxcui, ingredient, _*) if rxcui.nonEmpty && ingredient.nonEmpty =>
        Right(FormularyRow(rxcui, ingredient))
      case _ => Left(s"bad formulary row: $line")
