package shop.app

import java.nio.file.{Files, Path}

import shop.Delivery

class ReadmeSpec extends munit.FunSuite {
  test("the README shows the diagram of a delivery") {
    val readme = Files.readString(Path.of("../../README.md"))
    assertEquals("(?s)```mermaid\n(.*?)\n```".r.findFirstMatchIn(readme).map(_.group(1)), Some(Delivery.mermaid))
  }
}
