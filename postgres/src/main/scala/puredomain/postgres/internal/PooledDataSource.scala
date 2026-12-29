package puredomain.postgres.internal

import java.sql.Connection
import java.util.concurrent.{CompletableFuture, CompletionException}
import javax.sql.DataSource

final private[postgres] class PooledDataSource(dataSource: DataSource) extends DataSource {
  export dataSource.{getConnection as _, *}

  def getConnection(): Connection                                   = new PooledConnection(dataSource.getConnection())
  def getConnection(username: String, password: String): Connection = new PooledConnection(dataSource.getConnection(username, password))
}

final private class PooledConnection(connection: Connection) extends Connection {
  export connection.{close as _, *}

  // A pool can wait in a loop here, and an interrupted virtual thread would then never leave its carrier.
  def close(): Unit =
    try CompletableFuture.runAsync(() => connection.close(), Thread.startVirtualThread(_): Unit).join(): Unit
    catch { case error: CompletionException => throw error.getCause }
}
