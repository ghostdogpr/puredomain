package app

import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentLinkedQueue

import scala.jdk.CollectionConverters.*
import scala.util.Using

import crucible.sqlite.SQLiteStore

/**
  * SQLite, with a new file in its own directory for each store and a connection for each node. They are closed and deleted after
  * each test.
  */
trait SQLite extends munit.FunSuite with Stores {
  private val stores      = new ConcurrentLinkedQueue[SQLiteStore]
  private val directories = new ConcurrentLinkedQueue[Path]

  def open(): () => SQLiteStore = {
    val file = newFile()
    () => connect(file)
  }

  protected def newFile(): String = {
    val directory = Files.createTempDirectory("crucible")
    directories.add(directory): Unit
    directory.resolve("store.db").toString
  }

  protected def connect(file: String): SQLiteStore = {
    val store = SQLiteStore(file)
    stores.add(store): Unit
    store
  }

  override def afterEach(context: AfterEach): Unit = {
    stores.asScala.foreach(_.close())
    stores.clear()
    directories.asScala.foreach { directory =>
      Using.resource(Files.list(directory))(_.iterator.asScala.toList).foreach(Files.delete)
      Files.delete(directory)
    }
    directories.clear()
    super.afterEach(context)
  }
}
