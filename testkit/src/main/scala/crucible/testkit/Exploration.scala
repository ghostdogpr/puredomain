package crucible.testkit

import crucible.{Decider, Model}
import crucible.testkit.internal.Explorer

/**
  * What exploring one instance of an aggregate found. `failure` is the shortest sequence of commands that breaks a rule
  * or throws, if there is one. Otherwise, `summary` says how many states the samples reached, and which states and
  * transitions of a state machine they never reached. The transitions of one command between the same two states count
  * as one, and those that only reject don't count.
  *
  * `isComplete` is true when every sample command was tried on every state that the samples reach. It is false when a
  * failure or a limit stopped the exploration before that. For a limit, `summary` ends with a warning that names it.
  */
final case class Exploration(summary: String, isComplete: Boolean, failure: Option[String], cause: Option[Throwable] = None)

extension [G <: Decider](model: Model[G, ?]) {

  /**
    * Explores one instance of each aggregate of the model, with up to `upTo` commands in a row.
    */
  inline def explore(upTo: Int): List[Exploration] = ${ Explorer.model[G]('upTo) }

  /**
    * Explores each aggregate of the model with up to 10,000 commands in a row.
    */
  inline def explore(): List[Exploration] = model.explore(10000)

  /**
    * Explores each aggregate of the model with up to `upTo` commands in a row and prints what it reached. It fails if a
    * rule breaks or a command throws, with the shortest sequence of commands that leads to it. An exploration that stops
    * at a limit prints a warning and doesn't fail, since the states of many aggregates have no end, such as those of a
    * balance.
    */
  inline def check(upTo: Int): Unit = Explorer.check(model.explore(upTo))

  /**
    * Checks the model with up to 10,000 commands in a row.
    */
  inline def check(): Unit = model.check(10000)
}

extension (aggregate: Decider) {

  /**
    * Explores one instance of `aggregate`, whose id is the first sample of its type, with up to `upTo` commands in a
    * row. It sends every sample command with every sample context to each state that it reaches, and checks the
    * invariants on each state, each accepted command and each event.
    *
    * It only reaches the states that the [[Sample]]s lead to, so a rule may still break with other values. Each command
    * reads 1970-01-01T00:00:00Z as `now`, so test the rules that depend on time with the `advance` of a
    * [[TestRuntime]].
    *
    * It ends once no command leads to a new state. It stops before that after `upTo` commands in a row, or once it has
    * reached 10,000,000 states, and the summary then has a warning. A state that keeps a list of what it was sent can
    * reach that many quickly. With fewer samples, the exploration goes further.
    *
    * It uses all the processors, so several threads run the commands and the invariants at once.
    */
  inline def explore(upTo: Int = 10000): Exploration =
    Explorer.explore(aggregate)(
      Sample.of[aggregate.Id].first,
      Sample.of[aggregate.AnyCommand].values,
      Sample.of[aggregate.Context].values,
      upTo
    )

  /**
    * Explores `aggregate` and prints what it reached. It fails if a rule breaks or a command throws, with the shortest
    * sequence of commands that leads to it. An exploration that stops at a limit prints a warning and doesn't fail.
    */
  inline def check(upTo: Int = 10000): Unit = Explorer.check(List(aggregate.explore(upTo)))
}
