package app

import crucible.runtime.Store.{Change, Key, Partition}

class PostgresStoreSpec extends StoreSpec with Postgres {
  test("a node whose role can't create tables uses those that exist") {
    assert(openAsWriter().write(Partition("test", "1"), Map(Key("1") -> Change(put = Some("2")))))
  }

  test("a store whose schema comes before that of another one has its own tables") {
    val (partition, key) = (Partition("test", "1"), Key("1"))
    val (first, second)  = openInFrontOfAnother()
    assert(second.write(partition, Map(key -> Change(put = Some("2")))))
    assertEquals(first.get(partition, Set(key)), Map.empty)
  }
}

class PostgresConcurrencySpec extends ConcurrencySpec with Postgres
class PostgresBackgroundSpec  extends BackgroundSpec with Postgres
class PostgresRebuildSpec     extends RebuildSpec with Postgres
class PostgresPoliciesSpec    extends PoliciesSpec with Postgres
class PostgresSendingSpec     extends SendingSpec with Postgres
class PostgresIsolationSpec   extends IsolationSpec with Postgres

// A database or a pool can default to this level, at which Postgres stops more of the transactions that run at the same time.
class PostgresSerializableSpec extends StoreSpec with Postgres {
  override protected def isolation: Option[String] = Some("TRANSACTION_SERIALIZABLE")
}
