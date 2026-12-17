// The library is built on the Scala LTS. User projects, and so the test fixtures, may use Scala Next.
val scala3Version    = "3.9.0"
val scalaNextVersion = "3.10.1"

val munitVersion     = "1.3.6"
val purelogicVersion = "0.4.1"

// The runtime is written once against kyo-compat. Its ZIO binding is Kyo's, and its direct one, for blocking code on virtual
// threads, is sage's.
val kyoCompatVersion  = "1.0.0-RC7"
val sageCompatVersion = "0.6.0"
val zioVersion        = "2.1.28"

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
  .aggregate(compileTests)
  .aggregate(examplesApp)

lazy val core = library(projectMatrix in file("core"), "crucible-core")
  .settings(libraryDependencies += "com.github.ghostdogpr" %% "purelogic" % purelogicVersion)

lazy val testkit = library(projectMatrix in file("testkit"), "crucible-testkit").dependsOn(core)

// The runtime, whose shared sources are compiled for each backend with those of the backend.
lazy val runtime = (projectMatrix in file("runtime"))
  .dependsOn(core)
  .settings(commonSettings, librarySettings, runtimeSettings)
  .customRow(
    Seq(scala3Version),
    Seq(VirtualAxis.jvm, directBackend),
    backendRow("runtime", "direct")(
      name                                           := "crucible-runtime-direct",
      libraryDependencies += "com.github.ghostdogpr" %% "sage-compat-direct" % sageCompatVersion
    )
  )
  .customRow(
    Seq(scala3Version),
    Seq(VirtualAxis.jvm, zioBackend),
    backendRow("runtime", "zio")(
      name           := "crucible-runtime-zio",
      // It only sends commands so far, to check that the shared sources work with ZIO.
      publish / skip := true,
      libraryDependencies ++= Seq("io.getkyo" %% "kyo-compat-zio" % kyoCompatVersion, "dev.zio" %% "zio" % zioVersion)
    )
  )

// A user's application, which runs the models of testkitTests on each backend.
lazy val runtimeTests = (projectMatrix in file("integration-tests/runtime"))
  .settings(commonSettings, runtimeSettings)
  .settings(publish / skip := true, libraryDependencies += "org.scalameta" %% "munit" % munitVersion % Test, Test / fork := true)
  .customRow(Seq(scalaNextVersion), Seq(VirtualAxis.jvm, directBackend), applicationRow("direct", directBackend))
  .customRow(Seq(scalaNextVersion), Seq(VirtualAxis.jvm, zioBackend), applicationRow("zio", zioBackend))

def applicationRow(name: String, backend: VirtualAxis): Project => Project =
  backendRow("integration-tests/runtime", name)().andThen(
    _.dependsOn(runtime.finder(VirtualAxis.jvm, backend)(scala3Version), testkitTests.finder(VirtualAxis.jvm)(scalaNextVersion))
  )

// Kyo's sbt plugin, which would define the backends and their sources, isn't published for sbt 2.
lazy val directBackend = backend("direct")
lazy val zioBackend    = backend("zio")

def backend(name: String): VirtualAxis = new VirtualAxis.WeakAxis {
  def directorySuffix = s"-$name"
  def idSuffix        = name.capitalize
}

def backendRow(base: String, name: String)(settings: Setting[?]*): Project => Project = {
  def sources(config: String) =
    Def.setting(Seq("shared", name).map(dir => (ThisBuild / baseDirectory).value / base / dir / "src" / config / "scala"))
  _.settings(Compile / unmanagedSourceDirectories := sources("main").value, Test / unmanagedSourceDirectories := sources("test").value)
    .settings(settings)
}

def library(matrix: ProjectMatrix, artifact: String): ProjectMatrix =
  matrix
    .settings(name := artifact, commonSettings, librarySettings)
    .jvmPlatform(Seq(scala3Version), jvmSettings)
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
  .dependsOn(examples.finder(VirtualAxis.jvm)(scalaNextVersion), runtime.finder(VirtualAxis.jvm, directBackend)(scala3Version))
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
    runtime.finder(VirtualAxis.jvm, directBackend)(scala3Version)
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
    "-Wvalue-discard"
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

// The direct backend runs on virtual threads, so the runtime requires JDK 21.
lazy val runtimeSettings = Def.settings(
  scalacOptions ++= Seq("-release", "21")
)

lazy val nativeSettings = Def.settings(
  bspEnabled := false
)
