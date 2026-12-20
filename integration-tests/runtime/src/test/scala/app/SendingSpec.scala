package app

import java.io.IOException

import com.github.plokhotnyuk.jsoniter_scala.core.{JsonReader, JsonValueCodec, JsonWriter}
import com.github.plokhotnyuk.jsoniter_scala.macros.JsonCodecMaker
import fixtures.*
import fixtures.Account.{Closed, Command, Insufficient}

import crucible.Duration
import crucible.runtime.*

abstract class SendingSpec extends RuntimeSuite {
  import Cell.State.*
  import WatchedStore.Call

  private val alice = AccountId("alice")

  test("commands and queries with different rejections stop at the first one in the same Abort") {
    val bank                                                         = Runtime(Bank, newStore())
    def pay(amount: Int): Either[Insufficient | Closed.type, String] = Abort {
      bank.send(Account(alice, Command.Withdraw(amount)))
      if (bank.query(Account.canWithdraw(alice, 1))) bank.query(Account.statement(alice)) else "empty"
    }
    useRuntimes(bank) {
      // A command that is never rejected, or an Abort that covers more, needs nothing else.
      assertEquals(Abort[Closed.type, Int](bank.send(Account(alice, Command.Deposit(10)))), Right(10))
      assertEquals(pay(6), Right("alice: 4"))
      assertEquals(pay(6), Left(Insufficient(alice, 4)))
      assertEquals(pay(4), Right("empty"))
      bank.send(Account(alice, Command.Close))
      assertEquals(pay(1), Left(Closed))
    }
  }

  test("a state machine rejects the commands that its state doesn't accept, and with its own errors, also when they are sent again") {
    val wallet = Runtime(Wallet, newStore())
    import Gift.{Command as Do, Error, State}
    useRuntimes(wallet) {
      (1 to 2).foreach(_ => assertEquals(Abort(wallet.send(Gift("a", Do.Load(0)), id = "1")), Left(Error.InvalidAmount(0))))
      (1 to 2).foreach(_ => assertEquals(Abort(wallet.send(Gift("a", Do.Spend(1)), id = "2")), Left(Gift.NotAllowed(State.Blank, Do.Spend(1)))))
      (1 to 2).foreach(_ => assertEquals(Abort(wallet.send(Gift("a", Do.Load(5)), id = "3")), Right(())))
    }
  }

  test("a command sent again with its id has its first outcome, a rejection included, from any runtime") {
    val store                              = newStore()
    val (a, b)                             = (Runtime(Bank, store.node()), Runtime(Bank, store.node()))
    def withdraw(bank: Runtime[Bank.type]) = Abort(bank.send(Account(alice, Command.Withdraw(5)), id = "1"))
    def deposit(bank: Runtime[Bank.type])  = Abort(bank.send(Account(alice, Command.Deposit(10)), id = "2"))
    useRuntimes(a, b) {
      assertEquals(withdraw(a), Left(Insufficient(alice, 0)))
      assertEquals(deposit(a), Right(10))
      assertEquals(deposit(b), Right(10))
      assertEquals(withdraw(b), Left(Insufficient(alice, 0)))
      assertEquals(withdraw(a), Left(Insufficient(alice, 0)))
      assertEquals(b.query(Account.balance(alice)), 10)
      // The id of another instance is another id.
      assertEquals(Abort(a.send(Account(AccountId("bob"), Command.Deposit(1)), id = "2")), Right(1))
      a.send(Account(alice, Command.Close))
      assertEquals(List(a, b).map(bank => Abort(bank.send(Account(alice, Command.Withdraw(1)), id = "3"))), List.fill(2)(Left(Closed)))
    }
  }

  test("a command sent again with its id has its first outcome, even when deciding it again would fail") {
    val store                                                        = newStore()
    val (a, b)                                                       = (Runtime(Faulty, store.node()), Runtime(Faulty, store.node()))
    def sendFirst(by: Int, id: String)(faulty: Runtime[Faulty.type]) = Abort(faulty.send(Fault("a", Fault.Command.First(by)), id = id))
    useRuntimes(a, b) {
      assertEquals(List(a, b, a).map(sendFirst(2, "1")), List.fill(3)(Right(50)))
      assertEquals(sendFirst(4, "1")(b), Left(IdReuse("Fault", "a", "1")))
      // It isn't an exception, which `intercept` lets through.
      val error =
        try sendFirst(2, "2")(a)
        catch { case error: ExceptionInInitializerError => error.getMessage }
      assertEquals(error, "a bug")
    }
  }

