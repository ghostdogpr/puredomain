package shop.app

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration

import scala.annotation.tailrec

// Each server runs it.
trait ShopAppSpec extends munit.FunSuite {

  // Tests a new shop, whose server keeps it in memory.
  protected def testShop(name: String)(check: Client => Unit): Unit

  private val http = HttpClient.newHttpClient()

  // Each call returns the status and the body of the response.
  final class Client(port: Int) {
    def get(path: String, customer: String = "ann"): (Int, String)                                      = call("GET", path, customer, "")
    def post(path: String, body: String, customer: String = "ann", key: String = "none"): (Int, String) = call("POST", path, customer, body, key)
    def patch(path: String, body: String, customer: String = "ann"): (Int, String)                      = call("PATCH", path, customer, body)

    private def call(method: String, path: String, customer: String, body: String, key: String = "none"): (Int, String) = {
      val request  = HttpRequest
        .newBuilder(URI.create(s"http://localhost:$port$path"))
        .method(method, HttpRequest.BodyPublishers.ofString(body))
        .timeout(Duration.ofSeconds(10))
        .header("Customer", customer)
        .header("Idempotency-Key", key)
      val response = http.send(request.build(), HttpResponse.BodyHandlers.ofString())
      (response.statusCode, response.body)
    }
  }

  // The policy and the views run in the background, so their effects show a moment after the call.
  @tailrec private def eventually(call: => (Int, String), expected: (Int, String), tries: Int = 500): Unit = {
    val response = call
    if (response != expected && tries > 0) {
      Thread.sleep(10)
      eventually(call, expected, tries - 1)
    } else assertEquals(response, expected)
  }

  testShop("ann orders two teas and a mug, is charged for them, receives them and returns them") { shop =>
    assertEquals(shop.post("/items/tea/restock", """{"quantity":20}""", customer = "warehouse"), (200, """{"sku":"tea","price":4.50,"stock":20}"""))
    assertEquals(shop.post("/items/mug/restock", """{"quantity":5}""", customer = "warehouse"), (200, """{"sku":"mug","price":12.00,"stock":5}"""))
    assertEquals(shop.post("/items/hat/restock", """{"quantity":5}""", customer = "warehouse"), (404, """{"error":"The shop doesn't sell hat."}"""))

    assertEquals(shop.post("/orders/42/items", """{"sku":"tea","quantity":2}"""), (200, """{"sku":"tea","quantity":2,"price":4.50}"""))
    assertEquals(shop.post("/orders/42/items", """{"sku":"mug","quantity":1}"""), (200, """{"sku":"mug","quantity":1,"price":12.00}"""))
    assertEquals(
      shop.post("/items/mug/restock", """{"quantity":10001}""", customer = "warehouse"),
      (422, """{"error":"10001 can't be added: a restock adds between 1 and 10000, and the shop holds at most 100000 of an item."}""")
    )
    assertEquals(
      shop.post("/orders/42/items", """{"sku":"mug","quantity":100}"""),
      (422, """{"error":"100 can't be added: an order holds between 1 and 100 of each item."}""")
    )
    assertEquals(shop.post("/orders/42/items", """{"sku":"hat","quantity":1}"""), (404, """{"error":"The shop doesn't sell hat."}"""))
    assertEquals(shop.get("/orders/42", customer = "bob"), (403, """{"error":"Order 42 belongs to another customer."}"""))
    assertEquals(shop.get("/orders/43"), (404, """{"error":"There is no order 43."}"""))
    assertEquals(
      shop.patch("/orders/42/delivery", """{"status":"packed","parcels":1}""", customer = "warehouse"),
      (409, """{"error":"The delivery is waiting, so this change isn't possible."}""")
    )

    val items   = """"items":[{"sku":"tea","quantity":2,"price":4.50},{"sku":"mug","quantity":1,"price":12.00}],"total":21.00"""
    val receipt = s"""{"order":"42","customer":"ann",$items}"""
    assertEquals(shop.post("/orders/42/checkout", "", key = "checkout-42"), (200, receipt))
    assertEquals(shop.post("/orders/42/checkout", "", key = "checkout-42"), (200, receipt))
    assertEquals(shop.post("/orders/42/checkout", "", key = "checkout-43"), (409, """{"error":"Order 42 is already checked out."}"""))
    assertEquals(
      shop.post("/orders/42/checkout", "", customer = "bob", key = "checkout-42"),
      (422, """{"error":"The idempotency key checkout-42 was used for another request."}""")
    )
    eventually(shop.get("/orders/42"), (200, s"""{"order":"42","status":"paid","payment":"pay-42",$items,"delivery":"ready"}"""))
    eventually(shop.get("/items/tea/sales"), (200, """{"reserved":0,"sold":2}"""))
    assertEquals(shop.get("/items/tea"), (200, """{"sku":"tea","price":4.50,"stock":18}"""))

    assertEquals(shop.patch("/orders/42/delivery", """{"status":"packed","parcels":1}""", customer = "warehouse"), (204, ""))
    assertEquals(
      shop.patch("/orders/42/delivery", """{"status":"received"}"""),
      (409, """{"error":"The delivery is packed, so this change isn't possible."}""")
    )
    assertEquals(shop.patch("/orders/42/delivery", """{"status":"shipped","tracking":"XY123"}""", customer = "warehouse"), (204, ""))
    assertEquals(
      shop.patch("/orders/42/delivery", """{"status":"cancelled","reason":"too late"}""", customer = "warehouse"),
      (409, """{"error":"The delivery is shipped, so this change isn't possible."}""")
    )
    assertEquals(
      shop.patch("/orders/42/delivery", """{"status":"received"}""", customer = "bob"),
      (403, """{"error":"This delivery belongs to another customer."}""")
    )
    assertEquals(
      shop.patch("/orders/42/delivery", """{"status":"lost"}"""),
      (403, """{"error":"Only the warehouse can make this change."}""")
    )
    assertEquals(shop.patch("/orders/42/delivery", """{"status":"received"}"""), (204, ""))
    assertEquals(shop.get("/orders/42"), (200, s"""{"order":"42","status":"paid","payment":"pay-42",$items,"delivery":"received"}"""))
    assertEquals(shop.patch("/orders/42/delivery", """{"status":"returned"}"""), (204, ""))
    assertEquals(shop.get("/orders/42"), (200, s"""{"order":"42","status":"paid","payment":"pay-42",$items,"delivery":"returned"}"""))
    assertEquals(shop.get("/items/mug"), (200, """{"sku":"mug","price":12.00,"stock":4}"""))
  }

