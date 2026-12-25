package app

import javax.sql.DataSource

import puredomain.postgres.PostgresStore
import puredomain.runtime.Store.{Change, Key}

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

  test("a store with another name for one of its tables creates it, with its index") {
    val names   = relations { dataSource =>
      PostgresStore(dataSource): Unit
      PostgresStore(dataSource, keys = "Tbl.Key"): Unit
      PostgresStore(dataSource, entries = "Tbl\"StreamEntry"): Unit
    }
    val keys    = Set("puredomain_keys", "Tbl.Key").flatMap(name => Set(name, s"${name}_pkey", s"${name}_wake"))
    val entries = Set("puredomain_stream_entries", "Tbl\"StreamEntry").flatMap(name => Set(name, s"${name}_pkey"))
    assertEquals(names, keys ++ entries)
  }
}

// Names that Postgres would change or refuse without quotes.
class PostgresNamesSpec extends PostgresStoreSpec {
  override protected def newStore(dataSource: DataSource): PostgresStore =
    PostgresStore(dataSource, keys = "Tbl.Key", entries = "Tbl\"StreamEntry")
}

class PostgresConcurrencySpec extends ConcurrencySpec with Postgres
class PostgresBackgroundSpec  extends BackgroundSpec with Postgres
class PostgresRebuildSpec     extends RebuildSpec with Postgres
class PostgresPoliciesSpec    extends PoliciesSpec with Postgres
class PostgresSendingSpec     extends SendingSpec with Postgres
class PostgresIsolationSpec   extends IsolationSpec with Postgres

// A database or a pool can use this level by default. Postgres then stops more of the concurrent transactions.
class PostgresSerializableSpec extends StoreSpec with Postgres {
  override protected def isolation: Option[String] = Some("TRANSACTION_SERIALIZABLE")
}
