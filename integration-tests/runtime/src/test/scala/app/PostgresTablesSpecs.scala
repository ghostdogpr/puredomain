package app

import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource

import scala.util.chaining.*

import com.augustnagro.magnum.{sql, DbCon, DbTx, Frag, Transactor}
import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}
import fixtures.*

import puredomain.Model
import puredomain.postgres.{PostgresStore, Table}
import puredomain.runtime.*

class AccountTable extends Table(Account) {
  def read(id: AccountId)(using DbCon): Option[Account.State] =
    sql"SELECT balance, open FROM accounts WHERE id = ${id.value}".query[(Int, Boolean)].run().headOption.map(Account.State(_, _))

  def ids(using DbCon): Vector[AccountId] = sql"SELECT id FROM accounts ORDER BY id".query[String].run().map(AccountId(_))

  def write(id: AccountId, account: Account.State)(using DbTx): Unit =
    sql"""INSERT INTO accounts (id, balance, open) VALUES (${id.value}, ${account.balance}, ${account.open})
          ON CONFLICT (id) DO UPDATE SET balance = EXCLUDED.balance, open = EXCLUDED.open""".update.run(): Unit
}

object AccountTable extends AccountTable

object AccountTableWithDelete extends AccountTable {
  override def delete(id: AccountId)(using DbTx): Unit = sql"DELETE FROM accounts WHERE id = ${id.value}".update.run(): Unit
}

object EarningsTable extends Table(Earnings) {
  def read(member: String)(using DbCon): Option[Int] =
    sql"SELECT points FROM earnings WHERE member = $member".query[Int].run().headOption

  // Reading a value never needs all the keys.
  def ids(using DbCon): Vector[String] = throw new UnsupportedOperationException

  def write(member: String, points: Int)(using DbTx): Unit =
    sql"""INSERT INTO earnings (member, points) VALUES ($member, $points)
          ON CONFLICT (member) DO UPDATE SET points = EXCLUDED.points""".update.run(): Unit
}

object BillTable extends Table(Bill) {
  def read(guest: String)(using DbCon): Option[Bill.State] =
    sql"SELECT items, paid FROM bills WHERE guest = $guest".query[(Int, Int)].run().headOption.map(Bill.State(_, _))

  def ids(using DbCon): Vector[String] = sql"SELECT guest FROM bills ORDER BY number".query[String].run()

  def write(guest: String, bill: Bill.State)(using DbTx): Unit =
    sql"""INSERT INTO bills (guest, items, paid) VALUES ($guest, ${bill.items}, ${bill.paid})
          ON CONFLICT (guest) DO UPDATE SET items = EXCLUDED.items, paid = EXCLUDED.paid""".update.run(): Unit
}

object CellTable extends Table(Cell) {
  def read(id: String)(using DbCon): Option[Cell.State]      = None
  def ids(using DbCon): Vector[String]                       = Vector.empty
  def write(id: String, state: Cell.State)(using DbTx): Unit = ()
}

// Their names are encoded in those of their classes, or look as if they were.
object Tills {
  enum Count[+E, +A] {
    case Points(points: Int) extends Count[Nothing, Unit]
  }

  abstract class Till extends puredomain.Aggregate[String, Unit] {
    type State           = Int
    type Command[+E, +A] = Count[E, A]

    def initial: State = 0

    def handle[E, A](command: Command[E, A]): Decide[E, A] = command match {
      case Count.Points(points) => update(_ + points)
    }
  }

  object `Till/EU` extends Till
  object updates   extends Till

  class TillTable(till: Till) extends Table(till) {
    export EarningsTable.{read, write}
    def ids(using DbCon): Vector[String] = Vector.empty
  }
}

// Deposits the points that a member earns.
object Savings extends puredomain.Policy(Account) {
  override val retries = puredomain.Retries(attempts = 2, first = puredomain.seconds(0), max = puredomain.seconds(0))
  val on               = from(Points) {
    case (member, Points.Event.Earned(points)) => send(Account(AccountId(member), Account.Command.Deposit(points)))
  }
}

val Saving = puredomain.Model(Points, Account)(Savings)

