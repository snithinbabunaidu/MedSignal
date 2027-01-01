// MedSignal: three independent modules. They exchange files and database tables only,
// so there is no dependsOn between them. Versions are recorded in docs/results/F1.md.

ThisBuild / organization := "medsignal"
ThisBuild / version := "1.0.0"

// ---- Scala versions
val scala213 = "2.13.18" // TableParser 1.7.2 is built with 2.13.18; Spark 4.0.5 with 2.13.16
val scala3 = "3.9.0" // XmlDoc 1.2.2 is built with 3.9.0

// ---- pipeline (Scala 2.13)
val sparkV = "4.0.5"
val deltaV = "4.0.1"
val tableParserV = "1.7.2"
val graphFramesV = "0.10.1" // newest release built against Spark 4.0
val catsV = "2.8.0" // must equal the cats-kernel that Spark MLlib brings in (Breeze, Spire, Algebra 2.8.0)
val disciplineScalatestV = "2.2.0"
val scalacheck116V = "3.2.14.0"

// ---- labels and app (Scala 3)
val xmlDocV = "1.2.2"
val circeV = "0.14.17"
val http4sV = "0.23.39"
val doobieV = "1.0.0-RC12"
val logbackV = "1.5.38"
val scalacheck119V = "3.2.20.0"

// ---- shared
val configV = "1.4.10"
val h2V = "2.5.252"
val postgresV = "42.7.15"
val scalatestV = "3.2.20"

lazy val commonSettings = Seq(
  javacOptions ++= Seq("--release", "21"),
  scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked"),
  Test / fork := true,
  Test / parallelExecution := false,
  // sbt run and runMain start in the repository root, so the relative data folder is <root>/data
  run / fork := true,
  run / baseDirectory := (LocalRootProject / baseDirectory).value,
  coverageFailOnMinimum := false,
  coverageExcludedPackages := "medsignal\\.spike\\..*",
  assembly / test := {}
)

// The options Spark itself passes to its JVMs on JDK 17 and later
// (JavaModuleOptions in the Spark 4.0.5 source), plus heap for local runs.
val sparkJavaOptions = Seq(
  "-XX:+IgnoreUnrecognizedVMOptions",
  "--add-modules=jdk.incubator.vector",
  "--add-opens=java.base/java.lang=ALL-UNNAMED",
  "--add-opens=java.base/java.lang.invoke=ALL-UNNAMED",
  "--add-opens=java.base/java.lang.reflect=ALL-UNNAMED",
  "--add-opens=java.base/java.io=ALL-UNNAMED",
  "--add-opens=java.base/java.net=ALL-UNNAMED",
  "--add-opens=java.base/java.nio=ALL-UNNAMED",
  "--add-opens=java.base/java.util=ALL-UNNAMED",
  "--add-opens=java.base/java.util.concurrent=ALL-UNNAMED",
  "--add-opens=java.base/java.util.concurrent.atomic=ALL-UNNAMED",
  "--add-opens=java.base/jdk.internal.ref=ALL-UNNAMED",
  "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
  "--add-opens=java.base/sun.nio.cs=ALL-UNNAMED",
  "--add-opens=java.base/sun.security.action=ALL-UNNAMED",
  "--add-opens=java.base/sun.util.calendar=ALL-UNNAMED",
  "--add-opens=java.security.jgss/sun.security.krb5=ALL-UNNAMED",
  "-Djdk.reflect.useDirectMethodHandle=false",
  "-Dio.netty.tryReflectionSetAccessible=true",
  "-Xmx4g"
)

// Signatures and manifests are dropped, service files and reference.conf are joined,
// anything else that appears twice keeps the first copy.
val jarMergeStrategy: String => sbtassembly.MergeStrategy = {
  case PathList("META-INF", "services", _*) => MergeStrategy.filterDistinctLines
  case "reference.conf"                     => MergeStrategy.concat
  case PathList("META-INF", "MANIFEST.MF")  => MergeStrategy.discard
  case PathList("META-INF", name) if name.endsWith(".SF") || name.endsWith(".DSA") || name.endsWith(".RSA") =>
    MergeStrategy.discard
  case path if path.endsWith("module-info.class") => MergeStrategy.discard
  case _                                          => MergeStrategy.first
}

