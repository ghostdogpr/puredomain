package puredomain.postgres.internal

import com.augustnagro.magnum.{sql, DbTx, SqlLiteral}

// The table of the store, called `name`. The collation "C" compares the characters of the ids one by one, in an order that
// doesn't depend on the language of the database.
final private[postgres] class RowTable(name: String) {
  val rows: SqlLiteral = SqlLiteral(s"\"${name.replace("\"", "\"\"")}\"")

  // Looks for the table first, so that a role that can't create tables can use it. It only looks in the schema where it
  // would create it, since one in another schema belongs to another store.
  def create()(using DbTx): Unit =
    if (sql"SELECT tablename FROM pg_tables WHERE schemaname = current_schema() AND tablename = $name::name".query[String].run().isEmpty) {
      sql"""CREATE TABLE $rows (
              "group" text   COLLATE "C" NOT NULL,
              id      text   COLLATE "C" NOT NULL,
              version bigint NOT NULL,
              text    text   NOT NULL,
              due     bigint, -- in milliseconds, as the others
              held    bigint, -- until when nobody else can take the row
              -- from when the row can be taken
              ready   bigint GENERATED ALWAYS AS (CASE WHEN due IS NOT NULL THEN greatest(due, held) END) STORED,
              PRIMARY KEY ("group", id)
            )""".update.run(): Unit
      List("ready", "due").map(SqlLiteral(_)).foreach { time =>
        sql"""CREATE INDEX ON $rows ("group", $time) WHERE $time IS NOT NULL""".update.run(): Unit
      }
    }
}
