package crucible.postgres.internal

import com.augustnagro.magnum.{sql, DbTx}

/**
  * The tables of the store. A key has a row in `crucible_keys` from its first write, with the `name` and the `id` of its partition and
  * its wake time in milliseconds, and the entries of its stream are in `crucible_stream_entries`. Both find it by its `place`.
  */
private[postgres] object Tables {

  /**
    * Creates the tables unless they exist. It looks for the last one first, so that a role that can't create tables can use them,
    * and only where it would create it, since the tables in another schema that the connection searches are those of another store.
    */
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
            key     text   NOT NULL,
            version bigint NOT NULL,
            value   text,
            wake    bigint
          )""".update.run(): Unit
    sql"CREATE INDEX IF NOT EXISTS crucible_keys_wake ON crucible_keys (key, wake) WHERE wake IS NOT NULL".update.run(): Unit
    sql"""CREATE TABLE IF NOT EXISTS crucible_stream_entries (
            place    text   NOT NULL,
            position bigint NOT NULL,
            entry    text   NOT NULL,
            PRIMARY KEY (place, position)
          )""".update.run(): Unit
  }
}
