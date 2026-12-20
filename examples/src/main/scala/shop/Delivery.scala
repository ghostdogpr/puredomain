package shop

import crucible.*

/**
  * The delivery of an order.
  */
object Delivery extends StateMachine[OrderId, Customer] {
  enum State {
    case Waiting
    case Ready(payment: String)
    case Packed(payment: String, parcels: Int)
    case Shipped(payment: String, parcels: Int, tracking: String)
    case Received(by: Customer)
    case Cancelled(reason: String)
    case Lost(tracking: String)
  }

  enum Event {
    case Cancelled(payment: String)
    case Lost(payment: String)
  }

  enum Error {
    case NoParcels
  }

  enum Command {
    case Prepare(payment: String)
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
    case Waiting                       => {
      case Prepare(payment) => Ready(payment)
    }
    case Ready(payment)                => {
      case Pack(parcels)  =>
        ensure(parcels > 0, NoParcels)
        Packed(payment, parcels)
      case Cancel(reason) =>
        emit(Event.Cancelled(payment))
        Cancelled(reason)
    }
    case Packed(payment, parcels)      => {
      case Ship(tracking) => Shipped(payment, parcels, tracking)
      case Cancel(reason) =>
        emit(Event.Cancelled(payment))
        Cancelled(reason)
    }
    case Shipped(payment, _, tracking) => {
      case Receive    => Received(context)
      case ReportLost =>
        emit(Event.Lost(payment))
        Lost(tracking)
    }
  }

  override val invariants = List(
    onState("a packed delivery has parcels") { case Packed(_, parcels) => parcels > 0 },
    onCommand("a received delivery records who received it") { case Receive => after == Received(context) }
  )

  def status(order: Id): Query[Nothing, State] = query(order)(state)
}
