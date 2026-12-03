package medsignal.common

/** The one place that knows where tables live. Paths follow `Settings.dataDir` on every call. */
object Tables {
  def raw(name: String): String = s"${Settings.dataDir}/raw/$name"
  def clean(name: String): String = s"${Settings.dataDir}/clean/$name"
  def results(name: String): String = s"${Settings.dataDir}/results/$name"
  def ops(name: String): String = s"${Settings.dataDir}/ops/$name"
}
