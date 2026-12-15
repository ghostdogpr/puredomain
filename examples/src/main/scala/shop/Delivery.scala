package shop

import purelogic.*

import crucible.StateMachine

/**
  * The delivery of a checked-out order. It is packed, shipped and received, or cancelled before it ships, or lost by the
  * carrier.
  */
object Delivery extends StateMachine[OrderId, Customer] {
  enum State {
    case Waiting
    case Packed(parcels: Int)
    case Shipped(parcels: Int, tracking: String)
    case Received(by: Customer)
    case Cancelled(reason: String)
    case Lost(tracking: String)
  }

  enum Error {
    case NoParcels
  }

  enum Command {
    case Pack(parcels: Int)
    case Ship(tracking: String)
    case Receive
    case ReportLost
    case Cancel(reason: String)
  }

  import Command.*
  import Error.*
  import State.*

  val machine = states(Waiting) {
    case Waiting              => {
      case Pack(parcels) =>
        ensure(parcels > 0, NoParcels)
        Packed(parcels)
    }
    case Packed(parcels)      => {
      case Ship(tracking) => Shipped(parcels, tracking)
    }
    case Waiting | Packed(_)  => {
      case Cancel(reason) => Cancelled(reason)
    }
    case Shipped(_, tracking) => {
      case Receive    => Received(context)
      case ReportLost => Lost(tracking)
    }
  }

  override val invariants = List(
    invariant("a packed delivery has parcels") { case Packed(parcels) => parcels > 0 },
    stepInvariant("a received delivery records who received it") { case Step(_, Receive, Received(by), customer) => by == customer }
  )

  def hasArrived(order: Id): Query[Nothing, Boolean] = query(order) {
    get match {
      case Received(_) => true
      case _           => false
    }
  }
}
