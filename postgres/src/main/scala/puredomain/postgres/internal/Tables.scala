package puredomain.postgres.internal

import com.augustnagro.magnum.{sql, DbTx, SqlLiteral}

// A key has a row in the table `keys`, and the entries of its stream are in the table `entries`. The collation "C" gives
// an order that doesn't depend on the language of the database.
final private[postgres] class Tables(keysName: String, entriesName: String) {
  val keys: SqlLiteral    = quote(keysName)
  val entries: SqlLiteral = quote(entriesName)

  // Looks for the tables first, so that a role that can't create tables can use them. It only looks in the schema
  // where it would create them, since those in another schema belong to another store.
  def create()(using DbTx): Unit =
    if (
      sql"SELECT tablename FROM pg_tables WHERE schemaname = current_schema() AND tablename IN ($keysName, $entriesName)"
        .query[String]
        .run()
        .size < 2
    ) createAll()

  private def createAll()(using DbTx): Unit = {
    sql"""CREATE TABLE IF NOT EXISTS $keys (
            place       text   COLLATE "C" PRIMARY KEY, -- a hash of the name and the id
            name        text   NOT NULL,
            id          text   NOT NULL,
            version     bigint NOT NULL,
            value       text,
            wake        bigint,                         -- in milliseconds
            due         bigint,                         -- in milliseconds
            expiry      bigint,                         -- in milliseconds
            rank        text   COLLATE "C",
            group_place text   COLLATE "C"              -- a hash of the name and the group
          )""".update.run(): Unit
    sql"""CREATE TABLE IF NOT EXISTS $entries (
            place    text   NOT NULL,
            position bigint NOT NULL,
            entry    text   NOT NULL,
            PRIMARY KEY (place, position)
          )""".update.run(): Unit
    createIndex("wake", "(name, wake) WHERE wake IS NOT NULL")
    createIndex("due", "(name, due) WHERE due IS NOT NULL")
    createIndex("expiry", "(expiry) WHERE expiry IS NOT NULL")
    createIndex("rank", "(name, rank) WHERE rank IS NOT NULL")
    createIndex("group", "(group_place, rank) WHERE group_place IS NOT NULL")
  }

  private def createIndex(suffix: String, rows: String)(using DbTx): Unit =
    sql"CREATE INDEX IF NOT EXISTS ${quote(s"${keysName}_$suffix")} ON $keys ${SqlLiteral(rows)}".update.run(): Unit

  private def quote(name: String): SqlLiteral = SqlLiteral(s"\"${name.replace("\"", "\"\"")}\"")
}
