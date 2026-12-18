# Agent instructions

The first section is specific to this repository. The others are shared by all of ghostdogpr's Scala libraries and maintained in `ghostdogpr/.github`.

## This repository

crucible is a library for writing a business's rules in Scala as pure, declarative aggregates, views, policies and state machines, with pluggable runtimes. It builds with sbt 2.

The library is built on Scala 3.9 (`scala3Version`) with capture checking. User code may use Scala Next (`scalaNextVersion`) and compiles its main code in safe mode, with the settings that `userSettings` in `build.sbt` applies. Each file of `core` outside `crucible.internal` is compiled in safe mode with `import scala.language.experimental.safe`, so that user code can use it. The macros are in `crucible.internal`, outside safe mode. `core` has no casts and no method marked `@caps.assumeSafe`.

- `core` (`crucible-core`, JVM, JS and Native): what user code writes. The macros are in `crucible.internal`: `MachineReader` reads a state machine's transitions into a `MachineAnalysis`, whose graph and problems are computed without macros, and generates the machine with `MachineCodegen`. `Macros` holds its public entry point.
- `testkit` (`crucible-testkit`, JVM, JS and Native): `TestRuntime`, which runs a model in memory and synchronously and checks the invariants after each command, and `check` and `explore`, which explore every state that a model or an aggregate reaches within a bound, with samples that `crucible.testkit.internal.Derivation` derives.
- `runtime` (JVM): the runtime that keeps a model in a `Store` and coordinates with the others that share it. A `Store` only knows values, streams and queues, and `crucible.runtime.internal` maps states, histories, receipts, scheduled commands, views and the jobs of policies onto them. A policy's handling of an event runs whole on its own virtual thread, and again from the start with the same keys after a failure or a crash. `Bridge` hands each of its sends, and each `Task` that a capability runs with `await` on the ZIO backend, to the fiber of its job, which runs it while the handling waits. `runtime/shared` is written once against kyo-compat's `CIO` and compiled for each backend: `runtime/direct` (`runtimeDirect`, `crucible-runtime-direct`) blocks virtual threads, and `runtime/zio` (`runtimeZio`) isn't published yet. Domain code and store operations run inside a `CIO`, so that what they throw fails the effect on every backend. The formats of a model's types are derived in `crucible.runtime.internal.FormatsMacro`. `Json` is the format of the stores that keep JSON texts: where the runtime is created, the codec of each type is derived with jsoniter-scala's `JsonCodecMaker.make`, unless a `JsonValueCodec` is given there, and `crucible.runtime.internal.Codecs` gives `make` the codecs of `Unit` and `Duration`, which it can't derive.
- `postgres` (JVM): `PostgresStore`, the store that keeps a model in Postgres as JSON texts, so that the runtimes of several nodes share it. Like `runtime`, `postgres/shared` is compiled for each backend: `postgresDirect` (`crucible-postgres-direct`) and `postgresZio` (`crucible-postgres-zio`), which isn't published yet, each on the runtime of its backend. It keeps the texts of the runtime's `Json` format. It runs blocking JDBC through Magnum inside `CIO.blocking`, and each write locks the rows that it checks, always in the same order, so that writes on several nodes don't deadlock.
- `integration-tests/testkit` (`testkitTests`, JVM, JS and Native): a user project. Its main sources are small models in safe mode, one for each feature, and its tests run them on the test runtime. Behaviour is tested here, through what users see, and not with tests of internal classes.
- `integration-tests/runtime` (`runtimeTestsDirect` and `runtimeTestsZio`, JVM): an application that runs the models of `testkitTests` on the runtime. Several runtimes share a store in its tests, through `WatchedStore`, which makes a store slow or fail. Its suites are abstract over the store that `Stores` opens, so another store runs the same ones, as `InMemorySpecs` and `PostgresSpecs` do. `Postgres` runs one Postgres in Docker for the test JVM, with Testcontainers, so Docker must be running. The direct backend's tests cover the behaviour, and the ZIO ones, written with munit-zio, only what depends on the backend.
- `integration-tests/compile` (`compileTests`, JVM): the compile harness. It compiles snippets of user code as a user project compiles its main code, against `core`, `testkit` and `runtimeDirect`, and asserts their errors. The code of an application, which wires a runtime, isn't in safe mode.
- `examples` (`examples`, JVM, JS and Native): a user project with a full domain, a small shop. Its tests are stories that use the domain through the test runtime. Each behaviour is tested once, in `testkitTests`, so the stories show how the parts work together.
- `examples-app` (`examplesApp`, JVM): a small direct-style application that runs the shop of `examples` on the runtime, with a test that runs it. It wires a runtime, so it isn't in safe mode.

