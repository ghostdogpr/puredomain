package crucible.postgres.internal

import com.augustnagro.magnum.{sql, DbTx}

/**
  * The tables of the store. Each row has the `name` and the `id` of its partition. A key has a row in `crucible_keys` from its first
  * write, with its wake time in milliseconds, and the entries of its stream in `crucible_stream_entries`.
  */
private[postgres] object Tables {
  def create()(using DbTx): Unit = {
    sql"""CREATE TABLE IF NOT EXISTS crucible_keys (
            name    text   NOT NULL,
            id      text   NOT NULL,
            key     text   NOT NULL,
            version bigint NOT NULL,
            value   text,
            wake    bigint,
            PRIMARY KEY (name, id, key)
          )""".update.run(): Unit
    sql"CREATE INDEX IF NOT EXISTS crucible_keys_wake ON crucible_keys (key, wake) WHERE wake IS NOT NULL".update.run(): Unit
    sql"""CREATE TABLE IF NOT EXISTS crucible_stream_entries (
            name     text   NOT NULL,
            id       text   NOT NULL,
            key      text   NOT NULL,
            position bigint NOT NULL,
            entry    text   NOT NULL,
            PRIMARY KEY (name, id, key, position)
          )""".update.run(): Unit
  }
}
