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
  * failure or the limit of states stopped the exploration before that. For the limit, `summary` ends with a warning.
  */
final case class Exploration(summary: String, isComplete: Boolean, failure: Option[String], cause: Option[Throwable] = None)

extension [G <: Decider](model: Model[G, ?]) {

  /**
    * Explores one instance of each aggregate of the model, up to about `maxStates` states of each.
    */
  inline def explore(maxStates: Int): List[Exploration] = ${ Explorer.model[G]('maxStates) }

  /**
    * Explores up to about 2,000,000 states of each aggregate of the model.
    */
  inline def explore(): List[Exploration] = model.explore(2000000)

  /**
    * Explores up to about `maxStates` states of each aggregate of the model and prints what it reached. It fails if a
    * rule breaks or a command throws, with the shortest sequence of commands that leads to it. An exploration that stops
    * at the limit prints a warning and doesn't fail, since the states of many aggregates have no end, such as those of a
    * balance.
    */
  inline def check(maxStates: Int): Unit = Explorer.check(model.explore(maxStates))

  /**
    * Checks up to about 2,000,000 states of each aggregate of the model.
    */
  inline def check(): Unit = model.check(2000000)
}

extension (aggregate: Decider) {

  /**
    * Explores one instance of `aggregate`, whose id is the first sample of its type. It sends every sample command with
    * every sample context to each state that it reaches, and checks the invariants on each state, each accepted command
    * and each event.
    *
    * It only reaches the states that the [[Sample]]s lead to, so a rule may still break with other values. Each command
    * reads 1970-01-01T00:00:00Z as `now`, so test the rules that depend on time with the `advance` of a
    * [[TestRuntime]].
    *
    * It ends once no command leads to a new state. It stops before that once it has reached more than `maxStates`
    * states, and the summary then has a warning. A state that keeps a list of what it was sent can reach that many
    * quickly. With fewer samples, the exploration goes further. A higher `maxStates` takes more time and memory.
    *
    * It uses all the processors, so several threads run the commands and the invariants at once.
    */
  inline def explore(maxStates: Int = 2000000): Exploration =
    Explorer.explore(aggregate)(
      Sample.of[aggregate.Id].first,
      Sample.of[aggregate.AnyCommand].values,
      Sample.of[aggregate.Context].values,
      maxStates
    )

  /**
    * Explores `aggregate` and prints what it reached. It fails if a rule breaks or a command throws, with the shortest
    * sequence of commands that leads to it. An exploration that stops at the limit prints a warning and doesn't fail.
    */
  inline def check(maxStates: Int = 2000000): Unit = Explorer.check(List(aggregate.explore(maxStates)))
}