lazy val root = (project in file("."))
  .aggregate(labels, pipeline, app)
  .settings(
    name := "medsignal",
    publish / skip := true,
    assembly / skip := true
  )

lazy val pipeline = (project in file("pipeline"))
  .settings(commonSettings)
  .settings(
    name := "medsignal-pipeline",
    scalaVersion := scala213,
    libraryDependencies ++= Seq(
      "org.apache.spark" %% "spark-sql" % sparkV % Provided,
      "org.apache.spark" %% "spark-mllib" % sparkV % Provided,
      "io.delta" %% "delta-spark" % deltaV,
      "com.phasmidsoftware" %% "tableparser-core" % tableParserV,
      "com.phasmidsoftware" %% "tableparser-spark" % tableParserV,
      "io.graphframes" %% "graphframes-spark4" % graphFramesV,
      "org.typelevel" %% "cats-core" % catsV,
      "com.typesafe" % "config" % configV,
      "com.h2database" % "h2" % h2V,
      "org.postgresql" % "postgresql" % postgresV,
      "com.anthropic" % "anthropic-java" % "3.27.0",
      "org.scalatest" %% "scalatest" % scalatestV % Test,
      "org.scalatestplus" %% "scalacheck-1-16" % scalacheck116V % Test,
      "org.typelevel" %% "cats-laws" % catsV % Test,
      "org.typelevel" %% "discipline-scalatest" % disciplineScalatestV % Test
    ),
    // sbt run and runMain see the Provided Spark jars
    Compile / run := Defaults
      .runTask(Compile / fullClasspath, Compile / run / mainClass, Compile / run / runner)
      .evaluated,
    Compile / runMain := Defaults.runMainTask(Compile / fullClasspath, Compile / run / runner).evaluated,
    run / fork := true,
    Test / javaOptions ++= sparkJavaOptions,
    run / javaOptions ++= sparkJavaOptions,
    // Spark and the Scala library come from the Spark installation, not from the jar
    assembly / assemblyOption ~= { _.withIncludeScala(false) },
    assembly / assemblyMergeStrategy := jarMergeStrategy
  )

lazy val labels = (project in file("labels"))
  .settings(commonSettings)
  .settings(
    name := "medsignal-labels",
    scalaVersion := scala3,
    libraryDependencies ++= Seq(
      "com.phasmidsoftware" %% "xmldoc-core" % xmlDocV,
      "com.phasmidsoftware" %% "xmldoc-json" % xmlDocV,
      "io.circe" %% "circe-core" % circeV,
      "io.circe" %% "circe-generic" % circeV,
      "io.circe" %% "circe-parser" % circeV,
      "com.typesafe" % "config" % configV,
      "org.scalatest" %% "scalatest" % scalatestV % Test,
      "org.scalatestplus" %% "scalacheck-1-19" % scalacheck119V % Test
    ),
    assembly / assemblyMergeStrategy := jarMergeStrategy
  )

lazy val app = (project in file("app"))
  .settings(commonSettings)
  .settings(
    name := "medsignal-app",
    scalaVersion := scala3,
    libraryDependencies ++= Seq(
      "org.http4s" %% "http4s-ember-server" % http4sV,
      "org.http4s" %% "http4s-dsl" % http4sV,
      "org.http4s" %% "http4s-circe" % http4sV,
      "io.circe" %% "circe-core" % circeV,
      "io.circe" %% "circe-generic" % circeV,
      "io.circe" %% "circe-parser" % circeV,
      "org.tpolecat" %% "doobie-core" % doobieV,
      "org.tpolecat" %% "doobie-hikari" % doobieV,
      "com.h2database" % "h2" % h2V,
      "org.postgresql" % "postgresql" % postgresV,
      "com.typesafe" % "config" % configV,
      "ch.qos.logback" % "logback-classic" % logbackV,
      "org.scalatest" %% "scalatest" % scalatestV % Test,
      "org.scalatestplus" %% "scalacheck-1-19" % scalacheck119V % Test
    ),
    assembly / assemblyMergeStrategy := jarMergeStrategy
  )
