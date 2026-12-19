// The library is built on the Scala LTS. User projects, and so the test fixtures, may use Scala Next.
val scala3Version    = "3.9.0"
val scalaNextVersion = "3.10.1"

val hikariVersion         = "7.1.0"
val jsoniterVersion       = "2.45.0"
val magnumVersion         = "2.0.0"
val munitVersion          = "1.3.7"
val munitZioVersion       = "0.4.1"
val nativeCryptoVersion   = "0.2.0"
val postgresqlVersion     = "42.7.15"
val purelogicVersion      = "0.4.1"
val secureRandomVersion   = "1.0.0"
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
  .aggregate(core.projectRefs *)
  .aggregate(testkit.projectRefs *)
  .aggregate(testkitTests.projectRefs *)
  .aggregate(examples.projectRefs *)
  .aggregate(runtime.projectRefs *)
  .aggregate(runtimeTests.projectRefs *)
  .aggregate(zio, postgres, zioTests)
  .aggregate(compileTests)
  .aggregate(examplesApp)

lazy val core = library(projectMatrix in file("core"), "crucible-core", jvmSettings)
  .settings(libraryDependencies += "com.github.ghostdogpr" %% "purelogic" % purelogicVersion)

lazy val testkit = library(projectMatrix in file("testkit"), "crucible-testkit", runtimeSettings).dependsOn(runtime)

// The runtime, in direct style, whose shared sources are compiled with the Background of JS or the one that the JVM and
// Native share. Its macros derive the JSON codecs where the runtime is created, in the application.
lazy val runtime = (projectMatrix in file("runtime"))
  .dependsOn(core)
  .settings(name := "crucible-runtime", commonSettings, librarySettings)
  .settings(
    libraryDependencies ++= Seq(
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-core"   % jsoniterVersion,
      "com.github.plokhotnyuk.jsoniter-scala" %% "jsoniter-scala-macros" % jsoniterVersion
    )
  )
  .jvmPlatform(Seq(scala3Version), runtimeSettings :+ jvmNativeSources)
  // The ids of jobs and dead letters are random UUIDs, which need a SecureRandom on Scala.js and on Scala Native, where it
  // uses OpenSSL.
  .jsPlatform(
    Seq(scala3Version),
    Seq(libraryDependencies += ("org.scala-js" %% "scalajs-java-securerandom" % secureRandomVersion).cross(CrossVersion.for3Use2_13))
  )
  .nativePlatform(
    Seq(scala3Version),
    nativeSettings ++ Seq(jvmNativeSources, libraryDependencies += "com.github.lolgab" %% "scala-native-crypto" % nativeCryptoVersion)
  )

lazy val jvmNativeSources = Compile / unmanagedSourceDirectories += (Compile / sourceDirectory).value / "scalajvm-native"

lazy val runtimeJvm = runtime.finder(VirtualAxis.jvm)(scala3Version)

lazy val zio = project
  .in(file("zio"))
  .dependsOn(runtimeJvm)
  .settings(commonSettings, librarySettings, runtimeSettings)
  .settings(name := "crucible-zio", publish / skip := true, libraryDependencies += "dev.zio" %% "zio" % zioVersion)

lazy val postgres = project
  .in(file("postgres"))
  .dependsOn(runtimeJvm)
  .settings(commonSettings, librarySettings, runtimeSettings)
  .settings(name := "crucible-postgres", libraryDependencies += "com.augustnagro" %% "magnum" % magnumVersion)

// A user's application, which runs the models of testkitTests. On the JVM, its tests run them on each store, with Postgres
// in Docker, and a smaller one runs on every platform.
lazy val runtimeTests = (projectMatrix in file("integration-tests/runtime"))
  .settings(commonSettings, publish / skip := true, libraryDependencies += "org.scalameta" %% "munit" % munitVersion % Test)
  .jvmPlatform(
    Seq(scalaNextVersion),
    Nil,
    applicationRow(VirtualAxis.jvm, runtimeSettings)
      .andThen(
        _.dependsOn(postgres).settings(
          libraryDependencies ++= Seq(
            "org.postgresql"     % "postgresql"                % postgresqlVersion     % Test,
            "org.testcontainers" % "testcontainers-postgresql" % testcontainersVersion % Test,
            "com.zaxxer"         % "HikariCP"                  % hikariVersion         % Test
          ),
          Test / fork := true
        )
      )
  )
  .jsPlatform(Seq(scalaNextVersion), Nil, applicationRow(VirtualAxis.js, Nil))
  .nativePlatform(Seq(scalaNextVersion), Nil, applicationRow(VirtualAxis.native, nativeSettings))

