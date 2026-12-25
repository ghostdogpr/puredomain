package airport.app

import java.nio.file.{Files, Path}

import airport.{BlackbirdAir, Flight}

class ReadmeSpec extends munit.FunSuite {
  test("the README shows the diagrams of the airline and of a flight") {
    val readme = Files.readString(Path.of("../README.md"))
    assertEquals("(?s)```mermaid\n(.*?)\n```".r.findAllMatchIn(readme).map(_.group(1)).toList, List(BlackbirdAir.mermaid, Flight.mermaid))
  }
}
