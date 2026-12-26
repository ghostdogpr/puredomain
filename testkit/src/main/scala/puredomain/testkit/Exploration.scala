package puredomain.testkit

import puredomain.{Decider, Model}
import puredomain.internal.Handler
import puredomain.testkit.internal.Explorer

/**
  * The result for one aggregate. If a command throws or an invariant fails, `failure` shows how to reproduce it and
  * `cause` holds any exception. Otherwise, `summary` counts the distinct states reached and lists what the
  * samples missed: the states and transitions of a state machine, or the commands that another aggregate never accepted.
  *
  * `isComplete` is true if every search ran out of new states. A failure or a warning about the state limit makes it false.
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
    * Checks one instance with sample commands and contexts. Its id is the first value of the [[Sample]] for its
    * id type. The clock stays at 1970-01-01T00:00:00Z. Use [[TestRuntime]] to test rules that depend on time passing.
    *
    * Up to three searches share `maxStates`. They try individual field values, pairs and then combinations of all
    * fields. Each search starts from the initial state and tries shorter sequences first. The first search to find
    * a failure stops the exploration.
    *
    * Commands and invariants run in parallel. Check sizes before allocating memory since commands can receive
    * values as large as `Int.MaxValue`.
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
