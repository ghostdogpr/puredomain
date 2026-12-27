package puredomain.postgres.internal

import com.augustnagro.magnum.{sql, DbTx, SqlLiteral}

// A key has a row in the table `keys`, and the entries of its stream are in the table `entries`. `wake`, `due`
// and `expiry` are in milliseconds, and `place` is a hash of the key, whose order doesn't depend on the language of the
// database.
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
            place   text   COLLATE "C" PRIMARY KEY,
            name    text   NOT NULL,
            id      text   NOT NULL,
            version bigint NOT NULL,
            value   text,
            wake    bigint,
            due     bigint,
            expiry  bigint
          )""".update.run(): Unit
    sql"CREATE INDEX IF NOT EXISTS ${quote(s"${keysName}_wake")} ON $keys (name, wake) WHERE wake IS NOT NULL".update.run(): Unit
    sql"CREATE INDEX IF NOT EXISTS ${quote(s"${keysName}_due")} ON $keys (name, due) WHERE due IS NOT NULL".update.run(): Unit
    sql"CREATE INDEX IF NOT EXISTS ${quote(s"${keysName}_expiry")} ON $keys (expiry) WHERE expiry IS NOT NULL".update.run(): Unit
    sql"""CREATE TABLE IF NOT EXISTS $entries (
            place    text   NOT NULL,
            position bigint NOT NULL,
            entry    text   NOT NULL,
            PRIMARY KEY (place, position)
          )""".update.run(): Unit
  }

  private def quote(name: String): SqlLiteral = SqlLiteral(s"\"${name.replace("\"", "\"\"")}\"")
}
