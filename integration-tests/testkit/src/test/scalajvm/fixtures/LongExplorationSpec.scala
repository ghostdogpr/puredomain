package fixtures

import crucible.testkit.*

// Only on the JVM, since it takes several seconds on the other platforms.
class LongExplorationSpec extends munit.FunSuite {

  test("exploring stops when it has reached a million states") {
    val random        = new scala.util.Random(1)
    given Sample[Int] = Sample(0, List.fill(63)(random.nextInt(1 << 28))*)
    assertEquals(Stock.explore().summary, "Stock a: reached 1000000 states with the supplied samples, and stopped there after 4 commands.")
  }
}