  testShop("bob orders more mugs than are in stock, so his order is cancelled") { shop =>
    shop.post("/items/mug/restock", """{"quantity":4}""", customer = "warehouse")
    assertEquals(
      shop.post("/orders/43/items", """{"sku":"mug","quantity":6}""", customer = "bob"),
      (200, """{"sku":"mug","quantity":6,"price":12.00}""")
    )
    assertEquals(
      shop.post("/orders/43/checkout", "", customer = "bob", key = "checkout-43"),
      (200, """{"order":"43","customer":"bob","items":[{"sku":"mug","quantity":6,"price":12.00}],"total":72.00}""")
    )
    eventually(
      shop.get("/orders/43", customer = "bob"),
      (
        200,
        """{"order":"43","status":"cancelled","reason":"mug is out of stock","items":[{"sku":"mug","quantity":6,"price":12.00}],"total":72.00}"""
      )
    )
  }

  testShop("the warehouse cancels one of ann's deliveries and the carrier loses another, and her orders stay paid") { shop =>
    def paid(order: String, delivery: String) =
      s"""{"order":"$order","status":"paid","payment":"pay-$order","items":[{"sku":"tea","quantity":1,"price":4.50}],"total":4.50,"delivery":"$delivery"}"""
    shop.post("/items/tea/restock", """{"quantity":20}""", customer = "warehouse")
    List("44", "45").foreach { order =>
      shop.post(s"/orders/$order/items", """{"sku":"tea","quantity":1}""")
      shop.post(s"/orders/$order/checkout", "", key = s"checkout-$order")
      eventually(shop.get(s"/orders/$order"), (200, paid(order, "ready")))
      assertEquals(shop.patch(s"/orders/$order/delivery", """{"status":"packed","parcels":1}""", customer = "warehouse"), (204, ""))
    }
    assertEquals(shop.patch("/orders/44/delivery", """{"status":"cancelled","reason":"broken"}""", customer = "warehouse"), (204, ""))
    assertEquals(shop.patch("/orders/45/delivery", """{"status":"shipped","tracking":"XY124"}""", customer = "warehouse"), (204, ""))
    assertEquals(shop.patch("/orders/45/delivery", """{"status":"lost"}""", customer = "warehouse"), (204, ""))
    List("44" -> "cancelled", "45" -> "lost").foreach { (order, delivery) =>
      assertEquals(shop.get(s"/orders/$order"), (200, paid(order, delivery)))
    }
  }

  testShop("a request that Tapir refuses gets a JSON error too") { shop =>
    assertEquals(
      shop.post("/items/tea/restock", "{}"),
      (400, """{"error":"Invalid value for: body (missing required field \"quantity\", offset: 0x00000001)"}""")
    )
    assertEquals(shop.get("/nothing"), (404, """{"error":"Not Found"}"""))
  }
}
