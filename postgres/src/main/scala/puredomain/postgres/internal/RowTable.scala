package puredomain.postgres.internal

import com.augustnagro.magnum.{sql, DbTx, SqlLiteral}

// The "C" collation preserves ASCII order regardless of the database locale.
final private[postgres] class RowTable(name: String) {
  val rows: SqlLiteral = SqlLiteral(s"\"${name.replace("\"", "\"\"")}\"")

  // Check the target schema first so roles without CREATE can reuse an existing table there.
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
