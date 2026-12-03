package medsignal

import java.nio.file.Files

import org.apache.spark.sql.SparkSession
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should

/** Proves the pipeline module's build: Spark with Delta runs on this JDK and the libraries resolve. */
class BuildSmokeSpec extends AnyFlatSpec with should.Matchers {

  behavior of "the pipeline build"

  it should "start Spark and round-trip a Delta table" in {
    val spark = SparkSession
      .builder()
      .master("local[2]")
      .appName("build-smoke")
      .config("spark.sql.extensions", "io.delta.sql.DeltaSparkSessionExtension")
      .config("spark.sql.catalog.spark_catalog", "org.apache.spark.sql.delta.catalog.DeltaCatalog")
      .config("spark.sql.warehouse.dir", Files.createTempDirectory("medsignal-warehouse").toString)
      .config("spark.sql.shuffle.partitions", "2")
      .config("spark.ui.enabled", "false")
      .getOrCreate()
    try {
      import spark.implicits._
      val path = Files.createTempDirectory("medsignal-smoke").resolve("numbers").toString
      Seq(1, 2, 3).toDS().write.format("delta").save(path)
      spark.read.format("delta").load(path).count() shouldBe 3L
    } finally spark.stop()
  }

  it should "load TableParser" in {
    Class.forName("com.phasmidsoftware.tableparser.core.table.Table").getPackageName shouldBe
      "com.phasmidsoftware.tableparser.core.table"
    Class.forName("com.phasmidsoftware.tableparser.spark.DatasetParser").getPackageName shouldBe
      "com.phasmidsoftware.tableparser.spark"
  }

  it should "load cats and GraphFrames" in {
    Class.forName("cats.kernel.CommutativeMonoid").getPackageName shouldBe "cats.kernel"
    Class.forName("org.graphframes.GraphFrame").getPackageName shouldBe "org.graphframes"
  }
}
