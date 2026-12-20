package shop.app

import shop.*
import sttp.model.StatusCode
import sttp.shared.Identity
import sttp.tapir.*
import sttp.tapir.json.jsoniter.jsonBody
import sttp.tapir.server.ServerEndpoint

import crucible.runtime.*

/**
  * The HTTP API of the shop, which calls the runtime.
  */
object ShopRoutes {
  import Body.{amount, given}

  def apply(shop: Runtime[Shop.type]): List[ServerEndpoint[Any, Identity]] = List(
    route.post.in("items" / path[String] / "restock").in(jsonBody[Body.Restock]).out(jsonBody[Body.Item]).answer { (_, sku, body) =>
      val product = find(sku)
      val stock   = shop.send(Inventory(product.sku, Inventory.Command.Restock(body.quantity)))
      Body.Item(sku, amount(product.price), stock)
    },
    route.get.in("items" / path[String]).out(jsonBody[Body.Item]).answer { (_, sku) =>
      val product = find(sku)
      Body.Item(sku, amount(product.price), shop.query(Inventory.stock(product.sku)))
    },
    route.get.in("items" / path[String] / "sales").out(jsonBody[Sales.Item]).answer { (_, sku) =>
      shop.read(Sales(find(sku).sku))
    },
    route.post.in("orders" / order / "items").in(jsonBody[Body.AddItem]).out(jsonBody[Body.Line]).answer { (customer, order, body) =>
      val product  = find(body.sku)
      val quantity = shop.send(Order(order, Order.Command.AddItem(product.sku, body.quantity, product.price)), customer)
      Body.Line(body.sku, quantity, amount(product.price))
    },
    route.post.in("orders" / order / "checkout").in(header[String]("Idempotency-Key")).out(jsonBody[Body.Receipt]).answer { (customer, order, key) =>
      val receipt = shop.send(Order(order, Order.Command.CheckOut), customer, id = key)
      Body.Receipt(order.value, receipt.customer.name, Body.lines(receipt.items), amount(receipt.total))
    },
    route.get.in("orders" / order).out(jsonBody[Body.Summary]).answer { (customer, order) =>
      val summary           = shop.query(Order.summary(order), customer)
      if (summary.items.isEmpty) Abort.fail(UnknownOrder(order))
      val (payment, reason) = summary.status match {
        case Order.Status.Open | Order.Status.Placed => (None, None)
        case Order.Status.Paid(payment)              => (Some(payment), None)
        case Order.Status.Cancelled(reason)          => (None, Some(reason))
      }
      val delivery          = payment.map(_ => nameOf(shop.query(Delivery.status(order), customer)))
      Body.Summary(order.value, nameOf(summary.status), payment, reason, Body.lines(summary.items), amount(summary.total), delivery)
    },
    route.patch.in("orders" / order / "delivery").in(jsonBody[Body.Delivery]).out(statusCode(StatusCode.NoContent)).answer { (customer, order, body) =>
      shop.send(Delivery(order, body.command), customer)
    }
  )

  val failure: EndpointOutput[String] = jsonBody[Body.Failure].map(_.error)(Body.Failure(_))

  final case class UnknownItem(sku: String)
  final case class UnknownOrder(order: OrderId)

  type Rejection = UnknownItem | UnknownOrder | Inventory.InvalidQuantity | Order.InvalidQuantity | Order.CheckoutError | Delivery.NotAllowed |
    Delivery.Error | IdReuse

  // A real shop would find the customer from a session or a token.
  private val route = endpoint.in(header[String]("Customer").map(Customer(_))(_.name)).errorOut(statusCode.and(failure))
  private val order = path[String].map(OrderId(_))(_.value)

  private def find(sku: String)(using Abort[UnknownItem]): Product = Catalog.find(sku).getOrElse(Abort.fail(UnknownItem(sku)))

  private def nameOf(state: Order.Status | Delivery.State): String = state.productPrefix.toLowerCase

  extension [I, O](endpoint: PublicEndpoint[I, (StatusCode, String), O, Any]) {
    private def answer(logic: I => Abort[Rejection] ?=> O): ServerEndpoint[Any, Identity] =
      endpoint.handle(input => Abort[Rejection, O](logic(input)).left.map(explain))
  }

  private def explain(rejection: Rejection): (StatusCode, String) = rejection match {
    case UnknownItem(sku)                       => (StatusCode.NotFound, s"The shop doesn't sell $sku.")
    case UnknownOrder(order)                    => (StatusCode.NotFound, s"There is no order ${order.value}.")
    case Inventory.InvalidQuantity(_, quantity) =>
      (
        StatusCode.UnprocessableEntity,
        s"$quantity can't be added: a restock adds between 1 and ${Inventory.MaxRestock}, and the shop holds at most ${Inventory.MaxTotal} of an item."
      )
    case Order.InvalidQuantity(_, quantity)     =>
      (StatusCode.UnprocessableEntity, s"$quantity can't be added: an order holds between 1 and ${Order.MaxQuantity} of each item.")
    case Delivery.Error.NoParcels               => (StatusCode.UnprocessableEntity, "A delivery needs at least one parcel.")
    case IdReuse(_, _, key)                     => (StatusCode.UnprocessableEntity, s"The idempotency key $key was used for another request.")
    case Order.NotYourOrder(order)              => (StatusCode.Forbidden, s"Order ${order.value} belongs to another customer.")
    case Order.CheckedOut(order)                => (StatusCode.Conflict, s"Order ${order.value} is already checked out.")
    case Order.EmptyOrder(order)                => (StatusCode.Conflict, s"Order ${order.value} has no items.")
    case Delivery.Error.TooLate                 => (StatusCode.Conflict, "The delivery was received too long ago, so it can't be returned.")
    case Delivery.NotAllowed(state, _)          =>
      (StatusCode.Conflict, s"The delivery is ${nameOf(state)}, so this change isn't possible.")
  }
}
