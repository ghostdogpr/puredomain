// The library is built on the Scala LTS. User projects, and so the test fixtures, may use Scala Next.
val scala3Version    = "3.9.0"
val scalaNextVersion = "3.10.1"

val hikariVersion         = "7.1.0"
val javaTimeVersion       = "2.11.0"
val jsoniterVersion       = "2.45.0"
val magnumVersion         = "2.0.0"
val munitVersion          = "1.3.7"
val munitZioVersion       = "0.4.1"
val oxVersion             = "1.1.3"
val postgresqlVersion     = "42.7.15"
val purelogicVersion      = "0.4.2"
val slf4jVersion          = "2.0.20"
val spannerVersion        = "2.53.0"
val sttpVersion           = "4.2.0"
val tapirVersion          = "1.14.5"
val testcontainersVersion = "2.0.5"
val zioVersion            = "2.1.28"

scalaVersion := scala3Version
organization := "com.github.ghostdogpr"
homepage     := Some(uri("https://github.com/ghostdogpr/puredomain/"))
licenses     := List(License.Apache2)
scmInfo      := Some(ScmInfo(uri("https://github.com/ghostdogpr/puredomain/"), "scm:git:git@github.com:ghostdogpr/puredomain.git"))
developers   := List(Developer("ghostdogpr", "Pierre Ricadat", "ghostdogpr@gmail.com", uri("https://github.com/ghostdogpr")))

addCommandAlias("fmt", "all scalafmtSbt scalafmt Test/scalafmt")
addCommandAlias("check", "all scalafmtSbtCheck scalafmtCheck Test/scalafmtCheck")

// Serialize formatting because all core platforms write the same source files.
Global / concurrentRestrictions += Tags.limit(org.scalafmt.sbt.ConcurrentRestrictionTags.Scalafmt, 1)

// sbt-ci-release uses these keys, but sbt 2's lintUnused check flags them as unused.
Global / excludeLintKeys += scmInfo

lazy val testJvm    = taskKey[Unit]("Run the JVM tests outside the stores job.")
lazy val testStores = taskKey[Unit]("Run the tests that share the runtime fixtures.")

lazy val storeProjects  = inProjects(runtimeTests, zioTests, oxTests)
lazy val otherPlatforms = inProjects(core.js(scala3Version), core.native(scala3Version))

lazy val root = project
  .in(file("."))
  .settings(
    publish / skip := true,
    testJvm        := Def.uncached((Test / test).toTask("").all(ScopeFilter(inAnyProject -- storeProjects -- otherPlatforms)).value: Unit),
    testStores     := Def.uncached((Test / test).toTask("").all(ScopeFilter(storeProjects)).value: Unit)
  )
  .autoAggregate

lazy val core = (projectMatrix in file("core"))
  .settings(
    name                                           := "puredomain-core",
    commonSettings,
    librarySettings,
    libraryDependencies += "com.github.ghostdogpr" %% "purelogic" % purelogicVersion,
    libraryDependencies += "org.scalameta"         %% "munit"     % munitVersion % Test
  )
  .jvmPlatform(Seq(scala3Version), jvmSettings ++ testSettings)
  .jsPlatform(Seq(scala3Version), javaTime)
  .nativePlatform(Seq(scala3Version), javaTime :+ (bspEnabled := false))

// Scala.js and Scala Native need an implementation of java.time.Instant.
lazy val javaTime = Seq(libraryDependencies += "io.github.cquiroz" %% "scala-java-time" % javaTimeVersion)

lazy val coreJvm = core.finder(VirtualAxis.jvm)(scala3Version)

lazy val testkit = library(project in file("testkit"), "puredomain-testkit").dependsOn(runtime)

// Codecs are derived where the runtime is created, so applications need the macros of jsoniter-scala too.
lazy val runtime = library(project in file("runtime"), "puredomain-runtime")
  .dependsOn(coreJvm)
  .settings(
    libraryDependencies ++= Seq(
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-core"   % jsoniterVersion,
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterVersion
    )
  )

