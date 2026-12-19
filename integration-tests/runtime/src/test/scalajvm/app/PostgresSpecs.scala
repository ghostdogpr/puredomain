package app

class PostgresStoreSpec       extends StoreSpec with Postgres
class PostgresConcurrencySpec extends ConcurrencySpec with Postgres
class PostgresBackgroundSpec  extends BackgroundSpec with Postgres
class PostgresPoliciesSpec    extends PoliciesSpec with Postgres
class PostgresSendingSpec     extends SendingSpec with Postgres
class PostgresIsolationSpec   extends IsolationSpec with Postgres

// A database or a pool can default to this level, at which Postgres stops more of the transactions that run at the same time.
class PostgresSerializableSpec extends StoreSpec with Postgres {
  override protected def isolation: Option[String] = Some("TRANSACTION_SERIALIZABLE")
}
