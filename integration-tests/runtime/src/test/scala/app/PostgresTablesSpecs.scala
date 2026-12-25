package app

import javax.sql.DataSource

import com.augustnagro.magnum.{sql, DbCon, DbTx, Transactor}
import com.github.plokhotnyuk.jsoniter_scala.core.JsonValueCodec
import com.github.plokhotnyuk.jsoniter_scala.macros.{CodecMakerConfig, JsonCodecMaker}
import fixtures.*

import puredomain.postgres.{PostgresStore, Table}
import puredomain.runtime.*

object AccountTable extends Table(Account) {
  def read(id: AccountId)(using DbCon): Option[Account.State] =
    sql"SELECT balance, open FROM accounts WHERE id = ${id.value}".query[(Int, Boolean)].run().headOption.map(Account.State(_, _))

  def write(id: AccountId, account: Account.State)(using DbTx): Unit =
    sql"""INSERT INTO accounts (id, balance, open) VALUES (${id.value}, ${account.balance}, ${account.open})
          ON CONFLICT (id) DO UPDATE SET balance = EXCLUDED.balance, open = EXCLUDED.open""".update.run(): Unit
}

object EarningsTable extends Table(Earnings) {
  def read(member: String)(using DbCon): Option[Int] =
    sql"SELECT points FROM earnings WHERE member = $member".query[Int].run().headOption

  def write(member: String, points: Int)(using DbTx): Unit =
    sql"""INSERT INTO earnings (member, points) VALUES ($member, $points)
          ON CONFLICT (member) DO UPDATE SET points = EXCLUDED.points""".update.run(): Unit
}

object CellTable extends Table(Cell) {
  def read(id: String)(using DbCon): Option[Cell.State]      = None
  def write(id: String, state: Cell.State)(using DbTx): Unit = ()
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
    }
    PostgresStore(dataSource, tables = List(AccountTable, EarningsTable, CellTable))
  }
}

class PostgresTablesConcurrencySpec extends ConcurrencySpec with PostgresTables
class PostgresTablesRebuildSpec     extends RebuildSpec with PostgresTables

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

  test("a codec that is given only where the runtime is created doesn't change what the table gets") {
    given JsonValueCodec[Account.State] = JsonCodecMaker.make(CodecMakerConfig.withFieldNameMapper(JsonCodecMaker.EnforcePascalCase))
    val store                           = newStore()
    val bank                            = Runtime(Bank, store)(using Formats.derived)
    val other                           = Runtime(Bank, store.node())(using Formats.derived)
    useRuntimes(bank, other) {
      assertEquals(deposit(bank, 5), Right(5))
      assertEquals(rows, Vector(("alice", 5, true)))
      assertEquals(other.query(Account.balance(alice)), 5)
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
      // The refused deposit has no receipt, so its id is free.
      assertEquals(Abort(bank.send(Account(alice, Deposit(1)), id = "1")), Right(17))
    }
  }

  test("a write to a table that is missing is a failure of the store") {
    val bank = Runtime(Bank, newStore())
    useRuntimes(bank) {
      Transactor(pool).transact(sql"DROP TABLE accounts".update.run()): Unit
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

  test("an event-sourced aggregate can't have a table") {
    assert(compileErrors("abstract class PointsTable extends Table(Points)").contains("Required: puredomain.StateKeeper"))
  }

  test("a state whose row is missing is a failure, and doesn't start again from the initial state") {
    val store         = newStore()
    val (bank, other) = (Runtime(Bank, store), Runtime(Bank, store.node()))
    useRuntimes(bank, other) {
      assertEquals(deposit(bank, 5), Right(5))
      Transactor(pool).transact(sql"DELETE FROM accounts".update.run()): Unit
      intercept[StoreFailure](other.query(Account.balance(alice))): Unit
    }
  }
}