  test("a command sent again with its id has its first outcome, even when the state since can't be loaded or decoded, or its write fails") {
    val shared = newStore()
    val a      = Runtime(Cells, shared)
    val first  = Cell("a", Cell.Command.Set(Text("first")))
    Abort(a.send(first, id = "1")): Unit
    Abort(a.send(Cell("a", Cell.Command.Set(ReadFailure)), id = "2")): Unit
    // It has no cached state.
    val b      = Runtime(Cells, shared.node())
    useRuntimes(a, b) {
      assertEquals(Abort(b.send(first, id = "1")), Right(()))
      assertEquals(Abort(b.send(Cell("a", Cell.Command.Set(Text("other"))), id = "1")), Left(IdReuse("Cell", "a", "1")))
      intercept[CodecFailure](Abort(b.send(first, id = "3"))): Unit
      intercept[CodecFailure](b.send(first)): Unit
    }

    val (store, earn) = (newStore(), Points("ann", Points.Command.Earn(5)))
    val other         = store.node()
    val (c, d)        = (Runtime(Loyalty, store), Runtime(Loyalty, other))
    c.close()
    d.close()
    assertEquals(Abort(c.send(earn, id = "1")), Right(5))
    // A new command doesn't look for a receipt.
    assertEquals(store.calls { case Call.Get => }, 0)
    other.before = { case Call.Read => throw new IOException("no history") }
    assertEquals(Abort(d.send(earn, id = "1")), Right(5))
    assertEquals(intercept[StoreFailure](Abort(d.send(earn, id = "2"))).cause.getMessage, "no history")
    // The first failure is the one that is reported.
    other.before = {
      case Call.Read => throw new IOException("no history")
      case Call.Get  => throw new IOException("no receipt")
    }
    assertEquals(intercept[StoreFailure](Abort(d.send(earn, id = "1"))).cause.getMessage, "no history")
    other.before = { case Call.Write => throw new IOException("read only") }
    assertEquals(Abort(d.send(earn, id = "1")), Right(5))
    assertEquals(intercept[StoreFailure](Abort(d.send(earn, id = "2"))).cause.getMessage, "read only")
  }

  test("an id sent with another command or another context is refused, without showing the first one") {
    val bank = Runtime(Bank, newStore())
    val wiki = Runtime(Wiki, newStore())
    useRuntimes(bank, wiki) {
      // The first outcome is a rejection that a deposit doesn't have.
      Abort(bank.send(Account(alice, Command.Withdraw(10)), id = "1")): Unit
      assertEquals(Abort(bank.send(Account(alice, Command.Deposit(20)), id = "1")), Left(IdReuse("Account", "AccountId(alice)", "1")))
      val edit = Document("a", Document.Command.Edit)
      (1 to 2).foreach(_ => assertEquals(Abort(wiki.send(edit, Editor("ann", admin = true), id = "1")), Right(List("ann"))))
      assertEquals(Abort(wiki.send(edit, Editor("bob", admin = true), id = "1")), Left(IdReuse("Document", "a", "1")))
      assertEquals(wiki.query(Document.hasEdited("a"), Editor("bob", admin = true)), false)
    }
  }

  test("a store that fails is a StoreFailure, in an Abort or not, and the runtime works again after it") {
    val store   = newStore()
    val bank    = Runtime(Bank, store)
    val deposit = Account(alice, Command.Deposit(10))
    useRuntimes(bank) {
      Abort(bank.send(deposit)): Unit
      store.before = WatchedStore.down
      def failsWith(send: => Any) = intercept[StoreFailure](send).cause match {
        case e: IOException => assertEquals(e.getMessage, "connection refused")
        case other          => fail("another failure", other)
      }
      failsWith(Abort(bank.send(deposit)))
      failsWith(bank.query(Account.balance(alice)))
      store.before = PartialFunction.empty
      assertEquals(Abort(bank.send(deposit)), Right(20))
    }
  }

  test("a value that can't be encoded is a CodecFailure, and nothing is saved") {
    val baskets                = Runtime(Baskets, newStore())
    val deep                   = (1 to 100000).foldLeft(Basket.Wrap.Paper)((wrap, _) => Basket.Wrap.Box(Some(wrap), Nil, Map.empty))
    useRuntimes(baskets) {
      intercept[CodecFailure](baskets.send(Basket("deep", Basket.Command.Pack(deep)))): Unit
      assertEquals(baskets.query(Basket.contents("deep")), Basket.State())
    }
    val cells                  = Runtime(Cells, newStore())
    def set(state: Cell.State) = Cell("a", Cell.Command.Set(state))
    useRuntimes(cells) {
      intercept[CodecFailure](cells.send(set(WriteFailure))): Unit
      // An id that was cut in the middle of a character.
      intercept[CodecFailure](Abort(cells.send(set(Text("one")), id = "\ud83d"))): Unit
      assertEquals(cells.query(Cell.content("a")), Text("empty"))
      // A character that Postgres can't keep as it is.
      Abort(cells.send(set(Text("one")), id = "\u0000")): Unit
      // The id was used, whatever is sent with it now.
      assertEquals(Abort(cells.send(set(WriteFailure), id = "\u0000")), Left(IdReuse("Cell", "a", "\u0000")))
    }
  }

