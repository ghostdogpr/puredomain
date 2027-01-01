package shop

import java.time.Instant

import puredomain.*

final case class Purchase(payment: String, customer: Customer)

object Delivery extends StateMachine[OrderId, User] {
  enum State {
    case Waiting
    case Ready(purchase: Purchase)
    case Packed(purchase: Purchase, parcels: Int)
    case Shipped(purchase: Purchase, parcels: Int, tracking: String)
    case Received(purchase: Purchase, at: Instant)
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
    case Prepare(purchase: Purchase)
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
    case Waiting => {
      case Prepare(purchase) =>
        mustBeWarehouse
        Ready(purchase)
    }

    case Ready(purchase) => {
      case Pack(parcels)  =>
        mustBeWarehouse
        ensure(parcels > 0, NoParcels)
        Packed(purchase, parcels)
      case Cancel(reason) => cancel(purchase, reason)
    }

    case Packed(purchase, parcels) => {
      case Ship(tracking) =>
        mustBeWarehouse
        Shipped(purchase, parcels, tracking)
      case Cancel(reason) => cancel(purchase, reason)
    }

    case Shipped(purchase, _, tracking) => {
      case Receive    =>
        mustBe(purchase.customer)
        Received(purchase, now)
      case ReportLost =>
        mustBeWarehouse
        emit(Event.Lost(purchase.payment))
        Lost(tracking)
    }

    case Received(purchase, at) => {
      case Return =>
        mustBe(purchase.customer)
        ensure(now < at + 14.days, TooLate)
        emit(Event.Returned(purchase.payment))
        Returned
    }
  }

  private def mustBeWarehouse: Rule[Error] =
    ensure(context == Warehouse, WarehouseOnly)

  private def mustBe(customer: Customer): Rule[Error] =
    ensure(context == customer, NotYourDelivery)

  private def cancel(purchase: Purchase, reason: String): Decide[Error, Cancelled] = {
    mustBeWarehouse
    emit(Event.Cancelled(purchase.payment))
    Cancelled(reason)
  }

  override val invariants = List(
    onState("a packed delivery has parcels") { case Packed(_, parcels) => parcels > 0 },
    onTransition("a delivery is received and returned by its customer, and the warehouse does the rest") {
      case (Shipped(purchase, _, _), Receive, _) => context == purchase.customer
      case (Received(purchase, _), Return, _)    => context == purchase.customer
      case _                                     => context == Warehouse
    },
    onTransition("a received delivery records who received it and when") {
      case (_, Receive, Received(purchase, at)) => purchase.customer == context && at == now
    },
    onCommand("a delivery that is cancelled, lost or returned is refunded once") { case Cancel(_) | ReportLost | Return => events.size == 1 }
  )

  def status(order: OrderId): Query[Nothing, State] = query(order)(state)
}
