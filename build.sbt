// The library is built on the Scala LTS. User projects, and so the test fixtures, may use Scala Next.
val scala3Version    = "3.9.0"
val scalaNextVersion = "3.10.1"

val hikariVersion         = "7.1.0"
val javaTimeVersion       = "2.7.0"
val jsoniterVersion       = "2.45.0"
val magnumVersion         = "2.0.0"
val munitVersion          = "1.3.7"
val munitZioVersion       = "0.4.1"
val nativeCryptoVersion   = "0.2.0"
val nativeSqliteVersion   = "0.0.7"
val postgresqlVersion     = "42.7.15"
val purelogicVersion      = "0.4.1"
val secureRandomVersion   = "1.0.0"
val slf4jVersion          = "2.0.20"
val sqliteJdbcVersion     = "3.55.0.0"
val tapirVersion          = "1.14.5"
val testcontainersVersion = "2.0.5"
val zioVersion            = "2.1.28"

scalaVersion := scala3Version
organization := "com.github.ghostdogpr"
homepage     := Some(uri("https://github.com/ghostdogpr/crucible/"))
licenses     := List(License.Apache2)
scmInfo      := Some(ScmInfo(uri("https://github.com/ghostdogpr/crucible/"), "scm:git:git@github.com:ghostdogpr/crucible.git"))
developers   := List(Developer("ghostdogpr", "Pierre Ricadat", "ghostdogpr@gmail.com", uri("https://github.com/ghostdogpr")))

addCommandAlias("fmt", "all scalafmtSbt scalafmt Test/scalafmt")
addCommandAlias("check", "all scalafmtSbtCheck scalafmtCheck Test/scalafmtCheck")

// sbt-ci-release uses these keys, but sbt 2's lintUnused check flags them as unused.
Global / excludeLintKeys += scmInfo

lazy val root = project
  .in(file("."))
  .settings(publish / skip := true)
  .autoAggregate

lazy val core = library(projectMatrix in file("core"), "crucible-core", jvmSettings, javaTime, javaTime)
  .settings(libraryDependencies += "com.github.ghostdogpr" %% "purelogic" % purelogicVersion)

// Scala.js and Scala Native have no `java.time`, whose `Instant` is the time that commands and queries read.
lazy val javaTime = Seq(libraryDependencies += "io.github.cquiroz" %% "scala-java-time" % javaTimeVersion)

lazy val testkit = library(projectMatrix in file("testkit"), "crucible-testkit", runtimeSettings, Nil, Nil).dependsOn(runtime)

// The runtime, in direct style, whose shared sources are compiled with the Background of JS or the one that the JVM and
// Native share. Its macros derive the JSON codecs where the runtime is created, in the application.
lazy val runtime = library(
  projectMatrix in file("runtime"),
  "crucible-runtime",
  runtimeSettings :+ jvmNativeSources,
  // The ids of jobs and dead letters are random UUIDs, which need a SecureRandom on Scala.js and on Scala Native, where it
  // uses OpenSSL.
  Seq(libraryDependencies += ("org.scala-js"                       %% "scalajs-java-securerandom" % secureRandomVersion).cross(CrossVersion.for3Use2_13)),
  Seq(jvmNativeSources, libraryDependencies += "com.github.lolgab" %% "scala-native-crypto"       % nativeCryptoVersion)
)
  .dependsOn(core)
  .settings(
    libraryDependencies ++= Seq(
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-core"   % jsoniterVersion,
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterVersion
    )
  )

lazy val jvmNativeSources = Compile / unmanagedSourceDirectories += (Compile / sourceDirectory).value / "scalajvm-native"

lazy val runtimeJvm = runtime.finder(VirtualAxis.jvm)(scala3Version)

lazy val zio = jvmLibrary(project in file("zio"), "crucible-zio", "dev.zio" %% "zio" % zioVersion).settings(publish / skip := true)

lazy val postgres = jvmLibrary(project in file("postgres"), "crucible-postgres", "com.augustnagro" %% "magnum" % magnumVersion)

lazy val sqlite = (projectMatrix in file("sqlite"))
  .dependsOn(runtime)
  .settings(name := "crucible-sqlite", commonSettings, librarySettings)
  .jvmPlatform(Seq(scala3Version), runtimeSettings :+ (libraryDependencies += "org.xerial" % "sqlite-jdbc" % sqliteJdbcVersion))
  .nativePlatform(
    Seq(scala3Version),
    nativeSettings :+ (libraryDependencies += "com.github.lolgab" %% "scala-native-jdbc-sqlite" % nativeSqliteVersion)
  )

// A module on the runtime that only runs on the JVM.
def jvmLibrary(module: Project, artifact: String, dependency: ModuleID): Project =
  module.dependsOn(runtimeJvm).settings(name := artifact, commonSettings, librarySettings, runtimeSettings, libraryDependencies += dependency)

// A user's application, which runs the models of testkitTests. On the JVM, its tests run them on each store, with Postgres
// in Docker. Native runs those of the SQLite store itself, and a smaller one runs on every platform.
lazy val runtimeTests = userMatrix(
  projectMatrix in file("integration-tests/runtime"),
  platform =>
    _.dependsOn(runtime.finder(platform)(scala3Version), testkitTests.finder(platform)(scalaNextVersion))
      .configure(if (platform == VirtualAxis.js) identity else withSQLite(platform)),
  _.dependsOn(postgres).settings(
    runtimeSettings,
    libraryDependencies ++= Seq(
      "org.postgresql"     % "postgresql"                % postgresqlVersion     % Test,
      "org.testcontainers" % "testcontainers-postgresql" % testcontainersVersion % Test,
      "com.zaxxer"         % "HikariCP"                  % hikariVersion         % Test
    )
  )
)

