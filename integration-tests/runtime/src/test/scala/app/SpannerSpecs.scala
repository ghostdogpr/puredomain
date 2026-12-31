package app

import java.sql.SQLException

import scala.concurrent.duration.*

import com.augustnagro.magnum.{sql, DbTx, Transactor}
import fixtures.{Account, AccountId, Bank}

import puredomain.runtime.{CodecFailure, Runtime, StoreFailure}
import puredomain.runtime.Store.{Key, Row, Schedule}
import puredomain.spanner.SpannerStore

class SpannerStoreSpec extends StoreSpec with Spanner {
  private val key = Key("1", "1")

  test("a node uses the table that exists without any other statement than reads") {
    val newPool        = newDatabase()
    val (pool, reader) = (newPool(), newPool())
    reader.setReadOnly(true)
    intercept[SQLException](SpannerStore(reader)): Unit
    assert(SpannerStore(pool).write(put = Map(key -> "2")))
    assertEquals(SpannerStore(reader).get(Set(key)), Map(key -> Row(1L, "2")))
    intercept[StoreFailure](SpannerStore(reader).write(put = Map(key -> "3"))): Unit
  }

  test("stores with different names for their tables are separate") {
    val pool            = newDatabase().apply()
    val (first, second) = (SpannerStore(pool), SpannerStore(pool, rows = "shop_rows"))
    assert(second.write(put = Map(key -> "2"), schedule = Map(key -> Schedule.Wake((-1).minute))))
    assertEquals(first.get(Set(key)), Map.empty)
    assert(second.lag(Set("1")) >= 1.minute)
    assertEquals(second.take(Set("1"), 1.minute, limit = 1), Vector(key -> Row(2L, "2")))
  }

  test("a write that Spanner refuses changes nothing") {
    val store = open().apply()
    intercept[CodecFailure](store.write(put = Map(key -> "2", Key("1", "1" * 501) -> "3"))): Unit
    assertEquals(store.get(Set(key)), Map.empty)
  }
}

class SpannerConcurrencySpec  extends ConcurrencySpec with Spanner
class SpannerTransactionsSpec extends TransactionsSpec with Spanner

trait SpannerTables extends Tables with Spanner {
  protected def createTables: List[String] = List(
    "CREATE TABLE IF NOT EXISTS accounts (id STRING(MAX), balance INT64 NOT NULL, open BOOL NOT NULL, CHECK (balance <= 1000)) PRIMARY KEY (id)",
    "CREATE TABLE IF NOT EXISTS earnings (member STRING(MAX), points INT64 NOT NULL) PRIMARY KEY (member)",
    "CREATE TABLE IF NOT EXISTS bills (guest STRING(MAX), items INT64 NOT NULL, paid INT64 NOT NULL, number INT64 NOT NULL DEFAULT (0)) PRIMARY KEY (guest)"
  )
}

class SpannerTablesConcurrencySpec  extends ConcurrencySpec with SpannerTables
class SpannerTablesTransactionsSpec extends TransactionsSpec with SpannerTables
class SpannerTablesSpec             extends TablesSpec with SpannerTables {
  test("a row whose parent is missing is refused") {
    val pool = newDatabase().apply()
    val bank = Runtime(Bank, SpannerStore(pool, tables = List(new AccountTable)))
    Transactor(pool, _.setAutoCommit(true)).connect {
      List(
        sql"CREATE TABLE owners (id STRING(MAX)) PRIMARY KEY (id)",
        sql"CREATE TABLE accounts (id STRING(MAX), balance INT64 NOT NULL, open BOOL NOT NULL) PRIMARY KEY (id), INTERLEAVE IN PARENT owners"
      ).foreach(_.update.run(): Unit)
    }
    useRuntimes(bank)(intercept[CodecFailure](deposit(bank, 1)): Unit)
  }

  test("a write that changes no row is a failure and isn't tried forever, if the pool sends the statements in batches") {
    object Emptying extends AccountTable {
      override def write(id: AccountId, state: Account.State)(using DbTx): Unit = {
        sql"DELETE FROM accounts WHERE id = 'nobody'".update.run(): Unit
        super.write(id, state)
      }
    }
    val newPool = newDatabase()
    newStore(newPool()): Unit
    val pool = newPool()
    pool.addDataSourceProperty("auto_batch_dml", "true")
    val bank = Runtime(Bank, SpannerStore(pool, tables = List(Emptying)))
    useRuntimes(bank)(intercept[StoreFailure](deposit(bank, 1)): Unit)
  }
}
