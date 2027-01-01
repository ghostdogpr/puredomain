# Agent instructions

The first section is specific to this repository. The others are shared by all of ghostdogpr's Scala libraries and maintained in `ghostdogpr/.github`.

## This repository

puredomain is a library for writing a business's rules in Scala as pure, declarative aggregates, views, policies and state machines, with pluggable runtimes. It builds with sbt 2 and Scala 3.9 with capture checking.

- User code may use Scala Next, and its main code is compiled in safe mode with the `userSettings` of `build.sbt`. So each file of `core` starts with `import scala.language.experimental.safe`, except the macros in `puredomain.internal`, which import `scala.quoted.*`. Add it to every new file, because nothing fails when it is missing until safe code uses the file. `core` has no casts and no `@caps.assumeSafe`.
- `import puredomain.*` hides the user's own types that have the same names. So a type of `core` that users never write, such as `Machine`, goes in `puredomain.internal`. One that they sometimes write, such as `Request` in a helper around `send`, stays in `puredomain`.
- `core` is the only module built for JS and Native, which is slow. Run `sbt --client '...@platform=jvm/test'` while you work, and the tests of `sjs1` and `native0.5` once at the end if `core` changed.
- `runtime` has the engine, in direct style, and the `Store` interface. `testkit` runs the same engine in memory for users' tests, and explores the states of a model. `zio` wraps the runtime. `postgres` and `spanner` are stores, and `jdbc` has what they share, such as `Table`. The documentation of `Store` is for someone who writes a store and knows nothing of the runtime.
- Test behavior through what users see, once: features in `integration-tests/testkit`, background work and stores in `integration-tests/runtime`, compile errors in `integration-tests/compile`, and only what depends on ZIO or Ox in `zio` and `ox`. `CoreSpec` covers what can differ between platforms.
- The tests of `integration-tests/runtime` start Postgres and the Spanner emulator with Testcontainers, so Docker must be running. They never sleep: use `eventually`, `Gate` and `WatchedStore`. The runtime only depends on the contract of `Store`, so its suites run in memory. `InMemorySpecs`, `PostgresSpecs` and `SpannerSpecs` run what checks the contract: `StoreSpec`, `ConcurrencySpec` and `TransactionsSpec`. Postgres and Spanner also run `TablesSpec`, and only Postgres runs the fills, rebuilds and deletions with application tables.
- `examples/shop` is the example that the documentation uses, and the tests of its `domain` are stories. Its `app` has two servers, `direct` and `zio`, so a change to one usually applies to the other. `ShopAppSpec` makes the calls of `examples/shop/README.md`, so change both together.
- `examples/airport` is a demo with a web page. sbt doesn't build `web`: run `npm ci`, `npm run check` and `npm run build` there. Its README links to line numbers of the domain, so update them when they move.
- `docs/check.scala` checks the Scala code of the documentation in CI. A block is part of the page's complete example if it has a file name, such as `[Account.scala]`. Any other block must be an excerpt of such an example or of the shop, or be marked with "```scala ignore". To run it, follow the `docs` job of `ci.yml`.
- Scaladoc is only for the public API of the library's modules. Internal code, tests and examples use `//` comments.

User code should be short and read like the business's rules:

- Business rules, invariants included, live in the domain definition, not in tests. A feature has one short entry point, such as `Shop.check()`, and a variant that returns its result instead of printing or failing. Return plain values rather than adding helpers that write files or special-case platforms.
- User code changes a state or a view value through named methods on it, such as `update(_.withdraw(amount))`, and only those methods call `copy` or the constructor.
- Before you change the API that users write, show 1 to 3 short snippets of user code, with what the user sees back, and wait for an explicit yes. The approved snippets are the target of the implementation.
- A review finding that adds an option, a helper, a module or a concept is not a bug: propose it to the lead instead of adding it.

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
