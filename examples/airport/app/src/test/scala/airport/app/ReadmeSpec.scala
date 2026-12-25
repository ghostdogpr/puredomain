package airport.app

import java.nio.file.{Files, Path}

import airport.Flight

class ReadmeSpec extends munit.FunSuite {
  test("the README shows the diagram of a flight") {
    val readme = Files.readString(Path.of("../README.md"))
    assertEquals("(?s)```mermaid\n(.*?)\n```".r.findFirstMatchIn(readme).map(_.group(1)), Some(Flight.mermaid))
  }
}
