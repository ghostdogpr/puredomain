package app

class SQLiteConcurrencySpec extends ConcurrencySpec with SQLite
class SQLiteBackgroundSpec  extends BackgroundSpec with SQLite
class SQLiteRebuildSpec     extends RebuildSpec with SQLite
class SQLitePoliciesSpec    extends PoliciesSpec with SQLite
class SQLiteSendingSpec     extends SendingSpec with SQLite
class SQLiteIsolationSpec   extends IsolationSpec with SQLite
