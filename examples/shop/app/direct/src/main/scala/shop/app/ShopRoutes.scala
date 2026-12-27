package shop.app

import shop.*
import sttp.model.StatusCode
import sttp.shared.Identity
import sttp.tapir.*
import sttp.tapir.server.ServerEndpoint

import puredomain.runtime.*

object ShopRoutes {
  import Body.{amount, nameOf}
  import Endpoints.{explain, Rejection, UnknownItem, UnknownOrder}

  def apply(shop: Runtime[Shop]): List[ServerEndpoint[Any, Identity]] = List(
    Endpoints.restock.answer { (_, sku, body) =>
      val product = find(sku)
      val stock   = shop.send(Inventory(product.sku, Inventory.Command.Restock(body.quantity)))
      Body.Item(sku, amount(product.price), stock)
    },
    Endpoints.item.answer { (_, sku) =>
      val product = find(sku)
      Body.Item(sku, amount(product.price), shop.query(Inventory.stock(product.sku)))
    },
    Endpoints.sales.answer { (_, sku) =>
      shop.read(Sales(find(sku).sku))
    },
    Endpoints.addItem.answer { (customer, order, body) =>
      val product  = find(body.sku)
      val quantity = shop.send(Order(order, Order.Command.AddItem(product.sku, body.quantity, product.price)), customer)
      Body.Line(body.sku, quantity, amount(product.price))
    },
    Endpoints.checkOut.answer { (customer, order, key) =>
      Body.receipt(shop.send(Order(order, Order.Command.CheckOut), customer, id = key))
    },
    Endpoints.summary.answer { (customer, order) =>
      val summary = shop.query(Order.summary(order), customer)
      if (summary.items.isEmpty) Abort.fail(UnknownOrder(order))
      val body    = Body.summary(order, summary)
      body.copy(delivery = body.payment.map(_ => nameOf(shop.query(Delivery.status(order), customer))))
    },
    Endpoints.deliver.answer { (user, order, body) =>
      shop.send(Delivery(order, body.command), user)
    }
  )

  private def find(sku: String)(using Abort[UnknownItem]): Product = Catalog.find(sku).getOrElse(Abort.fail(UnknownItem(sku)))

  extension [I, O](endpoint: PublicEndpoint[I, (StatusCode, String), O, Any]) {
    private def answer(logic: I => Abort[Rejection] ?=> O): ServerEndpoint[Any, Identity] =
      endpoint.handle { input =>
        try Abort[Rejection, O](logic(input)).left.map(explain)
        catch { case reuse: IdReuse => Left(explain(reuse)) }
      }
  }
}
