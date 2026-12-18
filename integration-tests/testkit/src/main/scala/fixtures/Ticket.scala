package fixtures

import crucible.*

final case class Agent(name: String)

/**
  * A support ticket that only its assigned agent can close. Close is shared by both states through a case that names
  * them both, and checks the agent with a rule.
  */
object Ticket extends StateMachine[Int, Agent] {
  enum State {
    case Open
    case Assigned(agent: String)
    case Closed(ticket: Int, by: String)
  }

  enum Error {
    case AlreadyAssigned(agent: String)
    case NotAssignee(ticket: Int, agent: String)
  }

  enum Command {
    case Assign(agent: String)
    case Close
  }

  import Command.*
  import Error.*
  import State.*

  val machine = states(Open) {
    case Open | Assigned(_) => {
      case Close =>
        mustBeAssignee
        Closed(id, context.name)
    }
    case Open               => {
      case Assign(agent) if agent.nonEmpty => Assigned(agent)
    }
    case Assigned(agent)    => {
      case Assign(other) =>
        ensureNot(other == agent, AlreadyAssigned(agent))
        Assigned(other)
    }
  }

  // An enum case has the enum's type, so a rule that rejects with one case names the case's type.
  private def mustBeAssignee: Rule[NotAssignee] = state match {
    case Assigned(agent) => ensure[NotAssignee](agent == context.name, NotAssignee(id, context.name))
    case _               => ()
  }
}

val Helpdesk = Model[Agent](Ticket)
