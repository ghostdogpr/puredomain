package app

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit.SECONDS

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.chaining.*

import com.augustnagro.magnum.{sql, SqlLiteral, Transactor}
import com.zaxxer.hikari.metrics.IMetricsTracker
import fixtures.{Account, AccountId, Bank, Points}

import puredomain.Model
import puredomain.postgres.PostgresStore
import puredomain.runtime.{Abort, CodecFailure, Runtime, Store}
import puredomain.runtime.Store.{Key, Row}

class PostgresStoreSpec extends StoreSpec with Postgres {
  test("a node whose role can't create tables uses those that exist") {
    assert(openAsWriter().write(put = Map(Key("1", "1") -> "2")))
  }

  test("a store whose schema comes before that of another one has its own tables") {
    val key             = Key("1", "1")
    val (first, second) = openInFrontOfAnother()
    assert(second.write(put = Map(key -> "2")))
    assertEquals(first.get(Set(key)), Map.empty)
  }

  test("each write that is done waits for the disk, even after one that conflicts on the same connection") {
    val key = Key("1", "1")
    assertEquals(
      syncs { store =>
        assert(store.write(put = Map(key -> "2")))
        assert(!store.write(expect = Map(key -> 0L), put = Map(key -> "3")))
        assert(store.write(expect = Map(key -> 1L), put = Map(key -> "3")))
      },
      List("on", "on")
    )
  }

  test("a store with another name for its table creates it, with its indexes") {
    // Postgres cuts a name to 63 characters.
    val long     = "t" * 70
    val names    = relations { dataSource =>
      PostgresStore(dataSource): Unit
      List("Tbl\"Row.s", long, long).foreach(name => PostgresStore(dataSource, rows = name): Unit)
    }
    val suffixes = Set("", "_pkey", "_group_ready_idx", "_group_due_idx")
    assertEquals(names, Set("puredomain_rows", "Tbl\"Row.s", long).flatMap(name => suffixes.map(suffix => name.take(63 - suffix.length) + suffix)))
  }

  for ((what, put) <- List(("checks", Map.empty[Key, String]), ("changes", Map(Key("1", "1") -> "3"))))
    test(s"a write that $what a row doesn't create it again if it waited for a write that removes it") {
      val pool         = newPool()
      val (key, other) = (Key("1", "1"), Key("2", "1"))
      val store        = newStore(pool)
      assert(store.write(put = Map(key -> "2")))
      val table        = SqlLiteral(s"\"${tableName.replace("\"", "\"\"")}\"")
      val isDone       = Transactor(pool).transact {
        sql"""DELETE FROM $table WHERE "group" = '1'""".update.run(): Unit
        val isDone = start(store.write(expect = Map(key -> 1L), put = put + (other -> "4"))).result
        waiterOf(sql"SELECT pg_backend_pid()".query[Int].run().head): Unit
        isDone
      }
      assertEquals(isDone.get(10, SECONDS), false)
      assertEquals(store.get(Set(key, other)), Map.empty)
      assert(store.write(expect = Map(key -> 0L), put = Map(key -> "5")))
      assertEquals(store.get(Set(key)), Map(key -> Row(1L, "5")))
    }

  test("a write that waited for a change of the times of a row still finds the version that it expects") {
    val pool   = newPool()
    val keys   = List(Key("1", "1"), Key("2", "1"))
    val store  = newStore(pool)
    assert(store.write(put = keys.map(_ -> "2").toMap))
    val table  = SqlLiteral(s"\"${tableName.replace("\"", "\"\"")}\"")
    val isDone = Transactor(pool).transact {
      sql"""UPDATE $table SET held = 1, due = 1 WHERE "group" = '1'""".update.run(): Unit
      val isDone = start(store.write(expect = keys.map(_ -> 1L).toMap, put = keys.map(_ -> "3").toMap)).result
      waiterOf(sql"SELECT pg_backend_pid()".query[Int].run().head): Unit
      isDone
    }
    assertEquals(isDone.get(10, SECONDS), true)
    assertEquals(store.get(keys.toSet), keys.map(_ -> Row(2L, "3")).toMap)
    assertEquals(store.take(Set("1"), 1.minute, limit = 1), Vector(keys.head -> Row(3L, "3")))
  }

  test("a connection is closed on a thread without interrupts, even if the caller is interrupted meanwhile") {
    val pool   = newPool()
    val caller = Thread.currentThread()
    val closes = new ConcurrentLinkedQueue[Boolean]
    // The pool calls it during each close.
    pool.setMetricsTrackerFactory { (_, _) =>
      new IMetricsTracker {
        override def recordConnectionUsageMillis(millis: Long): Unit = {
          caller.interrupt()
          closes.add(Thread.currentThread().isInterrupted): Unit
        }
      }
    }
    try {
      val store = newStore(pool)
      assert(Thread.interrupted())
      assert(store.write(put = Map(Key("1", "1") -> "2")))
      assert(Thread.interrupted())
      assertEquals(closes.asScala.toList, List(false, false))
    } finally Thread.interrupted(): Unit
  }
}

class PostgresNamesSpec extends PostgresStoreSpec {
  override protected def tableName: String = "Tbl\"Row.s"
}

class PostgresConcurrencySpec  extends ConcurrencySpec with Postgres
class PostgresTransactionsSpec extends TransactionsSpec with Postgres

