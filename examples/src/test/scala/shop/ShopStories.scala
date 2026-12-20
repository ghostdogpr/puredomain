package shop

import crucible.*
import crucible.testkit.*

final class FakePayments(outcome: OrderId => Payment = order => Payment.Charged(s"pay-${order.value}")) extends Payments {
  var isDown  = false
  var charges = List.empty[Money]
  var refunds = List.empty[String]

  def charge(order: OrderId, customer: Customer, amount: Money)(using CallKey): Payment =
    if (isDown) throw new IllegalStateException("the bank is down")
    else {
      charges = charges :+ amount
      outcome(order)
    }

  def refund(payment: String)(using CallKey): Unit = refunds = refunds :+ payment
}

class ShopStories extends munit.FunSuite {
  import Order.Command.{AddItem, CheckOut, RemoveItem}

  private val ann      = Customer("ann")
  private val bob      = Customer("bob")
  private val tea      = Sku("tea")
  private val mug      = Sku("mug")
  private val teaPrice = Money(450)
  private val mugPrice = Money(1200)
  private val order    = OrderId("42")

  private def openShop(payments: Payments = FakePayments()) = {
    val shop = TestRuntime(Shop, payments)
    shop.send(Inventory(tea, Inventory.Command.Restock(20)), ann)
    shop.send(Inventory(mug, Inventory.Command.Restock(5)), ann)
    shop
  }

