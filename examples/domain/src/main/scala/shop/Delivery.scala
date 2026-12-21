package shop

import java.time.Instant

import crucible.*

object Delivery extends StateMachine[OrderId, Customer] {
  enum State {
    case Waiting
    case Ready(payment: String)
    case Packed(payment: String, parcels: Int)
    case Shipped(payment: String, parcels: Int, tracking: String)
    case Received(payment: String, by: Customer, at: Instant)
    case Returned
    case Cancelled(reason: String)
    case Lost(tracking: String)
  }

  enum Event {
    case Cancelled(payment: String)
    case Lost(payment: String)
    case Returned(payment: String)
  }

  enum Error {
    case NoParcels
    case TooLate
  }

  enum Command {
    case Prepare(payment: String)
    case Pack(parcels: Int)
    case Ship(tracking: String)
    case Receive
    case Return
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
      case Receive    => Received(payment, context, now)
      case ReportLost =>
        emit(Event.Lost(payment))
        Lost(tracking)
    }
    case Received(payment, _, at)      => {
      case Return =>
        ensure(now.isBefore(at + 14.days), TooLate)
        emit(Event.Returned(payment))
        Returned
    }
  }

  override val invariants = List(
    onState("a packed delivery has parcels") { case Packed(_, parcels) => parcels > 0 },
    onCommand("a received delivery records who received it and when") {
      case Receive =>
        after match {
          case Received(_, by, at) => by == context && at == now
          case _                   => false
        }
    },
    onCommand("a delivery that is cancelled, lost or returned is refunded once") { case Cancel(_) | ReportLost | Return => events.size == 1 }
  )

  def status(order: Id): Query[Nothing, State] = query(order)(state)
}