class PostgresOutcomesSpec extends RuntimeSuite with Postgres {
  test("a rejected command that holds its instance while a deletion waits for it leaves no outcome") {
    val pool                                            = newPool()
    val store                                           = PostgresStore(pool)
    val (bank, other)                                   = (Runtime(Bank, store), Runtime(Bank, store))
    val (loyalty, others)                               = (Runtime(RebuildSpec.NoView, store), Runtime(RebuildSpec.NoView, store))
    val alice                                           = AccountId("alice")
    val lock                                            = 21
    // The command waits for the lock before it commits, and the deletion then waits for the command.
    def runBoth[A](command: => A)(deletion: => Unit): A = {
      val (outcome, end) = Transactor(pool).transact {
        sql"SELECT 1 FROM pg_advisory_xact_lock($lock)".query[Int].run(): Unit
        val outcome = start(command).result
        val holder  = waiterOf(sql"SELECT pg_backend_pid()".query[Int].run().head)
        val end     = start(deletion).result
        waiterOf(holder): Unit
        (outcome, end)
      }
      end.get(10, SECONDS)
      outcome.get(10, SECONDS)
    }
    useRuntimes(bank, other, loyalty, others) {
      Transactor(pool).transact {
        sql"""CREATE FUNCTION wait() RETURNS trigger LANGUAGE plpgsql AS
              ${SqlLiteral(s"'BEGIN PERFORM pg_advisory_xact_lock($lock); RETURN NULL; END'")}""".update.run(): Unit
        sql"""CREATE TRIGGER wait AFTER INSERT ON puredomain_rows FOR EACH ROW WHEN (NEW."group" = '["command"]')
              EXECUTE FUNCTION wait()""".update.run(): Unit
      }
      val withdrawal = runBoth(Abort(bank.send(Account(alice, Account.Command.Withdraw(1)), id = "1")))(other.delete(Account, alice))
      assertEquals(withdrawal, Left(Account.Insufficient(alice, 0)))
      val spending   = runBoth(Abort(loyalty.send(Points("ann", Points.Command.Spend(1)), id = "1")))(others.delete(Points, "ann"))
      assertEquals(spending, Left(Points.NotEnough(0)))
      assertEquals(Abort(bank.send(Account(alice, Account.Command.Deposit(1)), id = "1")), Right(1))
      assertEquals(Abort(loyalty.send(Points("ann", Points.Command.Earn(1)), id = "1")), Right(1))
    }
  }
}

// A database or a pool can use this level by default. Postgres then stops more of the concurrent transactions.
class PostgresSerializableSpec extends StoreSpec with Postgres {
  override protected def isolation: Option[String] = Some("TRANSACTION_SERIALIZABLE")
}

// The rows of the group `one` have their own partition, so the first row of each partition has the same ctid.
class PostgresPartitionsSpec extends StoreSpec with Postgres {
  override def open(): () => Store = {
    val pool = newPool()
    PostgresStore(pool, rows = "model"): Unit
    Transactor(pool).transact {
      sql"""CREATE TABLE puredomain_rows (LIKE model INCLUDING ALL) PARTITION BY LIST ("group")""".update.run(): Unit
      sql"""CREATE TABLE ones PARTITION OF puredomain_rows FOR VALUES IN ('["one"]')""".update.run(): Unit
      sql"CREATE TABLE others PARTITION OF puredomain_rows DEFAULT".update.run(): Unit
    }
    () => newStore(pool)
  }
}

trait PostgresTables extends Postgres with Tables {
  protected def createTables: List[String] = List(
    "CREATE TABLE IF NOT EXISTS accounts (id text PRIMARY KEY, balance smallint NOT NULL CHECK (balance <= 1000), open boolean NOT NULL)",
    "CREATE TABLE IF NOT EXISTS earnings (member text PRIMARY KEY, points int NOT NULL)",
    "CREATE TABLE IF NOT EXISTS bills (guest text PRIMARY KEY, items int NOT NULL, paid int NOT NULL, number int NOT NULL DEFAULT 0)"
  )
}

class PostgresTablesConcurrencySpec  extends ConcurrencySpec with PostgresTables
class PostgresTablesTransactionsSpec extends TransactionsSpec with PostgresTables
class PostgresTablesRebuildSpec      extends RebuildSpec with PostgresTables
class PostgresTablesFillSpec         extends FillSpec with PostgresTables
class PostgresTablesDeletionSpec     extends DeletionSpec with PostgresTables

class PostgresTablesSpec extends TablesSpec with PostgresTables {
  test("a fill covers many rows once, when several runtimes start it after one that crashed in the middle, and new rows come before them") {
    val stores = { val first = newStore(); first :: List.fill(2)(first.node()) }
    val income = Model(Bill)(Income)
    val bills  = (1 to 110).map(n => sql"(${s"guest $n"}, 1, 1, $n)").reduce((bills, bill) => sql"$bills, $bill")
    execute(sql"INSERT INTO bills (guest, items, paid, number) VALUES $bills")
    crashAfter(105, stores.head)(Runtime(income, stores.head))
    val older  = Runtime(Restaurant, stores.head.node()).tap(_.close())
    (1 to 5).foreach(n => older.send(Bill(s"new $n", Bill.Command.Pay(1))): Unit)
    val nodes  = runTogether(stores.tail.map(store => () => Runtime(income, store)))
    useRuntimes(nodes*) {
      eventually(filled(nodes.head.read(Income("all"))), Some(115))
      assertEquals(nodes.head.read(Income.oldest(4)).values.map(_(0)).filter(_ != "all"), Vector("guest 1", "guest 2", "guest 3"))
    }
  }

  test("a write that breaks a constraint that is checked at the commit changes nothing") {
    val bank = Runtime(Bank, newStore())
    useRuntimes(bank) {
      assertEquals(deposit(bank, 5), Right(5))
      execute(sql"ALTER TABLE accounts ADD CONSTRAINT one_open UNIQUE (open) DEFERRABLE INITIALLY DEFERRED")
      intercept[CodecFailure](Abort(bank.send(Account(AccountId("bob"), Account.Command.Deposit(1))))): Unit
      assertEquals(rows, Vector((alice.value, 5, true)))
    }
  }
}
