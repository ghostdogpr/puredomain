package puredomain.testkit

import puredomain.{Decider, Model}
import puredomain.internal.Handler
import puredomain.testkit.internal.Explorer

/**
  * Reports the states reached and any gaps in coverage for one aggregate. On failure, `failure` gives the steps to
  * reproduce it and `cause` holds any exception. `isComplete` is false on failure or when the search hits the state
  * limit.
  */
final case class Exploration(summary: String, isComplete: Boolean, failure: Option[String], cause: Option[Throwable] = None)

extension [G <: Handler](model: Model[G, ?]) {

  /**
    * Explores one instance of each aggregate independently, up to about `maxStates` states per aggregate.
    * Policies, views and deadlines don't run.
    */
  inline def explore(maxStates: Int): List[Exploration] = ${ Explorer.model[G]('maxStates) }

  /**
    * Explores up to about 100,000 states of each aggregate of the model.
    */
  inline def explore(): List[Exploration] = model.explore(100000)

  /**
    * Prints a summary for each aggregate. A broken invariant or a command that throws fails the test with the
    * sequence of commands that led to it. Reaching `maxStates` for an aggregate only prints a warning.
    */
  inline def check(maxStates: Int): Unit = Explorer.check(model.explore(maxStates))

  /**
    * Checks up to about 100,000 states of each aggregate of the model.
    */
  inline def check(): Unit = model.check(100000)
}

extension (aggregate: Decider) {

  /**
    * Explores one instance with sample commands and contexts, the first sampled id and a clock fixed at the Unix
    * epoch. The search stops at the first failure or after roughly `maxStates` states.
    *
    * Commands and invariants run in parallel. Check sizes before allocating memory because samples can include
    * `Int.MaxValue`.
    */
  inline def explore(maxStates: Int = 100000): Exploration =
    Explorer.explore(aggregate)(
      Sample.of[aggregate.Id].first,
      Sample.of[aggregate.AnyCommand],
      Sample.of[aggregate.Context],
      maxStates
    )

  /**
    * Prints the summary of `explore` and fails the test with the sequence of commands if an invariant fails or a
    * command throws. Reaching `maxStates` only prints a warning.
    */
  inline def check(maxStates: Int = 100000): Unit = Explorer.check(List(aggregate.explore(maxStates)))
}