lazy val zio = library(project in file("zio"), "puredomain-zio")
  .dependsOn(runtime)
  .settings(libraryDependencies += "dev.zio" %% "zio" % zioVersion)

lazy val jdbc = library(project in file("jdbc"), "puredomain-jdbc")
  .dependsOn(runtime)
  .settings(libraryDependencies += "com.augustnagro" %% "magnum" % magnumVersion)

lazy val postgres = library(project in file("postgres"), "puredomain-postgres")
  .dependsOn(jdbc)
  .settings(libraryDependencies += "org.postgresql" % "postgresql" % postgresqlVersion)

lazy val spanner = library(project in file("spanner"), "puredomain-spanner")
  .dependsOn(jdbc)
  .settings(libraryDependencies += "com.google.cloud" % "google-cloud-spanner-jdbc" % spannerVersion)

def library(module: Project, artifact: String): Project =
  module.settings(name := artifact, commonSettings, librarySettings, runtimeSettings)

lazy val runtimeTests = project
  .in(file("integration-tests/runtime"))
  .dependsOn(runtime, postgres, spanner, testkitTests)
  .settings(
    applicationSettings,
    libraryDependencies ++= Seq(
      "org.testcontainers" % "testcontainers-gcloud"     % testcontainersVersion % Test,
      "org.testcontainers" % "testcontainers-postgresql" % testcontainersVersion % Test,
      "com.zaxxer"         % "HikariCP"                  % hikariVersion         % Test
    )
  )

lazy val zioTests = project
  .in(file("integration-tests/zio"))
  .dependsOn(zio, runtimeTests % "test->test")
  .settings(applicationSettings, libraryDependencies += "com.github.poslegm" %% "munit-zio" % munitZioVersion % Test)

lazy val oxTests = project
  .in(file("integration-tests/ox"))
  .dependsOn(runtimeTests % "test->test")
  .settings(applicationSettings, libraryDependencies += "com.softwaremill.ox" %% "core" % oxVersion % Test)

lazy val testkitTests = userProject(project in file("integration-tests/testkit"))

lazy val shopDomain = userProject(project in file("examples/shop/domain"))

def userProject(user: Project): Project =
  user
    .dependsOn(coreJvm, testkit % Test)
    .settings(
      commonSettings,
      jvmSettings,
      userSettings,
      publish / skip                         := true,
      scalaVersion                           := scalaNextVersion,
      libraryDependencies += "org.scalameta" %% "munit" % munitVersion % Test,
      testSettings
    )

lazy val shopApp = project
  .in(file("examples/shop/app"))
  .dependsOn(shopDomain, postgres)
  .settings(
    applicationSettings,
    libraryDependencies ++= Seq(
      "com.softwaremill.sttp.client4" %% "core"                 % sttpVersion % Test,
      "com.softwaremill.sttp.tapir"   %% "tapir-jsoniter-scala" % tapirVersion,
      "com.zaxxer"                     % "HikariCP"             % hikariVersion,
      // Tapir and HikariCP log through SLF4J, which prints nothing without a logger.
      "org.slf4j"                      % "slf4j-simple"         % slf4jVersion
    ),
    // ReadmeSpec reads examples/shop/README.md, so an incremental `test` wouldn't run it again when the file changes.
    Test / test := Def.uncached((Test / testFull).value)
  )

lazy val shopDirect = server(project in file("examples/shop/app/direct"))
  .settings(libraryDependencies += "com.softwaremill.sttp.tapir" %% "tapir-netty-server-sync" % tapirVersion)

lazy val shopZio = server(project in file("examples/shop/app/zio"))
  .dependsOn(zio)
  .settings(
    libraryDependencies ++= Seq(
      "com.softwaremill.sttp.tapir" %% "tapir-netty-server-zio" % tapirVersion,
      "com.github.poslegm"          %% "munit-zio"              % munitZioVersion % Test
    )
  )

