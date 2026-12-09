package medsignal.publish

import java.net.{JarURLConnection, URL}
import java.nio.file.{Files, Paths}

import scala.jdk.CollectionConverters._
import scala.util.{Try, Using}

import cats.syntax.all._
import com.typesafe.config.ConfigFactory

/** Finds the publishers on the classpath: every `.conf` file under the folder `medsignal/publish`, in any
  * sub-folder, on every classpath root. A file holds one key, `class`.
  */
object PublisherRegistry {

  val Folder: String = "medsignal/publish"

  /** Every publisher registered under `folder`, ordered by table name, or the first problem found. */
  def load(folder: String = Folder): Either[String, Seq[Publisher]] =
    confFiles(folder).traverse(read).flatMap(checkUnique).map(_.sortBy(_.table))

  /** Two publishers of one table would overwrite each other. */
  def checkUnique(publishers: Seq[Publisher]): Either[String, Seq[Publisher]] = {
    val repeated = publishers.groupBy(_.table).collect {
      case (table, group) if group.size > 1 =>
        s"$table (${group.map(_.getClass.getName).sorted.mkString(", ")})"
    }
    if (repeated.isEmpty) Right(publishers)
    else Left(s"more than one publisher is registered for: ${repeated.toSeq.sorted.mkString("; ")}")
  }

  private def read(url: URL): Either[String, Publisher] =
    for {
      config <- Try(ConfigFactory.parseURL(url)).toEither.left.map(e => s"${fileName(url)}: ${e.getMessage}")
      className <- Either
        .cond(config.hasPath("class"), config, s"${fileName(url)}: missing key 'class'")
        .flatMap(c => Try(c.getString("class")).toEither.left.map(e => s"${fileName(url)}: ${e.getMessage}"))
      instance <- Try(Class.forName(className).getDeclaredConstructor().newInstance()).toEither.left.map(e =>
        s"${fileName(url)}: cannot create $className (${e.getClass.getSimpleName}: ${e.getMessage})"
      )
      publisher <- instance match {
        case publisher: Publisher => Right(publisher)
        case _                    => Left(s"${fileName(url)}: $className is not a Publisher")
      }
    } yield publisher

  private def fileName(url: URL): String = url.getPath.split('/').last

  /** Folders (sbt, tests) are walked; in a jar (assembly) the entries below the folder are listed. */
  private def confFiles(folder: String): List[URL] = {
    val loader = getClass.getClassLoader
    loader
      .getResources(folder)
      .asScala
      .toList
      .flatMap { url =>
        url.getProtocol match {
          case "file" =>
            Using.resource(Files.walk(Paths.get(url.toURI))) { paths =>
              paths
                .iterator()
                .asScala
                .filter(p => Files.isRegularFile(p) && p.getFileName.toString.endsWith(".conf"))
                .map(_.toUri.toURL)
                .toList
            }
          case "jar" =>
            url.openConnection() match {
              case jar: JarURLConnection =>
                jar.getJarFile
                  .entries()
                  .asScala
                  .map(_.getName)
                  .toList
                  .filter(name => name.startsWith(s"$folder/") && name.endsWith(".conf"))
                  .flatMap(name => Option(loader.getResource(name)))
              case _ => Nil
            }
          case _ => Nil
        }
      }
      .sortBy(_.getPath)
  }
}
