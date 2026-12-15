package crucible.testkit

import crucible.{Decider, Model}
import crucible.testkit.internal.Explorer

/**
  * What exploring one aggregate or state machine found: a line that sums it up, with the states and transitions of a
  * state machine that it never reached, and the shortest sequence of commands that breaks a rule, if one does.
  */
final case class Exploration(summary: String, failure: Option[String])

extension [C, G <: Model.Member[C]](model: Model[C, G, ?]) {

  /**
    * Explores each aggregate and state machine of the model, as `explore` does on one, up to `upTo` commands.
    */
  inline def explore(upTo: Int): List[Exploration] = ${ Explorer.model[G]('upTo) }

  /**
    * Explores each aggregate and state machine of the model up to 8 commands.
    */
  inline def explore(): List[Exploration] = model.explore(8)

  /**
    * Explores each aggregate and state machine of the model up to `upTo` commands, prints what it reached, and fails
    * with the shortest sequences of commands that break a rule.
    */
  inline def check(upTo: Int): Unit = Explorer.check(model.explore(upTo))

  /**
    * Checks the model up to 8 commands.
    */
  inline def check(): Unit = model.check(8)
}

extension (aggregate: Decider) {

  /**
    * Explores the instance of `aggregate` whose id is the first sample of its ids, from its initial state, breadth
    * first: each sample command, sent by each sample of its context, up to `upTo` commands. It checks the invariants on
    * every state and the step invariants on every accepted command.
    */
  inline def explore(upTo: Int = 8): Exploration =
    Explorer.explore(aggregate)(
      Sample.of[aggregate.Id].first,
      Sample.of[aggregate.AnyCommand].values,
      Sample.callers[aggregate.Context].values,
      upTo
    )

  /**
    * Explores `aggregate` as `explore` does, prints what it reached, and fails with the shortest sequence of commands that
    * breaks a rule.
    */
  inline def check(upTo: Int = 8): Unit = Explorer.check(List(aggregate.explore(upTo)))
}
