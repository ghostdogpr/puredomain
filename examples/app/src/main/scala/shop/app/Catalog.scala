package shop.app

import shop.*

final case class Product(sku: Sku, price: Money)

/**
  * What the shop sells.
  */
object Catalog {
  private val products = List(Product(Sku("tea"), Money(450)), Product(Sku("mug"), Money(1200)))

  def find(sku: String): Option[Product] = products.find(_.sku.value == sku)
}