def withSQLite(platform: VirtualAxis.PlatformAxis): Project => Project =
  _.dependsOn(sqlite.finder(platform)(scala3Version))
    .settings(Test / unmanagedSourceDirectories += (Test / sourceDirectory).value / "scalajvm-native")

// A ZIO application, whose tests cover what depends on ZIO, on the stores of runtimeTests.
lazy val zioTests = project
  .in(file("integration-tests/zio"))
  .dependsOn(zio, runtimeTests.finder(VirtualAxis.jvm)(scalaNextVersion) % "test->test")
  .settings(applicationSettings, libraryDependencies += "com.github.poslegm" %% "munit-zio" % munitZioVersion % Test)

def library(matrix: ProjectMatrix, artifact: String, jvm: Seq[Def.Setting[?]], js: Seq[Def.Setting[?]], native: Seq[Def.Setting[?]]): ProjectMatrix =
  matrix
    .settings(name := artifact, commonSettings, librarySettings)
    .jvmPlatform(Seq(scala3Version), jvm)
    .jsPlatform(Seq(scala3Version), js)
    .nativePlatform(Seq(scala3Version), nativeSettings ++ native)

lazy val testkitTests = userProject(projectMatrix in file("integration-tests/testkit"))

lazy val examples = userProject(projectMatrix in file("examples"))

def userProject(matrix: ProjectMatrix): ProjectMatrix =
  userMatrix(
    matrix,
    platform => _.dependsOn(core.finder(platform)(scala3Version), testkit.finder(platform)(scala3Version) % Test),
    _.settings(jvmSettings)
  ).settings(userSettings)

// A user's project on each platform. The project matrix only matches rows of the same Scala version, so `row` names the rows that
// each one depends on. `jvm` is what only the one of the JVM has.
def userMatrix(matrix: ProjectMatrix, row: VirtualAxis.PlatformAxis => Project => Project, jvm: Project => Project): ProjectMatrix =
  matrix
    .settings(commonSettings, publish / skip := true, libraryDependencies += "org.scalameta" %% "munit" % munitVersion % Test)
    .jvmPlatform(Seq(scalaNextVersion), Nil, row(VirtualAxis.jvm).andThen(jvm).andThen(_.settings(Test / fork := true)))
    .jsPlatform(Seq(scalaNextVersion), Nil, row(VirtualAxis.js))
    .nativePlatform(Seq(scalaNextVersion), Nil, row(VirtualAxis.native).andThen(_.settings(nativeSettings)))

// It wires a runtime, so it isn't in safe mode.
lazy val examplesApp = project
  .in(file("examples-app"))
  .dependsOn(examples.finder(VirtualAxis.jvm)(scalaNextVersion), postgres)
  .settings(
    applicationSettings,
    libraryDependencies ++= Seq(
      "com.softwaremill.sttp.tapir" %% "tapir-jsoniter-scala"    % tapirVersion,
      "com.softwaremill.sttp.tapir" %% "tapir-netty-server-sync" % tapirVersion,
      "com.zaxxer"                   % "HikariCP"                % hikariVersion,
      "org.postgresql"               % "postgresql"              % postgresqlVersion,
      // Tapir and HikariCP log through SLF4J, which prints nothing without a logger.
      "org.slf4j"                    % "slf4j-simple"            % slf4jVersion % Runtime,
      "org.scalameta"               %% "munit"                   % munitVersion % Test
    ),
    run / fork  := true,
    // ReadmeSpec reads README.md, so an incremental `test` wouldn't run it again when the file changes.
    Test / test := Def.uncached((Test / testFull).value)
  )

lazy val compileTests = project
  .in(file("integration-tests/compile"))
  .dependsOn(testkit.finder(VirtualAxis.jvm)(scala3Version))
  .settings(applicationSettings)
  .settings(
    libraryDependencies ++= Seq(
      "org.scala-lang" %% "scala3-compiler" % scalaNextVersion % Test,
      "org.scalameta"  %% "munit"           % munitVersion     % Test
    ),
    // sbt 2 runs forked tests in a worker JVM whose `java.class.path` holds only the worker, so the build passes the
    // classpath to the harness.
    Test / javaOptions += {
      val converter = fileConverter.value
      val classpath = (Test / dependencyClasspath).value.map(a => converter.toPath(a.data))
      s"-Dcrucible.snippets.classpath=${classpath.mkString(java.io.File.pathSeparator)}"
    },
    // The harness compiles snippets against the library without referring to it, so an incremental `test` wouldn't run
    // it again when the library changes.
    Test / test := Def.uncached((Test / testFull).value)
  )

lazy val commonSettings = Def.settings(
  scalacOptions ++= Seq(
    "-deprecation",
    "-Werror",
    "-no-indent",
    "-Wunused:imports,params,privates,implicits,explicits",
    "-Wvalue-discard",
    // Users may compile with it, so the macros must pass its checks.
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

// Scala 3.9 requires JDK 17, so the JVM artifacts target it.
lazy val jvmSettings = Def.settings(
  scalacOptions ++= Seq("-release", "17")
)

// The runtime works in the background on virtual threads, so it requires JDK 21.
lazy val runtimeSettings = Def.settings(
  scalacOptions ++= Seq("-release", "21")
)

// An application of a user on the JVM, which wires a runtime.
lazy val applicationSettings = Def.settings(
  commonSettings,
  runtimeSettings,
  publish / skip := true,
  scalaVersion   := scalaNextVersion,
  Test / fork    := true
)

lazy val nativeSettings = Def.settings(
  bspEnabled := false
)
