package app

import puredomain.runtime.Json

class FormatsSpec extends munit.FunSuite {
  import FormatsSpec.*

  test("a case without fields can get its first one in a newer version of a model, and an older version still reads it") {
    val (older, newer) = (summon[Json[Older.Event]], summon[Json[Newer.Event]])
    assertEquals(newer.decode(older.encode(Older.Event.Closed)), Newer.Event.Closed(None))
    assertEquals(older.decode(newer.encode(Newer.Event.Closed(Some("late")))), Older.Event.Closed)
  }
}

object FormatsSpec {
  object Older {
    enum Event { case Opened, Closed }
  }

  object Newer {
    enum Event {
      case Opened
      case Closed(reason: Option[String])
    }
  }
}
