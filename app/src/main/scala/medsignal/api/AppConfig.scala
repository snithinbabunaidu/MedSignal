package medsignal.api

import com.typesafe.config.{Config, ConfigFactory}

/** The app's settings: a Java system property wins, then the environment variable, then the default.
  *
  * @param jobs
  *   whether the app loads recalls and raises alerts by itself (`medsignal.jobs.enabled`); off by default, so
  *   that tests and a plain `sbt app/run` use no network
  */
final case class AppConfig(url: String, user: String, password: String, port: Int, jobs: Boolean = false)

object AppConfig:

  val DefaultUrl: String =
    "jdbc:h2:file:./data/serving/medsignal;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE"

  def load(env: Map[String, String] = sys.env, config: Config = ConfigFactory.load()): AppConfig =
    def setting(key: String, variable: String, default: String): String =
      if config.hasPath(key) then config.getString(key)
      else env.get(variable).filter(_.nonEmpty).getOrElse(default)
    AppConfig(
      setting("medsignal.serving.url", "MEDSIGNAL_SERVING_URL", DefaultUrl),
      setting("medsignal.serving.user", "MEDSIGNAL_SERVING_USER", "sa"),
      setting("medsignal.serving.password", "MEDSIGNAL_SERVING_PASSWORD", ""),
      setting("medsignal.app.port", "MEDSIGNAL_APP_PORT", "8080").toInt,
      setting("medsignal.jobs.enabled", "MEDSIGNAL_JOBS", "false").trim.equalsIgnoreCase("true")
    )
