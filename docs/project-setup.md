# Project setup

Keep the business rules in a `domain` module and the code that runs them in an `app` module. That gives the compiler a clear boundary. You can require safe Scala throughout the domain and still use libraries for HTTP, database connections and logging in the application.

Use Scala 3.9 or later and JDK 21 or later. For a single project with Scala CLI, follow [Getting started](./getting-started.md#set-up-the-project).

## An sbt build

Put this `build.sbt` at the root of your project.

```scala ignore
ThisBuild / scalaVersion := "3.10.1"

val puredomainVersion = "@VERSION@"

lazy val domain = project.in(file("domain")).settings(
  libraryDependencies ++= Seq(
    "com.github.ghostdogpr" %% "puredomain-core" % puredomainVersion,
    "com.github.ghostdogpr" %% "puredomain-testkit" % puredomainVersion % Test,
    "org.scalameta" %% "munit" % "1.3.7" % Test
  ),
  // Test inherits Compile's options. Remove safe mode so tests can use MUnit.
  Compile / scalacOptions += "-language:experimental.safe",
  Test / scalacOptions -= "-language:experimental.safe"
)

lazy val app = project.in(file("app")).dependsOn(domain).settings(
  libraryDependencies +=
    "com.github.ghostdogpr" %% "puredomain-runtime" % puredomainVersion
)
```

The [example shop](https://github.com/ghostdogpr/puredomain/tree/main/examples/shop) illustrates what belongs in each source directory.

| Directory | What to put there |
| --- | --- |
| `domain/src/main/scala` | The aggregates, views, policies, capability traits such as `Payments` and the `Shop` model. |
| `domain/src/test/scala` | [Tests](./test-runtime.md), fake services and [samples for `check`](./invariants.md#choosing-samples). |
| `app/src/main/scala` | The implementation of `Payments`, the store, the runtime and the server that handles requests. |

Safe mode applies to every main source file in `domain`, so you can omit `import scala.language.experimental.safe` from those files. Tests can use mutable fakes.

From the project root, run `sbt domain/test` to test the rules. Once the application has a main method, start it with `sbt app/run`.

## Where to declare the model

Define aggregates, state machines, transactions, views and policies at the top level or inside an object. Give each a distinct name, even across packages. By default, the runtime uses the Scala name to find stored data. To rename an object, [keep its original storage name](./deploying-changes.md#names-and-keys).

List aggregates and [transactions](./transactions.md) first. If you have views or policies, put them in a second argument list.

```scala
val Shop = Model(Inventory, Order, Delivery)(Sales, Orders, Fulfillment)
type Shop = Shop.type
```

Let Scala infer the [model's type](./core-concepts.md#how-the-parts-fit-together) so the compiler can check which objects the runtime can use. The type alias lets you write `Runtime[Shop]` in method signatures.

## Choosing the application dependencies

`puredomain-runtime` includes an in-memory store. For [Postgres](./postgres.md), `puredomain-postgres` brings in the runtime. Add the PostgreSQL JDBC driver separately.

For a HikariCP connection pool, replace the `libraryDependencies` setting in `app` with the following. Set `postgresqlVersion` and `hikariVersion` to the versions your application uses. The [shop's build](https://github.com/ghostdogpr/puredomain/blob/main/build.sbt) defines both near the top of the file.

```scala ignore
libraryDependencies ++= Seq(
  "com.github.ghostdogpr" %% "puredomain-postgres" % puredomainVersion,
  "org.postgresql" % "postgresql" % postgresqlVersion,
  "com.zaxxer" % "HikariCP" % hikariVersion
)
```

For [ZIO](./runtime.md#zio), add `"com.github.ghostdogpr" %% "puredomain-zio" % puredomainVersion` to the same list. [Ox](./runtime.md#ox) works with the direct runtime.

`puredomain-core` also runs on Scala.js and Scala Native. You can share the domain with a client on those platforms and keep the testkit and the application runtime on the JVM.
