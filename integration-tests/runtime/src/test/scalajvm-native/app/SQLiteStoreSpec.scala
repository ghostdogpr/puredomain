package app

import java.sql.SQLException

import scala.concurrent.{Await, Future, Promise}
import scala.concurrent.duration.DurationInt
import scala.util.{Try, Using}

import fixtures.*
import org.sqlite.SQLiteDataSource

import crucible.runtime.{Abort, Runtime, StoreFailure}
import crucible.runtime.Store.{Change, Key, Partition, Value}

class SQLiteStoreSpec extends StoreSpec with SQLite {
  private val (partition, key) = (Partition("test", "1"), Key("1"))
  private val put              = Map(key -> Change(put = Some("2")))

  // Runs a statement on the connection of another process.
  private def execute[A](file: String)(statement: String)(during: => A): A = {
    val source = new SQLiteDataSource
    source.setUrl(s"jdbc:sqlite:$file")
    Using.resource(source.getConnection()) { connection =>
      Using.resource(connection.createStatement())(_.executeUpdate(statement): Unit)
      during
    }
  }

  private def start[A](run: => A): (thread: Thread, result: Future[A]) = {
    val result = Promise[A]()
    val thread = new Thread(() => result.complete(Try(run)): Unit)
    thread.start()
    (thread, result.future)
  }

  test("the state is there when the file is opened again") {
    val file  = newFile()
    val alice = AccountId("alice")
    Using.resource(connect(file))(store =>
      Using.resource(Runtime(Bank, store))(bank => Abort(bank.send(Account(alice, Account.Command.Deposit(10))))): Unit
    )
    Using.resource(connect(file))(store => Using.resource(Runtime(Bank, store))(bank => assertEquals(bank.query(Account.balance(alice)), 10)))
  }

  test("while another process holds the write lock, a store reads, and a write waits for the lock or an interruption") {
    val file    = newFile()
    val store   = connect(file)
    def write() = start(store.write(partition, put))
    val waiting = execute(file)("BEGIN IMMEDIATE") {
      val (waiting, interrupted) = (write(), write())
      Thread.sleep(100)
      assertEquals(store.get(partition, Set(key)), Map.empty)
      interrupted.thread.interrupt()
      assert(clue(intercept[StoreFailure](Await.result(interrupted.result, 10.seconds)).cause).isInstanceOf[InterruptedException])
      assert(!waiting.result.isCompleted)
      waiting
    }
    assert(Await.result(waiting.result, 10.seconds))
    assertEquals(store.get(partition, Set(key)), Map(key -> Value(1L, "2")))
  }

  test("a write that fails in the middle changes nothing, and the store still works") {
    val file  = newFile()
    val store = connect(file)
    execute(file)("DROP TABLE crucible_stream_entries")(())
    intercept[StoreFailure](store.write(partition, Map(key -> Change(put = Some("2"), append = Vector("3")))))
    assertEquals(store.get(partition, Set(key)), Map.empty)
    assert(store.write(partition, put))
    assertEquals(connect(file).get(partition, Set(key)), Map(key -> Value(1L, "2")))
  }

  test("a database without a file, which would lose everything, is refused") {
    List("", ":memory:").foreach(path => intercept[SQLException](connect(path)))
  }

  test("a store that is closed fails, and can be closed again") {
    val store = connect(newFile())
    store.close()
    store.close()
    intercept[StoreFailure](store.get(partition, Set(key)))
    intercept[StoreFailure](store.write(partition, put))
  }
}