// A store that keeps the accounts and the earnings in tables of the application.
trait PostgresTables extends Postgres {
  override protected def newStore(dataSource: DataSource): PostgresStore = {
    Transactor(dataSource).transact {
      sql"CREATE TABLE IF NOT EXISTS accounts (id text PRIMARY KEY, balance smallint NOT NULL CHECK (balance <= 1000), open boolean NOT NULL)".update
        .run(): Unit
      sql"CREATE TABLE IF NOT EXISTS earnings (member text PRIMARY KEY, points int NOT NULL)".update.run(): Unit
      sql"CREATE TABLE IF NOT EXISTS bills (guest text PRIMARY KEY, items int NOT NULL, paid int NOT NULL, number serial)".update.run(): Unit
    }
    PostgresStore(dataSource, tables = List(AccountTable, EarningsTable, BillTable, CellTable))
  }
}

class PostgresTablesConcurrencySpec  extends ConcurrencySpec with PostgresTables
class PostgresTablesTransactionsSpec extends TransactionsSpec with PostgresTables
class PostgresTablesRebuildSpec      extends RebuildSpec with PostgresTables
class PostgresTablesFillSpec         extends FillSpec with PostgresTables
class PostgresTablesDeletionSpec     extends DeletionSpec with PostgresTables

class PostgresTablesSpec extends RuntimeSuite with PostgresTables {
  import Account.Command.{Close, Deposit}

  private val alice                         = AccountId("alice")
  private var pool: DataSource              = scala.compiletime.uninitialized
  private def query[A](run: DbCon ?=> A): A = Transactor(pool).connect(run)
  private def rows                          = query(sql"SELECT id, balance, open FROM accounts".query[(String, Int, Boolean)].run())

  override protected def newStore(dataSource: DataSource): PostgresStore = {
    pool = dataSource
    super.newStore(dataSource)
  }

  private def execute(statement: Frag): Unit = Transactor(pool).transact(statement.update.run()): Unit

  private def deposit(bank: Runtime[Bank.type], amount: Int) = Abort(bank.send(Account(alice, Deposit(amount))))

  test("states and views are in the tables of the application, where a query can join them") {
    val store           = newStore()
    val (bank, loyalty) = (Runtime(Bank, store), Runtime(Loyalty, store.node()))
    useRuntimes(bank, loyalty) {
      deposit(bank, 5): Unit
      loyalty.send(Points("alice", Points.Command.Earn(3))): Unit
      eventually(loyalty.read(Earnings("alice")), 3)
      assertEquals(
        query(sql"SELECT id, balance, points FROM accounts JOIN earnings ON member = id".query[(String, Int, Int)].run()),
        Vector(("alice", 5, 3))
      )
    }
  }

  test("a codec that is given only where the runtime is created is a failure if that of the table can't read its texts") {
    given JsonValueCodec[Account.State] = JsonCodecMaker.make(CodecMakerConfig.withFieldNameMapper(JsonCodecMaker.EnforcePascalCase))
    val store                           = newStore()
    val bank                            = Runtime(Bank, store)(using Formats.derived)
    useRuntimes(bank) {
      intercept[CodecFailure](deposit(bank, 5)): Unit
      assertEquals(rows, Vector.empty)
      execute(sql"INSERT INTO accounts (id, balance, open) VALUES ('alice', 100, true)")
      intercept[CodecFailure](bank.query(Account.balance(alice))): Unit
    }
  }

  test("a write that conflicts or that the table refuses changes nothing") {
    val store         = newStore()
    val (bank, other) = (Runtime(Bank, store), Runtime(Bank, store.node()))
    useRuntimes(bank, other) {
      assertEquals(deposit(bank, 5), Right(5))
      assertEquals(deposit(other, 10), Right(15))
      // It decides on a state that it cached before the other deposit.
      assertEquals(deposit(bank, 1), Right(16))
      intercept[CodecFailure](Abort(bank.send(Account(alice, Deposit(1000)), id = "1"))): Unit
      assertEquals(rows, Vector(("alice", 16, true)))
      // Postgres checks this constraint at the commit.
      execute(sql"ALTER TABLE accounts ADD CONSTRAINT one_open UNIQUE (open) DEFERRABLE INITIALLY DEFERRED")
      intercept[CodecFailure](Abort(bank.send(Account(AccountId("bob"), Deposit(1))))): Unit
      assertEquals(rows, Vector(("alice", 16, true)))
      // The refused deposit has no receipt, so its id is free.
      assertEquals(Abort(bank.send(Account(alice, Deposit(1)), id = "1")), Right(17))
    }
  }

