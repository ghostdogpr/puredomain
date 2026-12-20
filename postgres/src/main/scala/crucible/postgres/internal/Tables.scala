package crucible.postgres.internal

import com.augustnagro.magnum.{sql, DbTx}

// A key has a row in `crucible_keys`, and the entries of its stream are in `crucible_stream_entries`. `wake` is in
// milliseconds, and `place` is a hash of the key.
private[postgres] object Tables {

  // Looks for the last table first, so that a role that can't create tables can use them. It only looks in the schema
  // where it would create them, since those in another schema belong to another store.
  def create()(using DbTx): Unit =
    if (
      sql"SELECT tablename FROM pg_tables WHERE schemaname = current_schema() AND tablename = 'crucible_stream_entries'"
        .query[String]
        .run()
        .isEmpty
    ) createAll()

  private def createAll()(using DbTx): Unit = {
    sql"""CREATE TABLE IF NOT EXISTS crucible_keys (
            place   text   PRIMARY KEY,
            name    text   NOT NULL,
            id      text   NOT NULL,
            version bigint NOT NULL,
            value   text,
            wake    bigint
          )""".update.run(): Unit
    sql"CREATE INDEX IF NOT EXISTS crucible_keys_wake ON crucible_keys (name, wake) WHERE wake IS NOT NULL".update.run(): Unit
    sql"""CREATE TABLE IF NOT EXISTS crucible_stream_entries (
            place    text   NOT NULL,
            position bigint NOT NULL,
            entry    text   NOT NULL,
            PRIMARY KEY (place, position)
          )""".update.run(): Unit
  }
}