def server(app: Project): Project =
  app
    .dependsOn(shopApp % "compile->compile;test->test")
    .settings(applicationSettings, run / fork := true)

lazy val airportDomain = userProject(project in file("examples/airport/domain"))

lazy val airportApp = project
  .in(file("examples/airport/app"))
  .dependsOn(airportDomain, postgres)
  .settings(
    applicationSettings,
    libraryDependencies ++= Seq(
      "com.softwaremill.sttp.client4" %% "jsoniter"                % sttpVersion,
      "com.softwaremill.sttp.tapir"   %% "tapir-files"             % tapirVersion,
      "com.softwaremill.sttp.tapir"   %% "tapir-jsoniter-scala"    % tapirVersion,
      "com.softwaremill.sttp.tapir"   %% "tapir-netty-server-sync" % tapirVersion,
      "com.zaxxer"                     % "HikariCP"                % hikariVersion,
      "org.slf4j"                      % "slf4j-simple"            % slf4jVersion
    ),
    run / fork  := true,
    Test / test := Def.uncached((Test / testFull).value)
  )

lazy val compileTests = project
  .in(file("integration-tests/compile"))
  .dependsOn(testkit)
  .settings(applicationSettings)
  .settings(
    libraryDependencies += "org.scala-lang" %% "scala3-compiler" % scalaNextVersion % Test,
    // The suites share a single-threaded compiler.
    Test / testForkedParallel               := false,
    Test / javaOptions += "-XX:TieredStopAtLevel=1",
    // sbt 2 runs forked tests in a worker JVM whose `java.class.path` holds only the worker, so the build passes the
    // classpath to the harness.
    Test / javaOptions += {
      val converter = fileConverter.value
      val classpath = (Test / dependencyClasspath).value.map(a => converter.toPath(a.data))
      s"-Dpuredomain.snippets.classpath=${classpath.mkString(java.io.File.pathSeparator)}"
    },
    // The harness compiles snippets against the library without referring to it, so an incremental `test` wouldn't run
    // it again when the library changes.
    Test / test                             := Def.uncached((Test / testFull).value)
  )

lazy val commonSettings = Def.settings(
  scalacOptions ++= Seq(
    "-deprecation",
    "-Werror",
    "-no-indent",
    "-Wunused:imports,params,privates,implicits,explicits",
    "-Wvalue-discard",
    // Check expansions with the same compiler checks available to users.
    "-Xcheck-macros"
  )
)

lazy val librarySettings = Def.settings(
  versionScheme := Some("early-semver"),
  scalacOptions += "-language:experimental.captureChecking"
)

// Test libraries such as munit aren't safe code, so only main code is in safe mode. Test takes Compile's options unless
// it sets its own.
lazy val userSettings = Def.settings(
  Compile / scalacOptions += "-language:experimental.safe",
  Test / scalacOptions -= "-language:experimental.safe"
)

lazy val jvmSettings = Def.settings(
  scalacOptions ++= Seq("-release", "17")
)

// The runtime works in the background on virtual threads, so it requires JDK 21.
lazy val runtimeSettings = Def.settings(
  scalacOptions ++= Seq("-release", "21")
)

lazy val applicationSettings = Def.settings(
  commonSettings,
  runtimeSettings,
  testSettings,
  publish / skip                         := true,
  scalaVersion                           := scalaNextVersion,
  libraryDependencies += "org.scalameta" %% "munit" % munitVersion % Test
)

lazy val testSettings = Def.settings(
  Test / fork := true,
  // Hides the failures that the tests cause.
  Test / javaOptions ++= Seq(
    "-Djava.util.logging.config.file=/dev/null",
    "--enable-native-access=ALL-UNNAMED"
  ),
  Test / javaOptions ++= Def.uncached(Option.when(scala.util.Properties.isJavaAtLeast(23))("--sun-misc-unsafe-memory-access=allow"))
)
