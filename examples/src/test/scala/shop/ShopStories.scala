package shop

import crucible.testkit.TestRuntime

class ShopStories extends munit.FunSuite {
  private val ann   = Customer("ann")
  private val bob   = Customer("bob")
  private val tea   = Sku("tea")
  private val mug   = Sku("mug")
  private val order = OrderId("42")

  test("ann reserves the items she orders, changes her mind about one and checks out") {
    val shop = TestRuntime(Shop)
    assertEquals(shop.send(Inventory, tea, Inventory.Command.Restock(20), ann), Right(20))
    assertEquals(shop.send(Inventory, mug, Inventory.Command.Restock(5), ann), Right(5))

    assertEquals(shop.send(Inventory, tea, Inventory.Command.Reserve(3), ann), Right(17))
    assertEquals(shop.send(Order, order, Order.Command.AddItem(tea, 3), ann), Right(3))
    assertEquals(shop.send(Inventory, mug, Inventory.Command.Reserve(1), ann), Right(4))
    assertEquals(shop.send(Order, order, Order.Command.AddItem(mug, 1), ann), Right(1))
    assertEquals(shop.query(Order, order, Order.Query.Items, ann), Right(Map(tea -> 3, mug -> 1)))

    assertEquals(shop.send(Order, order, Order.Command.RemoveItem(mug), ann), Right(()))
    assertEquals(shop.send(Inventory, mug, Inventory.Command.Restock(1), ann), Right(5))

    assertEquals(shop.send(Order, order, Order.Command.CheckOut, ann), Right(Order.Receipt(order, ann, Map(tea -> 3))))
    assertEquals(shop.send(Order, order, Order.Command.AddItem(tea, 1), ann), Left(Order.CheckedOut(order)))
  }

  test("bob can neither change nor read the order that ann placed") {
    val shop = TestRuntime(Shop)
    shop.send(Order, order, Order.Command.AddItem(tea, 2), ann)
    assertEquals(shop.send(Order, order, Order.Command.AddItem(mug, 1), bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.send(Order, order, Order.Command.CheckOut, bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.query(Order, order, Order.Query.Items, bob), Left(Order.NotYourOrder(order)))
    assertEquals(shop.query(Order, order, Order.Query.Items, ann), Right(Map(tea -> 2)))
  }

  test("bob can't reserve more mugs than are in stock, and orders what is left") {
    val shop = TestRuntime(Shop)
    shop.send(Inventory, mug, Inventory.Command.Restock(2), ann)
    assertEquals(shop.send(Inventory, mug, Inventory.Command.Reserve(3), bob), Left(Inventory.OutOfStock(mug, 2)))
    assertEquals(shop.query(Inventory, mug, Inventory.Query.Stock, bob), Right(2))
    assertEquals(shop.send(Inventory, mug, Inventory.Command.Reserve(2), bob), Right(0))
    assertEquals(shop.send(Order, OrderId("43"), Order.Command.AddItem(mug, 2), bob), Right(2))
  }
}
