package fixtures

import puredomain.*

final case class Agent(name: String)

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

  // An enum case has the type of the enum, so a rule that rejects with one case names the type of the case.
  private def mustBeAssignee: Rule[NotAssignee] = state match {
    case Assigned(agent) => ensure[NotAssignee](agent == context.name, NotAssignee(id, context.name))
    case _               => ()
  }

  val all = queryAll(state)

  val assignedTo = queryAllBy(state match {
    case Assigned(agent) => Some(agent)
    case _               => None
  })(state)

  override val invariants = List(
    onTransition("a ticket is reassigned by its assignee") {
      case (Assigned(agent), Assign(_), Assigned(other)) if other != agent => context.name == agent
    }
  )
}

val Helpdesk = Model(Ticket)
