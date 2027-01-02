package shop.app

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import shop.*
import sttp.model.StatusCode
import sttp.tapir.*
import sttp.tapir.json.jsoniter.jsonBody

import puredomain.runtime.IdReuse

object Endpoints {
  import Body.{nameOf, given}

  // Tapir only needs a schema to document a body, and this API has no documentation.
  private def json[A: JsonValueCodec]: EndpointIO.Body[String, A] = jsonBody(using summon, Schema.any)

  val failure: EndpointOutput[String] = json[Body.Failure].map(_.error)(Body.Failure(_))

  // A real shop would find the customer from a session or a token.
  private val route = endpoint.in(header[String]("Customer").map(Customer(_))(_.name)).errorOut(statusCode.and(failure))
  private val order = path[String].map(OrderId(_))(_.value)

  private val userRoute = route.mapIn[User] {
    case Customer("warehouse") => Warehouse
    case customer              => customer
  } {
    case Warehouse          => Customer("warehouse")
    case customer: Customer => customer
  }

  val restock  = route.post.in("items" / path[String] / "restock").in(json[Body.Restock]).out(json[Body.Item])
  val item     = route.get.in("items" / path[String]).out(json[Body.Item])
  val sales    = route.get.in("items" / path[String] / "sales").out(json[Sales.Item])
  val addItem  = route.post.in("orders" / order / "items").in(json[Body.AddItem]).out(json[Body.Line])
  val checkOut = route.post.in("orders" / order / "checkout").in(header[String]("Idempotency-Key")).out(json[Body.Receipt])
  val summary  = route.get.in("orders" / order).out(json[Body.Summary])
  val deliver  = userRoute.patch.in("orders" / order / "delivery").in(json[Body.Delivery]).out(statusCode(StatusCode.NoContent))

  final case class UnknownItem(sku: String)
  final case class UnknownOrder(order: OrderId)

  type Rejection = UnknownItem | UnknownOrder | Inventory.InvalidQuantity | Order.InvalidQuantity | Order.CheckoutError | Delivery.NotAllowed |
    Delivery.Error

  def explain(problem: Rejection | IdReuse): (StatusCode, String) = problem match {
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
    case Delivery.Error.NotYourDelivery         => (StatusCode.Forbidden, "This delivery belongs to another customer.")
    case Delivery.Error.WarehouseOnly           => (StatusCode.Forbidden, "Only the warehouse can make this change.")
    case Order.CheckedOut(order)                => (StatusCode.Conflict, s"Order ${order.value} is already checked out.")
    case Order.EmptyOrder(order)                => (StatusCode.Conflict, s"Order ${order.value} has no items.")
    case Delivery.Error.TooLate                 => (StatusCode.Conflict, "The delivery was received too long ago, so it can't be returned.")
    case Delivery.NotAllowed(state, _)          =>
      (StatusCode.Conflict, s"The delivery is ${nameOf(state)}, so this change isn't possible.")
  }
}
