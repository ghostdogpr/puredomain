package app

import javax.sql.DataSource

import scala.concurrent.duration.{Duration, DurationInt}

import com.augustnagro.magnum.{sql, Transactor}
import fixtures.{Account, AccountId, Bank}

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
    val keys    = Set("puredomain_keys", "Tbl.Key").flatMap(name => Set(name, s"${name}_pkey", s"${name}_wake", s"${name}_due", s"${name}_expiry"))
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
class PostgresLagSpec          extends LagSpec with Postgres
class PostgresSendingSpec      extends SendingSpec with Postgres
class PostgresIsolationSpec    extends IsolationSpec with Postgres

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
