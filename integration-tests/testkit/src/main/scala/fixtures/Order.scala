package fixtures

import purelogic.*

import crucible.{Model, StateMachine}

final case class Item(sku: String, price: Int)

/**
  * An order that is placed, paid, shipped and delivered, or cancelled before it is paid, or refunded once paid. Refunds
  * add up, and the one that reaches the amount paid ends the order.
  */
object Order extends StateMachine[String, Any] {
  enum State {
    case Draft(items: List[Item])
    case Placed(items: List[Item], amount: Int)
    case Paid(items: List[Item], amount: Int, refunded: Int)
    case Shipped(amount: Int, tracking: String)
    case Delivered(amount: Int, tracking: String)
    case Cancelled(reason: String)
    case Refunded(amount: Int)
  }

  enum Error {
    case InvalidPrice(price: Int)
    case EmptyOrder
    case WrongAmount(expected: Int, paid: Int)
    case InvalidRefund(requested: Int, refundable: Int)
    case AlreadyShipped(tracking: String)
  }

  enum Command {
    case AddItem(item: Item)
    case Place
    case Pay(amount: Int)
    case Ship(tracking: String)
    case Deliver
    case Cancel(reason: String)
    case Refund(amount: Int)
  }

  case object NotShipped

  import Command.*
  import Error.*
  import State.*

  val machine = states(Draft(Nil)) {
    case Draft(items)                  => {
      case AddItem(item) => Draft(items :+ extractEither(priced(item)))
      case Place         =>
        ensure(items.nonEmpty, EmptyOrder)
        Placed(items, items.map(_.price).sum)
    }
    case Placed(items, amount)         => { case Pay(paid) => pay(items, amount, paid) }
    case Draft(_) | Placed(_, _)       => { case Cancel(reason) => Cancelled(reason) }
    case Paid(items, amount, refunded) => {
      case Ship(tracking) => Shipped(amount, tracking)
      case Refund(sum)    =>
        val total = refunded + sum
        ensure(sum > 0 && total <= amount, InvalidRefund(sum, amount - refunded))
        if (total == amount) Refunded(amount) else Paid(items, amount, total)
    }
    case Shipped(amount, tracking)     => {
      case Deliver   => Delivered(amount, tracking)
      case Cancel(_) => fail(AlreadyShipped(tracking))
    }
  }

  def tracking(order: Id): Query[NotShipped.type, String] = query(order) {
    get match {
      case Shipped(_, tracking)   => tracking
      case Delivered(_, tracking) => tracking
      case _                      => fail(NotShipped)
    }
  }

  // A rejection held in an Either shows in the graph as the cases of its left type.
  private def priced(item: Item): Either[InvalidPrice, Item] = if (item.price <= 0) Left(InvalidPrice(item.price)) else Right(item)

  // A helper's rejections show in the graph as the cases of the Abort it takes, and its targets as those of its type.
  private def pay(items: List[Item], amount: Int, paid: Int)(using abort: Abort[WrongAmount]): Paid = {
    abort.ensure(paid == amount, WrongAmount(amount, paid))
    Paid(items, amount, 0)
  }
}

val Orders = Model[Unit](Order)