  test("ann orders tea and a mug, changes her mind about the mug, checks out and is charged the total") {
    val payments = FakePayments()
    val shop     = openShop(payments)
    assertEquals(shop.send(Order(order, AddItem(tea, 2, teaPrice)), ann), Right(2))
    assertEquals(shop.send(Order(order, AddItem(mug, 1, mugPrice)), ann), Right(1))
    assertEquals(shop.send(Order(order, AddItem(tea, 1, teaPrice)), ann), Right(3))
    assertEquals(
      shop.query(Order.summary(order), ann),
      Right(Order.Summary(Map(tea -> Order.Line(3, teaPrice), mug -> Order.Line(1, mugPrice)), Money(2550), Order.Status.Open))
    )

    assertEquals(shop.send(Order(order, RemoveItem(mug)), ann), Right(()))
    val receipt = Order.Receipt(order, ann, Map(tea -> Order.Line(3, teaPrice)), Money(1350))
    assertEquals(shop.send(Order(order, CheckOut), ann), Right(receipt))
    assertEquals(payments.charges, List(Money(1350)))
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Paid("pay-42")))
    assertEquals(shop.send(Order(order, AddItem(tea, 1, teaPrice)), ann), Left(Order.CheckedOut(order)))
  }

  test("checking out ann's order places it with her items and their total, which inspect shows before she checks out") {
    val shop = openShop()
    shop.send(Order(order, AddItem(tea, 3, teaPrice)), ann)
    assertEquals(shop.inspect(Order(order, CheckOut), ann).events, Vector(Order.Event.Placed(ann, Map(tea -> 3), Money(1350))))
  }

  test("the teas of ann's order are reserved until she pays, then they are sold, and the sales of tea count both") {
    val payments = FakePayments()
    val shop     = openShop(payments)
    payments.isDown = true
    shop.send(Order(order, AddItem(tea, 3, teaPrice)), ann)
    shop.send(Order(order, CheckOut), ann)
    assertEquals(shop.read(Sales(tea)), Sales.Item(reserved = 3, sold = 0))
    assertEquals(shop.state(Inventory, tea), Inventory.State(17, Map(order -> 3)))

    payments.isDown = false
    shop.advance(1.second)
    assertEquals(shop.read(Sales(tea)), Sales.Item(reserved = 0, sold = 3))
    assertEquals(shop.state(Inventory, tea), Inventory.State(17, Map.empty))
    assertEquals(shop.read(Sales(mug)), Sales.Item(reserved = 0, sold = 0))
  }

  test("ann can't check out an order without items, even one she emptied, and bob can't check out hers") {
    val shop = openShop()
    assertEquals(shop.send(Order(order, CheckOut), ann), Left(Order.EmptyOrder(order)))
    shop.send(Order(order, AddItem(tea, 1, teaPrice)), ann)
    shop.send(Order(order, RemoveItem(tea)), ann)
    assertEquals(shop.send(Order(order, CheckOut), bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.send(Order(order, CheckOut), ann), Left(Order.EmptyOrder(order)))
  }

  test("ann can't add an item in a quantity that isn't positive, so the order stays empty and bob can still start it, with at most 100 of an item") {
    val shop = openShop()
    assertEquals(shop.send(Order(order, AddItem(tea, 0, teaPrice)), ann), Left(Order.InvalidQuantity(tea, 0)))
    assertEquals(shop.send(Order(order, AddItem(tea, -2, teaPrice)), ann), Left(Order.InvalidQuantity(tea, -2)))
    assertEquals(shop.send(Order(order, CheckOut), ann), Left(Order.EmptyOrder(order)))
    assertEquals(shop.send(Order(order, AddItem(mug, 98, mugPrice)), bob), Right(98))
    assertEquals(shop.send(Order(order, AddItem(mug, 3, mugPrice)), bob), Left(Order.InvalidQuantity(mug, 3)))
    assertEquals(shop.send(Order(order, AddItem(mug, Int.MaxValue, mugPrice)), bob), Left(Order.InvalidQuantity(mug, Int.MaxValue)))
    assertEquals(shop.send(Order(order, AddItem(mug, 2, mugPrice)), bob), Right(100))
  }

  test("bob can neither change nor read the order that ann started") {
    val shop = openShop()
    shop.send(Order(order, AddItem(tea, 2, teaPrice)), ann)
    assertEquals(shop.send(Order(order, AddItem(mug, 1, mugPrice)), bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.send(Order(order, CheckOut), bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.query(Order.summary(order), bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.query(Order.summary(order), ann).map(_.total), Right(Money(900)))
  }

  test("bob orders more mugs than are in stock, so his order is cancelled without a charge and his tea goes back to the stock") {
    val payments = FakePayments()
    val shop     = openShop(payments)
    shop.send(Order(order, AddItem(tea, 2, teaPrice)), bob)
    shop.send(Order(order, AddItem(mug, 6, mugPrice)), bob)
    shop.send(Order(order, CheckOut), bob)
    assertEquals(shop.query(Order.status(order), bob), Right(Order.Status.Cancelled("mug is out of stock")))
    assertEquals(payments.charges, Nil)
    assertEquals(shop.query(Inventory.stock(tea), bob), Right(20))
    assertEquals(shop.query(Inventory.stock(mug), bob), Right(5))
  }

  test(
    "the shop sees what reserving the last mugs would do before it reserves them, and can't reserve a negative quantity or hold more than 100,000"
  ) {
    import Inventory.Command.{Reserve, Restock}
    val shop = openShop()
    assertEquals(
      shop.inspect(Inventory(mug, Reserve(order, 5)), ann),
      Inspection(Inventory.State(5, Map.empty), Right(0), Inventory.State(0, Map(order -> 5)), Vector(Inventory.Event.Reserved(order, 5)))
    )
    assertEquals(shop.query(Inventory.stock(mug), ann), Right(5))
    assertEquals(shop.send(Inventory(mug, Reserve(order, -1)), ann), Left(Inventory.InvalidQuantity(mug, -1)))

    assertEquals(shop.send(Inventory(mug, Reserve(order, 5)), ann), Right(0))
    assertEquals(shop.send(Inventory(mug, Restock(10_001)), ann), Left(Inventory.InvalidQuantity(mug, 10_001)))
    (1 to 9).foreach(_ => shop.send(Inventory(mug, Restock(10_000)), ann))
    // The 5 mugs that are reserved count too.
    assertEquals(shop.send(Inventory(mug, Restock(9_996)), ann), Left(Inventory.InvalidQuantity(mug, 9_996)))
    assertEquals(shop.send(Inventory(mug, Restock(9_995)), ann), Right(99_995))
    shop.send(Inventory(mug, Inventory.Command.Release(order)), ann)
    assertEquals(shop.query(Inventory.stock(mug), ann), Right(100_000))
  }

  test("ann's order is paid when she checks it out, so it isn't cancelled later, and a command she sends twice with the same id counts once") {
    val shop    = openShop()
    assertEquals(shop.send(Order(order, AddItem(tea, 1, teaPrice)), ann, id = "req-7"), Right(1))
    assertEquals(shop.send(Order(order, AddItem(tea, 1, teaPrice)), ann, id = "req-7"), Right(1))
    val receipt = Order.Receipt(order, ann, Map(tea -> Order.Line(1, teaPrice)), teaPrice)
    assertEquals(shop.send(Order(order, CheckOut), ann, id = "req-8"), Right(receipt))
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Paid("pay-42")))
    assertEquals(shop.send(Order(order, CheckOut), ann, id = "req-8"), Right(receipt))

    shop.advance(30.minutes)
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Paid("pay-42")))
  }

  test("ann's order is cancelled when her card is declined") {
    val shop = openShop(FakePayments(_ => Payment.Declined("no funds")))
    shop.send(Order(order, AddItem(tea, 1, teaPrice)), ann)
    shop.send(Order(order, CheckOut), ann)
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Cancelled("no funds")))
    assertEquals(shop.read(Sales(tea)), Sales.Item(reserved = 0, sold = 0))

    shop.advance(30.minutes)
    assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Cancelled("no funds")))
  }

  test("ann's order waits while the bank is down for longer than the shop retries, and is paid once the shop replays the charge") {
    val payments = FakePayments()
    val shop     = openShop(payments)
    def status   = shop.query(Order.status(order), ann)
    shop.send(Order(order, AddItem(tea, 1, teaPrice)), ann)
    payments.isDown = true
    shop.send(Order(order, CheckOut), ann)
    shop.advance(10.minutes)
    assertEquals(status, Right(Order.Status.Placed))

    payments.isDown = false
    assertEquals(shop.deadLetters.map(letter => (letter.policy, shop.replay(letter))), List("Fulfillment" -> true))
    assertEquals(status, Right(Order.Status.Paid("pay-42")))
  }

  test("ann's order is cancelled when the bank is down for 30 minutes, so she is refunded when the shop replays the charge") {
    val payments = FakePayments()
    val shop     = openShop(payments)
    def status   = shop.query(Order.status(order), ann)
    def stock    = shop.query(Inventory.stock(tea), ann)
    shop.send(Order(order, AddItem(tea, 3, teaPrice)), ann)
    payments.isDown = true
    shop.send(Order(order, CheckOut), ann)
    shop.advance(29.minutes)
    assertEquals((status, stock), (Right(Order.Status.Placed), Right(17)))
    shop.advance(1.minute)
    assertEquals((status, stock), (Right(Order.Status.Cancelled("unpaid")), Right(20)))

    payments.isDown = false
    assertEquals(shop.deadLetters.map(letter => (letter.policy, shop.replay(letter))), List("Fulfillment" -> true))
    assertEquals((payments.charges, payments.refunds), (List(Money(1350)), List("pay-42")))
    assertEquals((status, stock), (Right(Order.Status.Cancelled("unpaid")), Right(20)))
    assertEquals(shop.read(Sales(tea)), Sales.Item(reserved = 0, sold = 0))
  }

  test("ann's delivery can be neither packed nor cancelled before her order is paid") {
    import Delivery.Command.{Cancel, Pack}
    import Delivery.State.Waiting
    val payments = FakePayments()
    val shop     = openShop(payments)
    payments.isDown = true
    shop.send(Order(order, AddItem(tea, 2, teaPrice)), ann)
    shop.send(Order(order, CheckOut), ann)
    assertEquals(shop.send(Delivery(order, Pack(1)), ann), Left(Delivery.NotAllowed(Waiting, Pack(1))))
    assertEquals(shop.send(Delivery(order, Cancel("broken")), ann), Left(Delivery.NotAllowed(Waiting, Cancel("broken"))))

    payments.isDown = false
    shop.advance(1.second)
    assertEquals(shop.send(Delivery(order, Pack(1)), ann), Right(()))
  }

  test("ann's order is packed, shipped and received, and can't be cancelled once it is shipped") {
    import Delivery.Command.*, Delivery.State.*
    val shop = openShop()
    shop.send(Order(order, AddItem(tea, 2, teaPrice)), ann)
    shop.send(Order(order, CheckOut), ann)

    assertEquals(shop.send(Delivery(order, Pack(0)), ann), Left(Delivery.Error.NoParcels))
    assertEquals(shop.send(Delivery(order, Pack(1)), ann), Right(()))
    assertEquals(shop.send(Delivery(order, Ship("XY123")), ann), Right(()))
    assertEquals(shop.query(Delivery.status(order), ann), Right(Shipped("pay-42", 1, "XY123")))
    assertEquals(shop.send(Delivery(order, Cancel("too late")), ann), Left(Delivery.NotAllowed(Shipped("pay-42", 1, "XY123"), Cancel("too late"))))

    assertEquals(shop.send(Delivery(order, Receive), ann), Right(()))
    assertEquals(shop.query(Delivery.status(order), ann), Right(Received(ann)))
  }

  test("ann is refunded when the shop cancels her delivery, packed or not, and when the carrier loses it, and her orders stay paid") {
    import Delivery.Command.*
    val payments = FakePayments()
    val shop     = openShop(payments)
    val second   = OrderId("43")
    val third    = OrderId("44")
    val orders   = List(order, second, third)
    orders.foreach { order =>
      shop.send(Order(order, AddItem(tea, 2, teaPrice)), ann)
      shop.send(Order(order, CheckOut), ann)
    }
    assertEquals(payments.refunds, Nil)

    assertEquals(shop.send(Delivery(order, Cancel("broken")), ann), Right(()))
    assertEquals(payments.refunds, List("pay-42"))

    shop.send(Delivery(second, Pack(1)), ann)
    assertEquals(shop.send(Delivery(second, Cancel("broken")), ann), Right(()))
    assertEquals(payments.refunds, List("pay-42", "pay-43"))

    shop.send(Delivery(third, Pack(1)), ann)
    shop.send(Delivery(third, Ship("XY123")), ann)
    assertEquals(shop.send(Delivery(third, ReportLost), ann), Right(()))
    assertEquals(payments.refunds, List("pay-42", "pay-43", "pay-44"))

    orders.foreach(order => assertEquals(shop.query(Order.status(order), ann), Right(Order.Status.Paid(s"pay-${order.value}"))))
    assertEquals(shop.query(Inventory.stock(tea), ann), Right(14))
  }
}