  test("a runtime refuses a view of an aggregate that its model doesn't list") {
    assertEquals(
      intercept[IllegalArgumentException](Runtime(crucible.Model(Points)(Activity), newStore())).getMessage,
      "Activity reads events from Referral. Add Referral to this model.\nActivity reads events from Card. Add Card to this model."
    )
  }

  test("the codecs of a model are derived, and a runtime reads what another wrote as it is, however large or nested") {
    val store           = newStore()
    val (first, second) = (Runtime(Baskets, store.node()), Runtime(Baskets, store.node()))
    val many            = (1 to 2000).map(_.toString).toSet
    val box             = Basket.Wrap.Box(Some(Basket.Wrap.Paper), Nil, Map.empty)
    val boxes           = Basket.Wrap.Box(Some(box), List(box, Basket.Wrap.Paper), Map(box -> box, Basket.Wrap.Paper -> box))
    val weight          = BigDecimal.exact("1234567890.12345678901234567890123456789012345678901")
    val fill            = Basket("large", Basket.Command.Fill(Set("a" * 5000000)))
    useRuntimes(first, second) {
      first.send(Basket("emptied", Basket.Command.Empty))
      first.send(Basket("filled", Basket.Command.Fill(many)))
      first.send(Basket("packed", Basket.Command.Pack(boxes)))
      first.send(Basket("weighed", Basket.Command.Weigh(weight)))
      assertEquals(second.query(Basket.contents("emptied")), Basket.State(Set.empty, None))
      assertEquals(second.query(Basket.contents("filled")).items, many)
      assertEquals(second.query(Basket.contents("packed")).wrap, boxes)
      assertEquals(second.query(Basket.contents("weighed")).weight, weight)
      // The second runtime compares it with what it reads in the receipt of the first one.
      List(first, second).foreach(baskets => assertEquals(Abort(baskets.send(fill, id = "1")), Right(())))
    }
  }

  test("a decision reads the clock once, and another runtime reads back the time that it keeps") {
    val store  = newStore()
    val (a, b) = (Runtime(Stopwatches, store), Runtime(Stopwatches, store.node()))
    useRuntimes(a, b) {
      val before   = System.currentTimeMillis()
      val measured = a.send(Stopwatch("a", Stopwatch.Command.Measure))
      assertEquals(measured.end, measured.start)
      assert(before <= measured.start.toEpochMilli && measured.start.toEpochMilli <= System.currentTimeMillis(), measured)
      assertEquals(b.query(Stopwatch.last("a")), measured)
    }
  }

  test("a case without fields can get its first one in a newer version of a model, and an older version still reads it") {
    val (older, newer) = (summon[Json[Older.Event]], summon[Json[Newer.Event]])
    assertEquals(newer.decode(older.encode(Older.Event.Closed)), Newer.Event.Closed(None))
    assertEquals(older.decode(newer.encode(Newer.Event.Closed(Some("late")))), Older.Event.Closed)
  }

  test("a codec given where the runtime is created is used for its type in the fields of the others too") {
    given JsonValueCodec[Duration] {
      def nullValue: Duration                                      = crucible.seconds(0)
      def encodeValue(value: Duration, out: JsonWriter): Unit      = throw new IllegalArgumentException("the given codec")
      def decodeValue(in: JsonReader, default: Duration): Duration = default
    }
    val reminders = Runtime(Reminders, newStore())
    useRuntimes(reminders) {
      val start = Reminder("a", Reminder.Command.Start(crucible.hours(1)))
      assertEquals(intercept[CodecFailure](Abort(reminders.send(start, "ann", id = "1"))).cause.getMessage, "the given codec")
    }
    // That of one case of an enum says nothing of which case it is.
    given JsonValueCodec[Basket.Command.Weigh] = JsonCodecMaker.make
    val baskets = Runtime(Baskets, newStore())
    useRuntimes(baskets) {
      (1 to 2).foreach(_ => assertEquals(Abort(baskets.send(Basket("a", Basket.Command.Weigh(2)), id = "1")), Right(())))
      assertEquals(baskets.query(Basket.contents("a")).weight, BigDecimal(2))
    }
  }
}

object Older {
  enum Event { case Opened, Closed }
}

object Newer {
  enum Event {
    case Opened
    case Closed(reason: Option[String])
  }
}
