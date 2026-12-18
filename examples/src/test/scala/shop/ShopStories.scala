package shop

import crucible.*
import crucible.testkit.*

final class FakePayments(outcome: Payment = Payment.Charged("p-1")) extends Payments {
  var isDown                                                             = false
  def charge(order: OrderId, customer: Customer)(using CallKey): Payment =
    if (isDown) throw new IllegalStateException("the bank is down") else outcome
}

class ShopStories extends munit.FunSuite {
  private val ann   = Customer("ann")
  private val bob   = Customer("bob")
  private val tea   = Sku("tea")
  private val mug   = Sku("mug")
  private val order = OrderId("42")

  private def openShop(payments: Payments = FakePayments()) = TestRuntime(Shop, payments)

  test("ann reserves the items she orders, changes her mind about one and checks out") {
    import Inventory.Command.{Reserve, Restock}
    import Order.Command.{AddItem, CheckOut, RemoveItem}
    val shop = openShop()
    assertEquals(shop.send(Inventory(tea, Restock(20)), ann), Right(20))
    assertEquals(shop.send(Inventory(mug, Restock(5)), ann), Right(5))

    assertEquals(shop.send(Inventory(tea, Reserve(3)), ann), Right(17))
    assertEquals(shop.send(Order(order, AddItem(tea, 3)), ann), Right(3))
    assertEquals(shop.send(Inventory(mug, Reserve(1)), ann), Right(4))
    assertEquals(shop.send(Order(order, AddItem(mug, 1)), ann), Right(1))
    assertEquals(shop.query(Order.items(order), ann), Right(Map(tea -> 3, mug -> 1)))

    assertEquals(shop.send(Order(order, RemoveItem(mug)), ann), Right(()))
    assertEquals(shop.send(Inventory(mug, Restock(1)), ann), Right(5))

    assertEquals(shop.send(Order(order, CheckOut), ann), Right(Order.Receipt(order, ann, Map(tea -> 3))))
    assertEquals(shop.send(Order(order, AddItem(tea, 1)), ann), Left(Order.CheckedOut(order)))
  }

  test("checking out ann's order places it with her items, which inspect shows before she checks out") {
    import Order.Command.{AddItem, CheckOut}
    val shop = openShop()
    shop.send(Order(order, AddItem(tea, 3)), ann)
    assertEquals(shop.inspect(Order(order, CheckOut), ann).events, Vector(Order.Event.Placed(ann, Map(tea -> 3))))
  }

  test("the sales of tea count what ann reserves and what she pays for") {
    import Inventory.Command.{Reserve, Restock}
    import Order.Command.{AddItem, CheckOut}
    val shop = openShop()
    shop.send(Inventory(tea, Restock(20)), ann)
    shop.send(Inventory(tea, Reserve(3)), ann)
    shop.send(Order(order, AddItem(tea, 3)), ann)
    assertEquals(shop.read(Sales(tea)), Sales.Item(reserved = 3, sold = 0))

    shop.send(Order(order, CheckOut), ann)
    assertEquals(shop.read(Sales(tea)), Sales.Item(reserved = 3, sold = 3))
    assertEquals(shop.read(Sales(mug)), Sales.Item(reserved = 0, sold = 0))
  }

  test("ann can't check out an order without items, even one she emptied, and bob can't check out hers") {
    import Order.Command.{AddItem, CheckOut, RemoveItem}
    val shop = openShop()
    assertEquals(shop.send(Order(order, CheckOut), ann), Left(Order.EmptyOrder(order)))
    shop.send(Order(order, AddItem(tea, 1)), ann)
    shop.send(Order(order, RemoveItem(tea)), ann)
    assertEquals(shop.send(Order(order, CheckOut), bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.send(Order(order, CheckOut), ann), Left(Order.EmptyOrder(order)))
  }

  test("ann can't add an item in a quantity that isn't positive, so the order stays empty and bob can still start it") {
    import Order.Command.{AddItem, CheckOut}
    val shop = openShop()
    assertEquals(shop.send(Order(order, AddItem(tea, 0)), ann), Left(Order.InvalidQuantity(tea, 0)))
    assertEquals(shop.send(Order(order, AddItem(tea, -2)), ann), Left(Order.InvalidQuantity(tea, -2)))
    assertEquals(shop.send(Order(order, CheckOut), ann), Left(Order.EmptyOrder(order)))
    assertEquals(shop.send(Order(order, AddItem(mug, 1)), bob), Right(1))
  }

  test("bob can neither change nor read the order that ann started") {
    val shop = openShop()
    shop.send(Order(order, Order.Command.AddItem(tea, 2)), ann)
    assertEquals(shop.send(Order(order, Order.Command.AddItem(mug, 1)), bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.send(Order(order, Order.Command.CheckOut), bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.query(Order.items(order), bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.query(Order.items(order), ann), Right(Map(tea -> 2)))
  }

  test("bob can't reserve more mugs than are in stock, and orders what is left") {
    val shop = openShop()
    shop.send(Inventory(mug, Inventory.Command.Restock(2)), ann)
    assertEquals(shop.send(Inventory(mug, Inventory.Command.Reserve(3)), bob), Left(Inventory.OutOfStock(mug, 2)))
    assertEquals(shop.query(Inventory.stock(mug), bob), Right(2))
    assertEquals(shop.send(Inventory(mug, Inventory.Command.Reserve(2)), bob), Right(0))
    assertEquals(shop.send(Order(OrderId("43"), Order.Command.AddItem(mug, 2)), bob), Right(2))
  }

  test("bob sees what reserving the last mug would do before he reserves it, and can't reserve a negative quantity") {
    val shop = openShop()
    shop.send(Inventory(mug, Inventory.Command.Restock(1)), ann)
    assertEquals(
      shop.inspect(Inventory(mug, Inventory.Command.Reserve(1)), bob),
      Inspection(Inventory.State(1), Right(0), Inventory.State(0), Vector(Inventory.Event.Reserved(1)))
    )
    assertEquals(shop.query(Inventory.stock(mug), bob), Right(1))
    assertEquals(shop.send(Inventory(mug, Inventory.Command.Reserve(-1)), bob), Left(Inventory.InvalidQuantity(mug, -1)))
  }

  test("ann's order is paid when she checks it out, so it isn't cancelled later, and a command she sends twice with the same id counts once") {
    import Order.Command.{AddItem, CheckOut}
    val shop    = openShop()
    assertEquals(shop.send(Order(order, AddItem(tea, 1)), ann, id = "req-7"), Right(1))
    assertEquals(shop.send(Order(order, AddItem(tea, 1)), ann, id = "req-7"), Right(1))
    val receipt = Order.Receipt(order, ann, Map(tea -> 1))
    assertEquals(shop.send(Order(order, CheckOut), ann, id = "req-8"), Right(receipt))
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Paid("p-1")))
    assertEquals(shop.send(Order(order, CheckOut), ann, id = "req-8"), Right(receipt))

    shop.advance(30.minutes)
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Paid("p-1")))
  }

