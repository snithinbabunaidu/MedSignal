package medsignal.incremental.faers

import java.nio.file.{Files, Path, Paths, StandardCopyOption}

import scala.jdk.CollectionConverters._
import scala.util.Using

import com.typesafe.config.ConfigFactory
import medsignal.clean.casedetail.{CaseDrugStage, CaseIndicationStage, CaseOutcomeStage, CaseReactionStage}
import medsignal.clean.cases.CaseStage
import medsignal.common.{Cadence, Delta, SparkTestSession, Stage, Tables}
import medsignal.identity.DrugXrefStage
import medsignal.raw.faers.FaersRawStage
import medsignal.raw.reference.formulary.FormularyDrug
import medsignal.raw.rxnorm.{RxNormIngredientMap, RxNormName}
import medsignal.signals.counts.EventCountsStage
import medsignal.signals.signal.SignalStage
import org.scalatest.Suite

/** Three small quarters under `C2/raw/faers`, and the two ways of loading them: the full rebuild and the
  * incremental stage. Each way works in its own data folder, so the two can be compared.
  *
  * What the quarters contain: case 109 is re-sent in 2023Q2 as version 2 with another drug list; case 110 is
  * version 2 in 2023Q1 and arrives again as version 1 in 2023Q3; case 108 is on the deleted list of 2023Q2
  * and case 204 on that of 2023Q3; case 203 is sent with the same version in 2023Q2 and 2023Q3; the names
  * GLUCOPHAGE and NEWBRAND X first appear in 2023Q3; 2023Q2 has one malformed DRUG line.
  */
trait IncrementalFixture extends SparkTestSession { self: Suite =>

  import spark.implicits._

  val quarters: Seq[String] = Seq("2023Q1", "2023Q2", "2023Q3")

  private val partitionsKey = "medsignal.casedetail.shufflePartitions"
  private val dataDirKey = "medsignal.dataDir"

  /** Delta rebuilds the state of a table in this many partitions, 50 by default. The tables here are a few
    * rows and these suites make hundreds of commits, so one partition is enough and far quicker.
    */
  private val snapshotPartitionsKey = "spark.databricks.delta.snapshotPartitions"

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    System.setProperty(partitionsKey, "3")
    ConfigFactory.invalidateCaches()
    spark.conf.set(snapshotPartitionsKey, "1")
  }

  override protected def afterAll(): Unit =
    try {
      System.clearProperty(partitionsKey)
      ConfigFactory.invalidateCaches()
      spark.conf.unset(snapshotPartitionsKey)
    } finally super.afterAll()

  /** Runs `body` with a data folder of its own, named `name`, and puts the suite's folder back afterwards. */
  def inDataDir[A](name: String)(body: => A): A = {
    val folder = Files.createDirectories(dataDir.resolve(name))
    System.setProperty(dataDirKey, folder.toString)
    ConfigFactory.invalidateCaches()
    try body
    finally {
      System.setProperty(dataDirKey, dataDir.toString)
      ConfigFactory.invalidateCaches()
    }
  }

  private def copyTree(from: Path, to: Path): Unit =
    Using.resource(Files.walk(from))(_.iterator().asScala.toList).foreach { source =>
      val target = to.resolve(from.relativize(source).toString)
      if (Files.isDirectory(source)) Files.createDirectories(target)
      else Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
    }

  /** Writes the reference tables and the download manifest into the current data folder. */
  def prepare(): Unit = {
    val names = Seq(
      RxNormName("1191", "IN", "aspirin", "RXNORM"),
      RxNormName("6809", "IN", "metformin", "RXNORM"),
      RxNormName("235743", "PIN", "metformin hydrochloride", "RXNORM"),
      RxNormName("151827", "BN", "Glucophage", "RXNORM")
    )
    val ingredientMap = Seq(
      RxNormIngredientMap("1191", "1191", "IN"),
      RxNormIngredientMap("6809", "6809", "IN"),
      RxNormIngredientMap("235743", "6809", "PIN"),
      RxNormIngredientMap("151827", "6809", "BN")
    )
    val formulary = Seq(
      FormularyDrug("1191", "aspirin", "Hospital common", "test"),
      FormularyDrug("6809", "metformin", "Hospital common", "test")
    )
    Delta.overwrite(names.toDS(), Tables.raw("rxnorm_names"))
    Delta.overwrite(ingredientMap.toDS(), Tables.raw("rxnorm_ingredient_map"))
    Delta.overwrite(formulary.toDS(), Tables.raw("formulary"))
    val faers = Files.createDirectories(Paths.get(Tables.raw("faers")))
    Files.copy(
      Paths.get(resource("C2/raw/faers/manifest.tsv")),
      faers.resolve("manifest.tsv"),
      StandardCopyOption.REPLACE_EXISTING
    )
    ()
  }

  /** A quarter's files appear in the download folder. */
  def arrive(quarter: String): Unit =
    copyTree(Paths.get(resource(s"C2/raw/faers/$quarter")), Paths.get(Tables.raw("faers")).resolve(quarter))

  private val fullStages: Seq[() => Stage] = Seq(
    () => new FaersRawStage(),
    () => new CaseStage(),
    () => new DrugXrefStage(),
    () => new CaseDrugStage(),
    () => new CaseReactionStage(),
    () => new CaseOutcomeStage(),
    () => new CaseIndicationStage(),
    () => new EventCountsStage(),
    () => new SignalStage()
  )

  /** The full rebuild of everything on disk, by the stages of I2, S1, S2, S3, G1 and G3, in order. */
  def fullRebuild(): Unit = {
    val ctx = testContext(Cadence.Full)
    fullStages.foreach(stage => stage().run(ctx))
  }

  val comparedTables: Seq[String] = Seq(
    "clean/case",
    "clean/case_drug",
    "clean/case_reaction",
    "clean/case_outcome",
    "clean/case_indication",
    "results/AdverseEventStat",
    "results/Signal"
  )

  /** Every row of the compared tables in the current data folder, as sorted text, so that two folders can be
    * compared row for row, duplicates included.
    */
  def snapshot(): Map[String, Seq[String]] =
    comparedTables.map { table =>
      val path = s"${medsignal.common.Settings.dataDir}/$table"
      val rows =
        if (Delta.exists(path)) spark.read.format("delta").load(path).collect().map(_.toString).sorted.toSeq
        else Seq.empty
      table -> rows
    }.toMap
}
