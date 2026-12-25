package shop.app

import java.nio.file.{Files, Path}

import shop.{Delivery, Shop}

class ReadmeSpec extends munit.FunSuite {
  test("the README shows the diagrams of the shop and of a delivery") {
    val readme = Files.readString(Path.of("../README.md"))
    assertEquals("(?s)```mermaid\n(.*?)\n```".r.findAllMatchIn(readme).map(_.group(1)).toList, List(Shop.mermaid, Delivery.mermaid))
  }
}
