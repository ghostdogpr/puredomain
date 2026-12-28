package puredomain.postgres.internal

import com.augustnagro.magnum.{sql, DbTx, SqlLiteral}

// The table of the store, called `name`. The collation "C" compares the characters of the ids one by one, in an order that
// doesn't depend on the language of the database.
final private[postgres] class RowTable(name: String) {
  val rows: SqlLiteral = quote(name)

  // Looks for the table first, so that a role that can't create tables can use it. It only looks in the schema where it
  // would create it, since one in another schema belongs to another store.
  def create()(using DbTx): Unit =
    if (sql"SELECT tablename FROM pg_tables WHERE schemaname = current_schema() AND tablename = $name".query[String].run().isEmpty) {
      sql"""CREATE TABLE IF NOT EXISTS $rows (
              "group" text   COLLATE "C" NOT NULL,
              id      text   COLLATE "C" NOT NULL,
              version bigint NOT NULL,
              text    text   NOT NULL,
              due     bigint, -- in milliseconds, as the others
              held    bigint, -- until when nobody else can take the row
              ready   bigint, -- the later of the two others, from when the row can be taken
              PRIMARY KEY ("group", id)
            )""".update.run(): Unit
      createIndex("ready")
      createIndex("due")
    }

  private def createIndex(time: String)(using DbTx): Unit = {
    val column = SqlLiteral(time)
    sql"""CREATE INDEX IF NOT EXISTS ${quote(s"${name}_$time")} ON $rows ("group", $column) WHERE $column IS NOT NULL""".update.run(): Unit
  }

  private def quote(name: String): SqlLiteral = SqlLiteral(s"\"${name.replace("\"", "\"\"")}\"")
}