  test("a write to a table that is missing is a failure of the store") {
    val bank = Runtime(Bank, newStore())
    useRuntimes(bank) {
      execute(sql"DROP TABLE accounts")
      intercept[StoreFailure](deposit(bank, 5)): Unit
    }
  }

  test("an event whose command the table refuses becomes a dead letter, and the policy goes on with the next one") {
    val saving = Runtime(Saving, newStore())
    useRuntimes(saving) {
      List(40000, 5).foreach(points => saving.send(Points("alice", Points.Command.Earn(points))): Unit)
      eventually(rows, Vector(("alice", 5, true)))
      assertEquals(saving.deadLetters.map(letter => (letter.event, letter.attempts)), List(("Earned(40000)", 2)))
    }
  }

  test("a state that was saved before its table was added moves there when it changes, and a node without the table then can't read it") {
    val connect = open()
    val after   = Runtime(Bank, connect())
    val before  = Runtime(Bank, PostgresStore(pool))
    useRuntimes(before, after) {
      assertEquals(deposit(before, 5), Right(5))
      assertEquals(after.query(Account.balance(alice)), 5)
      assertEquals(rows, Vector.empty)
      Abort(after.send(Account(alice, Close))): Unit
      assertEquals(rows, Vector(("alice", 5, false)))
      intercept[CodecFailure](before.query(Account.balance(alice))): Unit
    }
  }

  test("a state that its codec can't read back is a failure of the codec") {
    val cells = Runtime(Cells, newStore())
    useRuntimes(cells) {
      intercept[CodecFailure](cells.send(Cell("a", Cell.Command.Set(Cell.State.ReadFailure)))): Unit
    }
  }

  test("an aggregate has its states in its table whatever its name is") {
    newStore(): Unit
    val tables = List(Tills.`Till/EU`, Tills.updates).map(new Tills.TillTable(_))
    val till   = Runtime(Model(Tills.`Till/EU`, Tills.updates), PostgresStore(pool, tables = tables))
    useRuntimes(till) {
      till.send(Tills.`Till/EU`("a", Tills.Count.Points(1)))
      till.send(Tills.updates("b", Tills.Count.Points(2)))
      assertEquals(query(List("a", "b").map(EarningsTable.read)), List(1, 2).map(Some(_)))
    }
  }

  test("an event-sourced aggregate can't have a table") {
    assert(compileErrors("abstract class PointsTable extends Table(Points)").contains("match arguments (fixtures.Points.type)"))
  }

  test("an instance starts from the row that the application had before, and reads it again until a command changes it") {
    val store = newStore()
    execute(sql"INSERT INTO accounts (id, balance, open) VALUES ('alice', 100, false)")
    val bank  = Runtime(Bank, store)
    useRuntimes(bank) {
      assertEquals(bank.query(Account.balance(alice)), 100)
      // With an id, a command that is rejected writes its receipt.
      assertEquals(Abort(bank.send(Account(alice, Deposit(5)), id = "1")), Left(Account.Closed))
      assertEquals(rows, Vector(("alice", 100, false)))
      execute(sql"UPDATE accounts SET balance = 50, open = true WHERE id = 'alice'")
      assertEquals(bank.query(Account.balance(alice)), 50)
      assertEquals(deposit(bank, 5), Right(55))
      assertEquals(rows, Vector(("alice", 55, true)))
    }
  }

  test("a command that is rejected while its instance is deleted is decided again, even when only the application had the row") {
    val (store, gate) = (newStore(), new Gate)
    execute(sql"INSERT INTO accounts (id, balance, open) VALUES ('alice', 100, false)")
    val (bank, other) = (Runtime(Bank, store), Runtime(Bank, store.node()))
    store.before = { case WatchedStore.Call.Write if !gate.isReached => gate.pass() }
    useRuntimes(bank, other) {
      val outcome = start(Abort(bank.send(Account(alice, Deposit(5)), id = "1"))).result
      gate.waitUntilReached()
      other.delete(Account, alice)
      gate.open()
      assertEquals(outcome.get(10, SECONDS), Right(5))
    }
  }

