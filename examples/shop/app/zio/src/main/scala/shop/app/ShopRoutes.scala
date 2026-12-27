package shop.app

import shop.*
import sttp.model.StatusCode
import sttp.tapir.PublicEndpoint
import sttp.tapir.ztapir.*
import zio.{IO, ZIO}

import puredomain.runtime.{IdReuse, RuntimeFailure, ZioRuntime}

object ShopRoutes {
  import Body.{amount, nameOf}
  import Endpoints.{explain, Rejection, UnknownItem, UnknownOrder}

  def apply(shop: ZioRuntime[Shop]): List[ZServerEndpoint[Any, Any]] = List(
    Endpoints.restock.answer { (_, sku, body) =>
      for {
        product <- find(sku)
        stock   <- shop.send(Inventory(product.sku, Inventory.Command.Restock(body.quantity)))
      } yield Body.Item(sku, amount(product.price), stock)
    },
    Endpoints.item.answer { (_, sku) =>
      for {
        product <- find(sku)
        stock   <- shop.query(Inventory.stock(product.sku))
      } yield Body.Item(sku, amount(product.price), stock)
    },
    Endpoints.sales.answer { (_, sku) =>
      find(sku).flatMap(product => shop.read(Sales(product.sku)))
    },
    Endpoints.addItem.answer { (customer, order, body) =>
      for {
        product  <- find(body.sku)
        quantity <- shop.send(Order(order, Order.Command.AddItem(product.sku, body.quantity, product.price)), customer)
      } yield Body.Line(body.sku, quantity, amount(product.price))
    },
    Endpoints.checkOut.answer { (customer, order, key) =>
      shop.send(Order(order, Order.Command.CheckOut), customer, id = key).map(Body.receipt)
    },
    Endpoints.summary.answer { (customer, order) =>
      for {
        summary  <- shop.query(Order.summary(order), customer)
        _        <- ZIO.fail(UnknownOrder(order)).when(summary.items.isEmpty)
        body      = Body.summary(order, summary)
        delivery <- ZIO.foreach(body.payment)(_ => shop.query(Delivery.status(order), customer))
      } yield body.copy(delivery = delivery.map(nameOf))
    },
    Endpoints.deliver.answer { (user, order, body) =>
      shop.send(Delivery(order, body.command), user)
    }
  )

  private def find(sku: String): IO[UnknownItem, Product] = ZIO.fromOption(Catalog.find(sku)).orElseFail(UnknownItem(sku))

  extension [I, O](endpoint: PublicEndpoint[I, (StatusCode, String), O, Any]) {
    private def answer(logic: I => IO[Rejection | RuntimeFailure, O]): ZServerEndpoint[Any, Any] =
      endpoint.zServerLogic(logic(_).catchAll {
        case problem: (Rejection | IdReuse) => ZIO.fail(explain(problem))
        case failure: RuntimeFailure        => ZIO.die(failure)
      })
  }
}