User code should be short and read like the business's rules:

- Business rules, invariants included, live in the domain definition, not in tests. A feature has one short entry point, such as `Shop.check()`, and a variant that returns its result instead of printing or failing. Return plain values, such as the Mermaid text of a diagram, and let user code decide what to do with them, rather than adding helpers that write files or special-case platforms. Add a module or a concept only when it clearly pays for itself.
- User code changes a state or a view value through named methods on it, such as `update(_.withdraw(amount))`, and only those methods call `copy` or rebuild it with its constructor.
- Before implementing a change to the API that users write, show the user example usage and wait for an explicit yes: 1 to 3 short snippets of user code (the definition, the call site, and what the user sees back, such as an error or a report), smallest version first. The approved snippets are the target of the implementation.
- A review finding that adds scope, such as a new option, helper, module or concept, is not a bug: propose it to the lead instead of adding it.

## Consistency

Consistency matters more than local preference.

- Follow the conventions of the surrounding code: naming, layout, error and effect handling, API shape and test style. Represent effects the same way as the library's existing API.
- When a feature exists in several places, such as backends, platforms or Scala versions, change all of them the same way.
- Reuse the existing way of expressing a concept instead of adding a second one. If a convention looks wrong, ask before changing it everywhere.

## Design

Aim for less complexity with the same behavior. The best simplifications are ambitious: a data model in which invalid states cannot be written, two passes merged into one, a module that turns out to be unnecessary. Ask three questions of new code and of the code it touches:

- **Constraints** (Bjarnason): what freedom can be removed so that fewer incorrect implementations are possible? Use the least powerful type, signature or abstraction that works, and constrain values where they are created so that downstream checks disappear. Look for invalid states the types allow, invariants held by runtime checks or convention, types wider than their values, and unreachable defensive branches.
- **Simplicity** (Hickey): which independent concerns are entangled? Separate them so each can be understood alone. Look for one concept defined twice, caches kept apart from their data, fast paths woven into logic, stored fields that could be derived, and conditionals that encode a decision made elsewhere.
- **Parametricity** (Wadler): what does the type guarantee, and what depends on discipline? Prefer general, precise types, and avoid escape hatches such as `null`, casts, runtime type tests and exceptions. Look for unnamed tuples whose order matters, strings standing in for closed sets, and invariants stated only in comments.

A simplification is worth it when you can name what goes away: a check, a branch, a partial call, a parameter, a stored field, a duplicate definition or a convention to remember. Moving or renaming code, adding a branch for one more case, growing a refactoring, or adding work on a hot path does not count.

When you fix a bug, prefer a design that makes the bug impossible over a new branch that handles the failing case. If that redesign is too large, make the targeted fix and describe the redesign.

## Scala

- Do not call operations that throw on inputs the type allows, such as `.head`, `.get`, `Map#apply`, casts and non-exhaustive matches.
- Hot paths may use `null`, `var`, mutable collections and loops, kept inside one function or class behind a pure signature.
- Scala 3 code uses braces, because the builds compile with `-no-indent`.

## Building and testing

- Run sbt with `sbt --client <command>`. Run `sbt --client reload` when the build changes, and `sbt --client shutdown` before a command that needs new environment variables or JVM options.
- Run `fmt` before you finish. CI runs `check`.
- If MiMa reports a problem after an API change, describe it instead of adding a filter.

## Documentation and comments

- Write plain, direct prose for someone new to the library, in complete sentences. Avoid slogans, fragments, contrasts such as "A, not B", and decorative metaphors.
- Check the implementation before describing behavior. Keep details that help the reader and drop the rest.
- Comments explain why, not what. Keep comments added with a fix few and short, and leave existing documentation unchanged unless it becomes wrong.
- Internal code has few comments: one or two short sentences per object, and a comment only where the reason isn't visible in the code.
- The documentation site is a VitePress site in `docs/`. Add new pages to the sidebar in `docs/.vitepress/config.mts`, and keep the `@VERSION@` placeholder in dependency snippets.