  test("ann's order is cancelled when her card is declined") {
    import Order.Command.{AddItem, CheckOut}
    val shop = openShop(FakePayments(Payment.Declined("no funds")))
    shop.send(Order(order, AddItem(tea, 1)), ann)
    shop.send(Order(order, CheckOut), ann)
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Cancelled("no funds")))
    assertEquals(shop.read(Sales(tea)), Sales.Item(reserved = 0, sold = 0))

    shop.advance(30.minutes)
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Cancelled("no funds")))
  }

  test("ann's order is cancelled when it isn't paid within 30 minutes") {
    import Order.Command.{AddItem, CheckOut}
    val shop = openShop(FakePayments(Payment.Pending))
    shop.send(Order(order, AddItem(tea, 1)), ann)
    shop.send(Order(order, CheckOut), ann)
    shop.advance(29.minutes)
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Placed))
    shop.advance(1.minute)
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Cancelled("unpaid")))
  }

  test("ann's order waits while the bank is down for longer than Billing's retries, and is paid once the shop replays the charge") {
    import Order.Command.{AddItem, CheckOut}
    val payments = FakePayments()
    val shop     = openShop(payments)
    def status   = shop.query(Order.status(order), ann)
    shop.send(Order(order, AddItem(tea, 1)), ann)
    payments.isDown = true
    assertEquals(shop.send(Order(order, CheckOut), ann), Right(Order.Receipt(order, ann, Map(tea -> 1))))
    shop.advance(10.minutes)
    assertEquals(status, Right(Order.Status.Placed))

    payments.isDown = false
    assertEquals(shop.deadLetters.map(letter => (letter.policy, shop.replay(letter))), List("Billing" -> true))
    assertEquals(status, Right(Order.Status.Paid("p-1")))
  }

  test("ann's order is packed, shipped and received, and can't be cancelled once it is shipped") {
    import Delivery.Command.*, Delivery.State.*
    val shop = openShop()
    shop.send(Order(order, Order.Command.AddItem(tea, 2)), ann)
    assertEquals(shop.send(Order(order, Order.Command.CheckOut), ann), Right(Order.Receipt(order, ann, Map(tea -> 2))))

    assertEquals(shop.send(Delivery(order, Pack(0)), ann), Left(Delivery.Error.NoParcels))
    assertEquals(shop.send(Delivery(order, Pack(1)), ann), Right(()))
    assertEquals(shop.send(Delivery(order, Ship("XY123")), ann), Right(()))
    assertEquals(shop.query(Delivery.hasArrived(order), ann), Right(false))
    assertEquals(shop.send(Delivery(order, Cancel("too late")), ann), Left(Delivery.NotAllowed(Shipped(1, "XY123"), Cancel("too late"))))

    assertEquals(shop.send(Delivery(order, Receive), ann), Right(()))
    assertEquals(shop.query(Delivery.hasArrived(order), ann), Right(true))
  }

  test("a delivery is packed, shipped and received, or cancelled or lost") {
    assertEquals(
      Delivery.mermaid,
      """stateDiagram-v2
        |  direction LR
        |  [*] --> Waiting
        |  Waiting --> Packed : Pack / ✗ NoParcels
        |  Packed --> Shipped : Ship
        |  Waiting --> Cancelled : Cancel
        |  Packed --> Cancelled : Cancel
        |  Shipped --> Received : Receive
        |  Shipped --> Lost : ReportLost
        |  Received --> [*]
        |  Cancelled --> [*]
        |  Lost --> [*]""".stripMargin
    )
  }
}
