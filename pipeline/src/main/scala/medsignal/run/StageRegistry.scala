package medsignal.run

import java.io.File
import java.net.{JarURLConnection, URL}

import scala.jdk.CollectionConverters._
import scala.util.Try

import cats.syntax.all._
import com.typesafe.config.{Config, ConfigFactory}
import medsignal.common.Stage

/** A stage as registered by its file `stages/<name>.conf`.
  *
  * @param after
  *   stages that must run first, when they are part of the same run
  * @param always
  *   run even when no upstream stage did any work
  */
final case class Registered(stage: Stage, after: Seq[String], always: Boolean)

/** Finds stages and hooks on the classpath. Each task adds one file for its stage; nobody edits a central
  * list.
  *
  * A stage file is HOCON with the keys `class` (required), `after` (list of stage names, default empty) and
  * `always` (default `false`).
  */
object StageRegistry {

  /** Every stage registered in `folder`, or the first problem found, naming the file. */
  def load(folder: String = "stages"): Either[String, Seq[Registered]] =
    confFiles(folder).traverse(readStage).flatMap(checkUnique)

  /** Every hook registered in `folder`. A missing folder means no hooks. */
  def loadHooks(folder: String = "hooks"): Either[String, Seq[StageHook]] =
    confFiles(folder).traverse { url =>
      for {
        config <- parse(url)
        className <- className(config, url)
        instance <- instantiate(className, url)
        hook <- instance match {
          case hook: StageHook => Right(hook)
          case _               => Left(s"${fileName(url)}: $className is not a StageHook")
        }
      } yield hook
    }

  /** Two files that register the same stage name can only come from two classpath roots. */
  def checkUnique(stages: Seq[Registered]): Either[String, Seq[Registered]] = {
    val repeated =
      stages.groupBy(_.stage.name).collect { case (name, group) if group.size > 1 => name }.toSeq.sorted
    if (repeated.isEmpty) Right(stages)
    else Left(s"more than one stage is registered under: ${repeated.mkString(", ")}")
  }

  private def readStage(url: URL): Either[String, Registered] =
    for {
      config <- parse(url)
      className <- className(config, url)
      instance <- instantiate(className, url)
      stage <- instance match {
        case stage: Stage => Right(stage)
        case _            => Left(s"${fileName(url)}: $className is not a Stage")
      }
      expected = fileName(url).stripSuffix(".conf")
      _ <- Either.cond(
        stage.name == expected,
        (),
        s"${fileName(url)}: the file registers stage '${stage.name}'; it must be named ${stage.name}.conf"
      )
      after <- Try(
        if (config.hasPath("after")) config.getStringList("after").asScala.toSeq else Seq.empty
      ).toEither.left
        .map(e => s"${fileName(url)}: ${e.getMessage}")
      always <- Try(config.hasPath("always") && config.getBoolean("always")).toEither.left
        .map(e => s"${fileName(url)}: ${e.getMessage}")
    } yield Registered(stage, after, always)

  private def parse(url: URL): Either[String, Config] =
    Try(ConfigFactory.parseURL(url)).toEither.left.map(e => s"${fileName(url)}: ${e.getMessage}")

  private def className(config: Config, url: URL): Either[String, String] =
    Either.cond(config.hasPath("class"), config, s"${fileName(url)}: missing key 'class'").flatMap { c =>
      Try(c.getString("class")).toEither.left.map(e => s"${fileName(url)}: ${e.getMessage}")
    }

  /** A name ending in `$` is a Scala `object`; anything else is a class with a no-argument constructor. */
  private def instantiate(className: String, url: URL): Either[String, Any] =
    Try {
      val loaded = Class.forName(className)
      if (className.endsWith("$")) loaded.getField("MODULE$").get(loaded)
      else loaded.getDeclaredConstructor().newInstance()
    }.toEither.left.map(e =>
      s"${fileName(url)}: cannot create $className (${e.getClass.getSimpleName}: ${e.getMessage})"
    )

  private def fileName(url: URL): String = url.getPath.split('/').last

  /** Every `.conf` file in `folder` on every classpath root: folders (sbt, tests) and jars (assembly). */
  private def confFiles(folder: String): List[URL] = {
    val loader = getClass.getClassLoader
    loader
      .getResources(folder)
      .asScala
      .toList
      .flatMap { url =>
        url.getProtocol match {
          case "file" =>
            Option(new File(url.toURI).listFiles()).toList.flatten
              .filter(f => f.isFile && f.getName.endsWith(".conf"))
              .map(_.toURI.toURL)
          case "jar" =>
            url.openConnection() match {
              case jar: JarURLConnection =>
                jar.getJarFile
                  .entries()
                  .asScala
                  .map(_.getName)
                  .toList
                  .filter(name =>
                    name.startsWith(s"$folder/") && name
                      .endsWith(".conf") && !name.stripPrefix(s"$folder/").contains("/")
                  )
                  .flatMap(name => Option(loader.getResource(name)))
              case _ => Nil
            }
          case _ => Nil
        }
      }
      .sortBy(fileName)
  }
}
