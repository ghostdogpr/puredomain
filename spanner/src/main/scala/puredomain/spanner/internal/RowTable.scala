package puredomain.spanner.internal

import com.augustnagro.magnum.{sql, DbCon, SqlLiteral}

final private[spanner] class RowTable(val name: String) {
  private val times = List("ready", "due")

  val rows: SqlLiteral = SqlLiteral(s"`$name`")

  // Without the directive, Spanner can choose to scan the whole table.
  def rowsBy(column: String): SqlLiteral = SqlLiteral(s"`$name`@{FORCE_INDEX=`${indexOn(column)}`}")

  private def indexOn(column: String): String = s"${name}_$column"

  def create()(using con: DbCon): Unit =
    if (!isReady) {
      val statement = con.connection.createStatement()
      statement.addBatch(
        s"""CREATE TABLE IF NOT EXISTS `$name` (
              `group` STRING(500) NOT NULL,
              id      STRING(500) NOT NULL,
              version INT64 NOT NULL,
              text    STRING(MAX) NOT NULL,
              due     INT64, -- in milliseconds, as the others
              held    INT64, -- until when nobody else can take the row
              -- from when the row can be taken
              ready   INT64 AS (IF(due IS NULL, NULL, GREATEST(due, IFNULL(held, due)))) STORED
            ) PRIMARY KEY (`group`, id)"""
      )
      statement.addBatch(s"CREATE INDEX IF NOT EXISTS `${indexOn("id")}` ON `$name` (`group`, id DESC)")
      times.foreach { time =>
        statement.addBatch(s"CREATE INDEX IF NOT EXISTS `${indexOn(time)}` ON `$name` (`group`, $time) WHERE $time IS NOT NULL")
      }
      statement.executeBatch(): Unit
      // If another server created an index, the statements don't wait until Spanner has built it.
      while (!isReady) Thread.sleep(500)
    }

  private def isReady(using DbCon): Boolean = {
    val ready = sql"""SELECT index_name FROM INFORMATION_SCHEMA.INDEXES
                      WHERE table_schema = '' AND table_name = $name AND index_state = 'READ_WRITE'""".query[String].run()
    ("id" :: times).map(indexOn).forall(ready.contains)
  }
}
