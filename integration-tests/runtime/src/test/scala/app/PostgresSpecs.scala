package app

import java.util.concurrent.TimeUnit.SECONDS
import javax.sql.DataSource

import scala.annotation.tailrec
import scala.concurrent.duration.{Deadline, Duration, DurationInt}

import com.augustnagro.magnum.{sql, DbCon, SqlLiteral, Transactor}
import fixtures.{Account, AccountId, Bank, Points}

import puredomain.postgres.PostgresStore
import puredomain.runtime.{Abort, Runtime, StoreFailure}
import puredomain.runtime.Store.{Change, Key, Wake}

class PostgresStoreSpec extends StoreSpec with Postgres {
  test("a node whose role can't create tables uses those that exist") {
    assert(openAsWriter().write(Map(Key("1", "1") -> Change(put = Some("2")))))
  }

  test("a store whose schema comes before that of another one has its own tables") {
    val key             = Key("1", "1")
    val (first, second) = openInFrontOfAnother()
    assert(second.write(Map(key -> Change(put = Some("2")))))
    assertEquals(first.get(Set(key)), Map.empty)
  }

  test("each write that is done waits for the disk, even after one that conflicts on the same connection") {
    val key = Key("1", "1")
    assertEquals(
      syncs { store =>
        assert(store.write(Map(key -> Change(put = Some("2")))))
        assert(!store.write(Map(key -> Change(expect = Some(0L), put = Some("3")))))
        assert(store.write(Map(key -> Change(expect = Some(1L), put = Some("3")))))
      },
      List("on", "on")
    )
  }

  test("a store with another name for one of its tables creates it, with its indexes") {
    val names   = relations { dataSource =>
      PostgresStore(dataSource): Unit
      PostgresStore(dataSource, keys = "Tbl.Key"): Unit
      PostgresStore(dataSource, entries = "Tbl\"StreamEntry"): Unit
    }
    val keys    = Set("puredomain_keys", "Tbl.Key").flatMap(name => Set("", "_pkey", "_wake", "_due", "_expiry", "_rank", "_group").map(name + _))
    val entries = Set("puredomain_stream_entries", "Tbl\"StreamEntry").flatMap(name => Set(name, s"${name}_pkey"))
    assertEquals(names, keys ++ entries)
  }
}

// Names that Postgres would change or refuse without quotes.
class PostgresNamesSpec extends PostgresStoreSpec {
  override protected def newStore(dataSource: DataSource): PostgresStore =
    PostgresStore(dataSource, keys = "Tbl.Key", entries = "Tbl\"StreamEntry")
}

class PostgresConcurrencySpec  extends ConcurrencySpec with Postgres
class PostgresTransactionsSpec extends TransactionsSpec with Postgres
class PostgresBackgroundSpec   extends BackgroundSpec with Postgres
class PostgresRebuildSpec      extends RebuildSpec with Postgres
class PostgresFillSpec         extends FillSpec with Postgres
class PostgresLagSpec          extends LagSpec with Postgres
class PostgresSendingSpec      extends SendingSpec with Postgres
class PostgresIsolationSpec    extends IsolationSpec with Postgres
class PostgresDeletionSpec     extends DeletionSpec with Postgres
class PostgresSnapshotsSpec    extends SnapshotsSpec with Postgres

// The outcomes of policies stay as long as they are needed, even if the store keeps those of the application for no time.
class PostgresPoliciesSpec extends PoliciesSpec with Postgres {
  override protected def newStore(dataSource: DataSource): PostgresStore = PostgresStore(dataSource, keepOutcomes = Duration.Zero)
}

// A store removes the old outcomes at its first take, so a test connects a new one to remove them.
class PostgresOutcomesSpec extends RuntimeSuite with Postgres {
  private def take(store: PostgresStore) = store.take(Set("1"), 1.minute, limit = 1).map(_.key)

  test("a command sent again with its id is a new command once the store has removed its outcome") {
    val pool                            = newPool()
    def connect(keepOutcomes: Duration) = new WatchedStore(() => PostgresStore(pool, keepOutcomes = keepOutcomes), activity)
    val nodes                           = List(0.seconds, 1.hour, Duration.Inf).map(connect)
    val banks                           = nodes.map(Runtime(Bank, _))
    // Then they don't remove anything.
    banks.foreach(_.close())
    def deposit()                       =
      banks.zipWithIndex.map((bank, n) => Abort(bank.send(Account(AccountId("alice"), Account.Command.Deposit(10)), id = n.toString)))
    (1 to 2).foreach(_ => assertEquals(deposit(), List(10, 20, 30).map(Right(_))))
    useRuntimes(Runtime(Bank, connect(7.days)))(eventually(nodes.map(_.outcomes), List(0, 1, 1)))
    assertEquals(deposit(), List(40, 20, 30).map(Right(_)))
  }

  test("a rejected command that holds its instance while a deletion waits for it leaves no outcome") {
    val pool                                                                                = newPool()
    val store                                                                               = PostgresStore(pool)
    val (bank, other)                                                                       = (Runtime(Bank, store), Runtime(Bank, store))
    val (loyalty, others)                                                                   = (Runtime(RebuildSpec.NoView, store), Runtime(RebuildSpec.NoView, store))
    val alice                                                                               = AccountId("alice")
    val lock                                                                                = 21
    @tailrec def waiterOf(other: Int, end: Deadline = 10.seconds.fromNow)(using DbCon): Int =
      sql"SELECT pid FROM pg_locks WHERE NOT granted AND $other = ANY (pg_blocking_pids(pid))".query[Int].run().headOption match {
        case Some(pid) => pid
        case None      =>
          assert(end.hasTimeLeft(), "nothing waits")
          waiterOf(other, end)
      }
    // The command waits for the lock before it commits, and the deletion then waits for the command.
    def runBoth[A](command: => A)(deletion: => Unit): A                                     = {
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
        sql"""CREATE TRIGGER wait AFTER INSERT ON puredomain_keys FOR EACH ROW WHEN (starts_with(NEW.name, '["receipt"'))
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

  test("a store removes many old outcomes a part at a time, then waits before it looks for others, and never does with Duration.Inf") {
    val pool                      = newPool()
    val store                     = PostgresStore(pool, keepOutcomes = 0.seconds)
    val keys                      = (1 to 1001).map(n => Key("2", n.toString))
    def add(keys: Seq[Key])       = assert(store.write(keys.map(_ -> Change(put = Some("3"), isTemporary = true)).toMap))
    def left(node: PostgresStore) = {
      take(node): Unit
      store.get(keys.toSet).size
    }
    add(keys)
    assertEquals(left(PostgresStore(pool, keepOutcomes = Duration.Inf)), 1001)
    val node                      = PostgresStore(pool)
    assertEquals(List.fill(2)(left(node)), List(1, 0))
    add(keys.take(1))
    assertEquals(left(node), 1)
  }

  test("a store that fails to remove the old outcomes still takes keys after it") {
    val pool         = newPool()
    val (store, key) = (PostgresStore(pool), Key("1", "1"))
    assert(store.write(Map(key -> Change(wake = Some(Wake.Start)))))
    Transactor(pool).transact(sql"ALTER TABLE puredomain_keys DROP COLUMN expiry".update.run()): Unit
    intercept[StoreFailure](take(store)): Unit
    assertEquals(take(store), Vector(key))
  }
}

// A database or a pool can use this level by default. Postgres then stops more of the concurrent transactions.
class PostgresSerializableSpec extends StoreSpec with Postgres {
  override protected def isolation: Option[String] = Some("TRANSACTION_SERIALIZABLE")
}