def applicationRow(platform: VirtualAxis.PlatformAxis, settings: Seq[Def.Setting[?]]): Project => Project =
  _.dependsOn(runtime.finder(platform)(scala3Version), testkitTests.finder(platform)(scalaNextVersion)).settings(settings)

// A ZIO application, whose tests cover what depends on ZIO, on the stores of runtimeTests.
lazy val zioTests = project
  .in(file("integration-tests/zio"))
  .dependsOn(zio, runtimeTests.finder(VirtualAxis.jvm)(scalaNextVersion) % "test->test")
  .settings(commonSettings, runtimeSettings)
  .settings(
    publish / skip                              := true,
    scalaVersion                                := scalaNextVersion,
    libraryDependencies += "com.github.poslegm" %% "munit-zio" % munitZioVersion % Test,
    Test / fork                                 := true
  )

def library(matrix: ProjectMatrix, artifact: String, jvm: Seq[Def.Setting[?]]): ProjectMatrix =
  matrix
    .settings(name := artifact, commonSettings, librarySettings)
    .jvmPlatform(Seq(scala3Version), jvm)
    .jsPlatform(Seq(scala3Version), Nil)
    .nativePlatform(Seq(scala3Version), nativeSettings)

lazy val testkitTests = userProject(projectMatrix in file("integration-tests/testkit"))

lazy val examples = userProject(projectMatrix in file("examples"))

// The project matrix only matches rows of the same Scala version, so each row names the library row it depends on.
def userProject(matrix: ProjectMatrix): ProjectMatrix =
  matrix
    .settings(commonSettings, userSettings)
    .settings(publish / skip := true, libraryDependencies += "org.scalameta" %% "munit" % munitVersion % Test)
    .jvmPlatform(Seq(scalaNextVersion), Nil, userRow(VirtualAxis.jvm, jvmSettings :+ (Test / fork := true)))
    .jsPlatform(Seq(scalaNextVersion), Nil, userRow(VirtualAxis.js, Nil))
    .nativePlatform(Seq(scalaNextVersion), Nil, userRow(VirtualAxis.native, nativeSettings))

// It wires a runtime, so it isn't in safe mode.
lazy val examplesApp = project
  .in(file("examples-app"))
  .dependsOn(examples.finder(VirtualAxis.jvm)(scalaNextVersion), runtimeJvm)
  .settings(commonSettings, runtimeSettings)
  .settings(
    publish / skip                         := true,
    scalaVersion                           := scalaNextVersion,
    libraryDependencies += "org.scalameta" %% "munit" % munitVersion % Test,
    Test / fork                            := true
  )

def userRow(platform: VirtualAxis.PlatformAxis, settings: Seq[Def.Setting[?]]): Project => Project =
  _.dependsOn(core.finder(platform)(scala3Version), testkit.finder(platform)(scala3Version) % Test).settings(settings)

lazy val compileTests = project
  .in(file("integration-tests/compile"))
  .dependsOn(
    core.finder(VirtualAxis.jvm)(scala3Version),
    testkit.finder(VirtualAxis.jvm)(scala3Version),
    runtimeJvm
  )
  .settings(commonSettings, runtimeSettings)
  .settings(
    publish / skip := true,
    scalaVersion   := scalaNextVersion,
    libraryDependencies ++= Seq(
      "org.scala-lang" %% "scala3-compiler" % scalaNextVersion % Test,
      "org.scalameta"  %% "munit"           % munitVersion     % Test
    ),
    Test / fork    := true,
    // sbt 2 runs forked tests in a worker JVM whose `java.class.path` holds only the worker, so the build passes the
    // classpath to the harness.
    Test / javaOptions += {
      val converter = fileConverter.value
      val classpath = (Test / dependencyClasspath).value.map(a => converter.toPath(a.data))
      s"-Dcrucible.snippets.classpath=${classpath.mkString(java.io.File.pathSeparator)}"
    },
    // The harness compiles snippets against the library without referring to it, so an incremental `test` wouldn't run
    // it again when the library changes.
    Test / test    := Def.uncached((Test / testFull).value)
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

lazy val nativeSettings = Def.settings(
  bspEnabled := false
)
