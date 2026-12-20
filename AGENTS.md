# Agent instructions

The first section is specific to this repository. The others are shared by all of ghostdogpr's Scala libraries and maintained in `ghostdogpr/.github`.

## This repository

crucible is a library for writing a business's rules in Scala as pure, declarative aggregates, views, policies and state machines, with pluggable runtimes. It builds with sbt 2.

The library is built on Scala 3.9 (`scala3Version`) with capture checking. User code may use Scala Next (`scalaNextVersion`) and compiles its main code in safe mode, with the settings that `userSettings` in `build.sbt` applies. Each file of `core` outside `crucible.internal` is compiled in safe mode with `import scala.language.experimental.safe`, so that user code can use it. The macros are in `crucible.internal`, outside safe mode. `core` has no casts and no method marked `@caps.assumeSafe`.

- `core` (`crucible-core`, JVM, JS and Native): what user code writes. It is the only module that is built for JS and Native, and its tests, which are in `testkitTests`, only run on the JVM. The macros are in `crucible.internal`: `MachineReader` reads a state machine's transitions into a `MachineAnalysis`, whose graph and problems are computed without macros, and generates the machine with `MachineCodegen`. `Macros` holds its public entry point.
- `testkit` (`crucible-testkit`, JVM): `TestRuntime`, which runs a model with the `Engine` of `runtime` on its store in memory. It opens the engine as a test's, which has no background, checks the invariants after each command and lets an `AssertionError` in a policy's handling reach the test: `send`, `advance` and `replay` do what is due on the calling thread, and only `advance` moves the clock of the store. It also has `check` and `explore`, which explore every state that a model or an aggregate reaches within a bound, with samples that `crucible.testkit.internal.Derivation` derives.
- `runtime` (`crucible-runtime`, JVM): the runtime that keeps a model in a `Store` and coordinates with the others that share it, in direct style. A `Store` only knows keys, which have a value or a stream of entries and can have a wake time, from which `take` finds them by their names. A write changes any keys at once, all or none. Its documentation is for someone who writes a store and knows nothing of the runtime, so what is subtle belongs in the engine. Its operations block until they are done and throw a `StoreFailure` when they fail. A command writes its instance, its receipt and the work that it leaves at once. This work is in a `Task` for each view, each policy and the deadlines: for each instance, the stream of its entries, and a key with its progress and its wake time, which are written together when a turn ends. A turn expects the version of the key that it took, and that of the stream when it read all of it, so that it conflicts when another runtime took the task since, and sees the entries that came meanwhile. A fold writes the values of its view with this progress, so each event is folded once. The history of an event-sourced instance is a stream with an entry for each command that emits events, which has its time and its events, and it is the stream of the tasks of the views, which don't trim it: a send only wakes them. Each event-sourced aggregate has a directory, a stream that lists its instances, each written with its first events. A `Rebuild` fills one version of a view from the histories of one aggregate, when no runtime has done it yet: it goes through the directory, and folds each history from the progress of the view's own task, without taking it, so that one of the two conflicts when both fold the same events. The view can be read once the first pass has done as many instances as the directory had when the rebuild started. A second pass, an hour later, finds what the nodes that a deployment replaces wrote meanwhile. The times at which deadlines are due are those of the clocks of the nodes, and the wake times those of the clock of the store. Every store keeps JSON texts, which the runtime encodes: `crucible.runtime.internal.Records` holds what the runtime keeps besides the values of a model, which are in it as texts. `Background` is the only part that knows of threads, sleeping or waiting: the engine gives it a step that returns the delay before the next one, which runs on a virtual thread, and each policy's handling of an event, sends included, and each rebuild runs on its own, so a slow policy doesn't hold back the steps. Up to 16 of them run at once, and when that many do, the steps only take views and deadlines. The steps also renew the `Leases` of those that run, so that no runtime takes their tasks, and one that ends wakes the steps. A handling runs again from the start with the same keys after a failure, which is logged, or a crash. The formats of a model's types are found in `crucible.runtime.internal.FormatsMacro`, each as a `Json`: where the runtime is created, the codec of each type is derived with jsoniter-scala's `JsonCodecMaker.make`, unless a `JsonValueCodec` is given there, and `crucible.runtime.internal.Codecs` gives `make` the codecs of `Unit` and `Duration`, which it can't derive, and of `BigDecimal`, which it rounds, unless one is given there. The macro refuses a member that is declared inside a class or a method.
- `zio` (`crucible-zio`, JVM), which isn't published yet: `ZioRuntime`, which wraps the runtime's blocking calls in `ZIO.attemptBlockingInterrupt`, with rejections and `RuntimeFailure`s in the error channel, and closes it with the scope of its layer. The layer captures the ZIO runtime of the fiber that builds it, and the runtime sets it for each handling of its policies, so that `await` runs a capability's `Task` with it while the handling's thread waits, and interrupts it when that thread is interrupted.
- `postgres` (`crucible-postgres`, JVM): `PostgresStore`, the store that keeps a model in Postgres, so that the runtimes of several nodes share it. It runs blocking JDBC through Magnum. A write is one statement, or one for each 50 keys, with a conditional part for each key that it checks or changes. Each part reads the one before it, so that the rows are always locked in the same order and writes on several nodes don't deadlock.
- `integration-tests/testkit` (`testkitTests`, JVM): a user project. Its main sources are small models in safe mode, one for each feature, and its tests run them on the test runtime. Behaviour is tested here, through what users see, and not with tests of internal classes.
- `integration-tests/runtime` (`runtimeTests`, JVM): an application that runs the models of `testkitTests` on the runtime. The test runtime runs the same engine, so these tests cover what it doesn't have: the background work, runtimes that share a store, and each store. Several runtimes share a store in its tests, through `WatchedStore`, which makes a store slow or fail, and ends a lease or a delay of an hour at once, so that no test waits for one. Applications can't choose the time of a lease or the clock, so tests that need to create their runtime with `Runtime.withLease` or `Runtime.withClock`, in `src/test/scala/crucible/runtime`. Tests don't sleep: `eventually` looks again each time a runtime writes to a store or takes from it, and a `Gate` holds a call until the test opens it. Its suites, such as `StoreSpec`, the contract of a store, are abstract over the store that `Stores` opens, so another store runs the same ones, as `InMemorySpecs` and `PostgresSpecs` do. `Postgres` runs one Postgres in Docker for each test JVM, with Testcontainers, so Docker must be running.
- `integration-tests/zio` (`zioTests`, JVM): a ZIO application whose tests, written with munit-zio on the store in memory, cover only what depends on ZIO.
- `integration-tests/compile` (`compileTests`, JVM): the compile harness. It compiles snippets of user code as a user project compiles its main code, against `core`, `testkit` and `runtime`, and asserts their errors. The code of an application, which wires a runtime, isn't in safe mode.
- `examples/domain` (`examplesDomain`, JVM): a user project with a full domain, a small shop. Its tests are stories that use the domain through the test runtime. Each behaviour is tested once, in `testkitTests`, so the stories show how the parts work together.
- `examples/app` (`examplesApp`, JVM): the HTTP server of the shop of `examples/domain`, in direct style with Tapir, on Postgres, which `compose.yaml` starts. It wires a runtime, so it isn't in safe mode. Its tests run it on the store in memory and make the calls of `README.md`, so change both together. They also check that the diagram in `README.md` is the one of `Delivery`.

Scaladoc is only for the public API of the library's modules. Internal code, tests and examples use `//` comments.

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