  test("a row that the application had before can have a long id") {
    val bank = Runtime(Bank, newStore())
    val bob  = AccountId("bob" * 200)
    useRuntimes(bank) {
      execute(sql"INSERT INTO accounts (id, balance, open) VALUES (${bob.value}, 100, true), ('alice', 1, true)")
      assertEquals(bank.query(Account.balance(bob)), 100)
      (1 to 2).foreach(n => assertEquals(Abort(bank.send(Account(bob, Deposit(1)))), Right(100 + n)))
      bank.delete(Account, bob)
      assertEquals(rows.toSet, Set((bob.value, 0, true), ("alice", 1, true)))
    }
  }

  test("commands that are sent at the same time to a row that the application had before are all applied") {
    val store = newStore()
    execute(sql"INSERT INTO accounts (id, balance, open) VALUES ('alice', 100, true)")
    val nodes = List.fill(4)(Runtime(Bank, store.node()))
    useRuntimes(nodes*) {
      runTogether(List.tabulate(20)(i => () => deposit(nodes(i % 4), 1))): Unit
      assertEquals(rows, Vector(("alice", 120, true)))
    }
  }

  test("a transaction starts from the rows that the application had before, and one whose row is refused saves nothing") {
    val bank = Runtime(Banking, newStore())
    val bob  = AccountId("bob")
    execute(sql"INSERT INTO accounts (id, balance, open) VALUES ('alice', 100, true)")
    useRuntimes(bank) {
      assertEquals(Abort(bank.send(Share(1, List(alice, bob)))), Right(List(101, 1)))
      intercept[CodecFailure](Abort(bank.send(Share(1000, List(bob, alice))))): Unit
      assertEquals(rows.sorted, Vector(("alice", 101, true), ("bob", 1, true)))
    }
  }

  for (
    (table, told, row) <- List(
                            (AccountTable, "has the initial state in its row", Vector(("alice", 0, true))),
                            (AccountTableWithDelete, "has no row if its table removes it", Vector.empty)
                          )
  )
    test(s"a deleted instance $told, even when the application had the row before, and can be used again") {
      newStore(): Unit
      execute(sql"INSERT INTO accounts (id, balance, open) VALUES ('alice', 100, false)")
      def open()        = Runtime(Bank, PostgresStore(pool, tables = List(table)))
      val (bank, other) = (open(), open())
      useRuntimes(bank, other) {
        (1 to 2).foreach { _ =>
          bank.delete(Account, alice)
          assertEquals((rows, other.query(Account.balance(alice))), (row, 0))
          assertEquals(deposit(other, 5), Right(5))
          assertEquals(rows, Vector(("alice", 5, true)))
        }
      }
    }

  test("the keys of a view are listed with the values that the table of the application has") {
    val loyalty = Runtime(Loyalty, newStore())
    useRuntimes(loyalty) {
      List("alice" -> 1, "bob" -> 2, "alice" -> 3).foreach((member, points) => loyalty.send(Points(member, Points.Command.Earn(points))): Unit)
      eventually(loyalty.read(Earnings.oldest(10)).values.toSet, Set("alice" -> 4, "bob" -> 2))
      execute(sql"UPDATE earnings SET points = 5 WHERE member = 'bob'")
      assertEquals(loyalty.read(Earnings.oldest(10)).values.toSet, Set("alice" -> 4, "bob" -> 5))
    }
  }

  test("a view doesn't start from a row that the application had before") {
    val store   = newStore()
    execute(sql"INSERT INTO earnings (member, points) VALUES ('alice', 50)")
    val loyalty = Runtime(Loyalty, store)
    useRuntimes(loyalty) {
      assertEquals(List("alice", "alice" * 200).map(member => loyalty.read(Earnings(member))), List(0, 0))
      loyalty.send(Points("alice", Points.Command.Earn(3))): Unit
      eventually(loyalty.read(Earnings("alice")), 3)
    }
  }

  test("a state whose row is missing is a failure, and doesn't start again from the initial state") {
    val store         = newStore()
    val (bank, other) = (Runtime(Bank, store), Runtime(Bank, store.node()))
    useRuntimes(bank, other) {
      assertEquals(deposit(bank, 5), Right(5))
      execute(sql"DELETE FROM accounts")
      intercept[StoreFailure](other.query(Account.balance(alice))): Unit
    }
  }

