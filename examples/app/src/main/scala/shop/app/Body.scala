package shop.app

import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, ConfiguredJsonValueCodec, JsonCodecMaker}
import shop.*
import shop.Delivery.Command
import sttp.tapir.Schema

/**
  * The JSON bodies of the requests and of the responses.
  */
object Body {
  final case class Restock(quantity: Int) derives ConfiguredJsonValueCodec
  final case class Item(sku: String, price: BigDecimal, stock: Int) derives ConfiguredJsonValueCodec
  final case class AddItem(sku: String, quantity: Int) derives ConfiguredJsonValueCodec
  final case class Line(sku: String, quantity: Int, price: BigDecimal) derives ConfiguredJsonValueCodec
  final case class Receipt(order: String, customer: String, items: List[Line], total: BigDecimal) derives ConfiguredJsonValueCodec
  final case class Summary(
    order: String,
    status: String,
    payment: Option[String],
    reason: Option[String],
    items: List[Line],
    total: BigDecimal,
    delivery: Option[String]
  ) derives ConfiguredJsonValueCodec
  final case class Failure(error: String) derives ConfiguredJsonValueCodec

  // Read from a status, such as {"status":"packed","parcels":1}.
  enum Delivery(val command: Command) {
    case Packed(parcels: Int)      extends Delivery(Command.Pack(parcels))
    case Shipped(tracking: String) extends Delivery(Command.Ship(tracking))
    case Received                  extends Delivery(Command.Receive)
    case Returned                  extends Delivery(Command.Return)
    case Cancelled(reason: String) extends Delivery(Command.Cancel(reason))
    case Lost                      extends Delivery(Command.ReportLost)
  }

  def amount(money: Money): BigDecimal = BigDecimal(money.cents, 2)

  def lines(items: Map[Sku, Order.Line]): List[Line] =
    items.toList.map((sku, line) => Line(sku.value, line.quantity, amount(line.price)))

  given sales: JsonValueCodec[Sales.Item]  = JsonCodecMaker.make
  given delivery: JsonValueCodec[Delivery] = JsonCodecMaker.make(
    CodecMakerConfig
      .withDiscriminatorFieldName(Some("status"))
      .withAdtLeafClassNameMapper(name => JsonCodecMaker.enforce_snake_case(JsonCodecMaker.simpleClassName(name)))
  )

  // Tapir documents bodies with their schemas, and this API has no documentation.
  given [A] => Schema[A] = Schema.any
}
