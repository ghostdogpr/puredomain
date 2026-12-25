package shop

import java.time.Instant

import puredomain.*

object Delivery extends StateMachine[OrderId, User] {
  enum State {
    case Waiting
    case Ready(payment: String, customer: Customer)
    case Packed(payment: String, customer: Customer, parcels: Int)
    case Shipped(
      payment: String,
      customer: Customer,
      parcels: Int,
      tracking: String
    )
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
    case WarehouseOnly
    case NotYourDelivery
    case NoParcels
    case TooLate
  }

  enum Command {
    case Prepare(payment: String, customer: Customer)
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
    case Waiting                                 => {
      case Prepare(payment, customer) =>
        mustBeWarehouse
        Ready(payment, customer)
    }
    case Ready(payment, customer)                => {
      case Pack(parcels)  =>
        mustBeWarehouse
        ensure(parcels > 0, NoParcels)
        Packed(payment, customer, parcels)
      case Cancel(reason) =>
        mustBeWarehouse
        emit(Event.Cancelled(payment))
        Cancelled(reason)
    }
    case Packed(payment, customer, parcels)      => {
      case Ship(tracking) =>
        mustBeWarehouse
        Shipped(payment, customer, parcels, tracking)
      case Cancel(reason) =>
        mustBeWarehouse
        emit(Event.Cancelled(payment))
        Cancelled(reason)
    }
    case Shipped(payment, customer, _, tracking) => {
      case Receive    =>
        mustBe(customer)
        Received(payment, customer, now)
      case ReportLost =>
        mustBeWarehouse
        emit(Event.Lost(payment))
        Lost(tracking)
    }
    case Received(payment, by, at)               => {
      case Return =>
        mustBe(by)
        ensure(now.isBefore(at + 14.days), TooLate)
        emit(Event.Returned(payment))
        Returned
    }
  }

  // Inline, so that the diagram only shows the rejection of each rule.
  private inline def mustBeWarehouse: Rule[Error]            = ensure(context == Warehouse, WarehouseOnly)
  private inline def mustBe(customer: Customer): Rule[Error] = ensure(context == customer, NotYourDelivery)

  override val invariants = List(
    onState("a packed delivery has parcels") { case Packed(_, _, parcels) => parcels > 0 },
    onCommand("a delivery is received and returned by its customer, and the warehouse does the rest") {
      case Receive | Return =>
        before match {
          case Shipped(_, customer, _, _) => context == customer
          case Received(_, by, _)         => context == by
          case _                          => false
        }
      case _                => context == Warehouse
    },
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