  test("a fill covers the rows that the application had before, first and in the order of the ids, unless a command has changed or deleted them") {
    val store  = newStore()
    execute(sql"INSERT INTO bills (guest, items, paid) VALUES ('dan', 1, 1), ('bob', 1, 2), ('ann', 1, 3), ('eve', 1, 4), ('cat', 1, 5)")
    val before = Runtime(Restaurant, store.node())
    useRuntimes(before) {
      before.send(Bill("dan", Bill.Command.Pay(1))): Unit
      before.delete(Bill, "bob")
      // This checks the row, and changes nothing.
      assertEquals(Abort(before.send(Bill("cat", Bill.Command.Refund(6)), id = "1")), Left(Bill.TooMuch(5)))
      val after = Runtime(FillSpec.Diner, store)
      useRuntimes(after) {
        val bills = Vector("ann" -> 3, "eve" -> 4, "cat" -> 5, "dan" -> 2)
        eventually(
          filled(after.read(Visits.oldest(10)).values),
          Some(bills.map((guest, paid) => guest -> List(s"had 1 items and paid $paid")))
        )
        eventually(filled(after.read(Income("all"))), Some(14))
        before.send(Bill("eve", Bill.Command.Pay(1))): Unit
        eventually(after.read(Visits("eve")), List("had 1 items and paid 4", "paid 1"))
      }
    }
  }

  test("a row that a command changes or deletes when a fill reaches it is counted once") {
    val store   = newStore()
    val model   = Model(Bill)(Visits)
    execute(sql"INSERT INTO bills (guest, items, paid) VALUES ('ann', 1, 1), ('bob', 1, 2), ('cat', 1, 3)")
    val isFirst = new AtomicBoolean(true)
    store.before = {
      case WatchedStore.Call.Write if isFirst.getAndSet(false) =>
        val other = Runtime(model, store.node()).tap(_.close())
        other.send(Bill("ann", Bill.Command.Pay(4))): Unit
        other.delete(Bill, "bob")
    }
    val node    = Runtime(model, store)
    useRuntimes(node) {
      eventually(
        filled(node.read(Visits.oldest(10)).values.toMap),
        Some(Map("ann" -> List("had 1 items and paid 1", "paid 4"), "bob" -> List("had 1 items and paid 2"), "cat" -> List("had 1 items and paid 3")))
      )
      assertEquals(node.send(Bill("ann", Bill.Command.Pay(1))), 6)
    }
  }

  test("a fill covers many rows once, when several runtimes start it after one that crashed in the middle, and new rows come before them") {
    val stores = { val first = newStore(); first :: List.fill(2)(first.node()) }
    val income = Model(Bill)(Income)
    execute(sql"INSERT INTO bills (guest, items, paid) SELECT 'guest ' || n, 1, 1 FROM generate_series(1, 150) AS n")
    crashAfter(120, stores.head)(Runtime(income, stores.head))
    val older  = Runtime(Restaurant, stores.head.node()).tap(_.close())
    (1 to 60).foreach(n => older.send(Bill(s"new $n", Bill.Command.Pay(1))): Unit)
    execute(sql"UPDATE bills SET number = -number WHERE guest LIKE 'new %'")
    val nodes  = runTogether(stores.tail.map(store => () => Runtime(income, store)))
    useRuntimes(nodes*) {
      eventually(filled(nodes.head.read(Income("all"))), Some(210))
      assertEquals(nodes.head.read(Income.oldest(4)).values.map(_(0)).filter(_ != "all"), Vector("guest 1", "guest 2", "guest 3"))
    }
  }

  test("a fill ends even if a row that the table lists is missing when the fill reaches it") {
    val store  = newStore()
    val income = Model(Bill)(Income)
    execute(sql"INSERT INTO bills (guest, items, paid) VALUES ('ann', 1, 1), ('bob', 1, 2)")
    store.before = { case WatchedStore.Call.Write => execute(sql"DELETE FROM bills WHERE guest = 'ann'") }
    val node   = Runtime(income, store)
    useRuntimes(node)(eventually(filled(node.read(Income("all"))), Some(2)))
  }

  test("a view without a `fill` can't start while the table has rows") {
    val store = newStore()
    execute(sql"INSERT INTO bills (guest, items, paid) VALUES ('ann', 1, 1)")
    val error = intercept[IllegalArgumentException](Runtime(Model(Bill)(FillSpec.WithoutFill), store))
    assert(error.getMessage.startsWith("WithoutFill is new and reads Bill, which already has instances"), error)
  }
}
