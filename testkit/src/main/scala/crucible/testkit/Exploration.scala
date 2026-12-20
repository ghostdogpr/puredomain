package crucible.testkit

import crucible.{Decider, Model}
import crucible.testkit.internal.Explorer

/**
  * What exploring one instance of an aggregate or a state machine found: a line that sums up the states that the samples
  * reached, with the states and transitions of a state machine that they never reached, and the shortest sequence of
  * commands that breaks a rule or throws, if one does. A rule that no sample breaks may still break with other values.
  * Several transitions of one command between the same two states count as one, whatever their conditions, and one that only
  * rejects isn't counted.
  */
final case class Exploration(summary: String, failure: Option[String], cause: Option[Throwable] = None)

extension [G <: Decider](model: Model[G, ?]) {

  /**
    * Explores one instance of each aggregate and state machine of the model, as `explore` does on one, up to `upTo`
    * commands, with the states that the [[Sample]]s lead to.
    */
  inline def explore(upTo: Int): List[Exploration] = ${ Explorer.model[G]('upTo) }

  /**
    * Explores each aggregate and state machine of the model up to 8 commands.
    */
  inline def explore(): List[Exploration] = model.explore(8)

  /**
    * Explores each aggregate and state machine of the model up to `upTo` commands, as `explore` does, prints what the
    * samples reached, and fails with the shortest sequences of commands that break a rule or throw.
    */
  inline def check(upTo: Int): Unit = Explorer.check(model.explore(upTo))

  /**
    * Checks the model up to 8 commands.
    */
  inline def check(): Unit = model.check(8)
}

extension (aggregate: Decider) {

  /**
    * Explores one instance of `aggregate`, whose id is the first sample of its ids, from its initial state, breadth
    * first: each sample command, sent by each sample of its context, up to `upTo` commands. It checks the invariants on
    * every state, every accepted command and the events it emits. It only reaches the states that the [[Sample]]s lead to,
    * and a case class has at most 64 combinations of samples. Each command reads the same time as `now`,
    * 1970-01-01T00:00:00Z, so test the rules that depend on time passing with the `advance` of a [[TestRuntime]].
    *
    * It stops once it has reached 1,000,000 states, and the summary then says after how many commands. A state that keeps a
    * list of what it was sent, such as the lines of an order, can reach that many within 8 commands, and fewer samples let
    * the exploration go further.
    */
  inline def explore(upTo: Int = 8): Exploration =
    Explorer.explore(aggregate)(
      Sample.of[aggregate.Id].first,
      Sample.of[aggregate.AnyCommand].values,
      Sample.of[aggregate.Context].values,
      upTo
    )

  /**
    * Explores `aggregate` as `explore` does, prints what the samples reached, and fails with the shortest sequence of
    * commands that breaks a rule or throws.
    */
  inline def check(upTo: Int = 8): Unit = Explorer.check(List(aggregate.explore(upTo)))
}
