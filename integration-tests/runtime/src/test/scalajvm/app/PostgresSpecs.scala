package app

class PostgresStoreSpec       extends StoreSpec with Postgres
class PostgresConcurrencySpec extends ConcurrencySpec with Postgres
class PostgresBackgroundSpec  extends BackgroundSpec with Postgres
class PostgresPoliciesSpec    extends PoliciesSpec with Postgres
class PostgresSendingSpec     extends SendingSpec with Postgres
