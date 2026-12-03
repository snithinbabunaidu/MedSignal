package medsignal.common

import java.io.File
import java.net.{JarURLConnection, URL}

import scala.jdk.CollectionConverters._

import com.typesafe.config.{Config, ConfigFactory}

/** Typed access to configuration.
  *
  * `config` is `application.conf` (and system properties) with every `.conf` file in the classpath folder
  * `conf.d` as fallback. It is rebuilt on every call so that a test can redirect `medsignal.dataDir`. Each
  * task keeps its defaults in its own `conf.d/<task id>.conf`, under its own sub-tree.
  */
object Settings {

  private val ConfDir = "conf.d"

  def config: Config = ConfigFactory.load().withFallback(taskDefaults).resolve()

  /** `medsignal.dataDir`, default `data`. */
  def dataDir: String = string("medsignal.dataDir", "data")

  def referenceDir: String = s"$dataDir/reference"

  def rawDir(source: String): String = s"$dataDir/raw/$source"

  def interchangeDir(name: String): String = s"$dataDir/interchange/$name"

  def string(key: String, default: String): String = lookup(key, default)(_.getString(key))

  def int(key: String, default: Int): Int = lookup(key, default)(_.getInt(key))

  def double(key: String, default: Double): Double = lookup(key, default)(_.getDouble(key))

  private def lookup[A](key: String, default: A)(read: Config => A): A = {
    val current = config
    if (current.hasPath(key)) read(current) else default
  }

  private def taskDefaults: Config =
    confFiles.map(ConfigFactory.parseURL).foldLeft(ConfigFactory.empty())(_ withFallback _)

  /** Every `.conf` file under `conf.d` on the classpath, from folders (sbt, tests) and from jars (assembly).
    */
  private def confFiles: Seq[URL] = {
    val loader = getClass.getClassLoader
    loader
      .getResources(ConfDir)
      .asScala
      .toSeq
      .flatMap { url =>
        url.getProtocol match {
          case "file" =>
            Option(new File(url.toURI).listFiles()).toSeq.flatten
              .filter(f => f.isFile && f.getName.endsWith(".conf"))
              .map(_.toURI.toURL)
          case "jar" =>
            url.openConnection() match {
              case jar: JarURLConnection =>
                jar.getJarFile
                  .entries()
                  .asScala
                  .map(_.getName)
                  .toSeq
                  .filter(name => name.startsWith(s"$ConfDir/") && name.endsWith(".conf"))
                  .flatMap(name => Option(loader.getResource(name)))
              case _ => Seq.empty
            }
          case _ => Seq.empty
        }
      }
      .sortBy(_.toString)
  }
}
