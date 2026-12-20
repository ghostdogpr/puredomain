package crucible.sqlite.internal

import java.sql.{Connection, SQLException}

import crucible.sqlite.internal.Database.*

/**
  * The tables of the store. A key has a row in `crucible_keys` from its first write, with the `name` and the `id` of its partition and
  * its wake time in milliseconds, and the entries of its stream are in `crucible_stream_entries`.
  */
private[sqlite] object Tables {

  /**
    * Sets up the connection and the file, and creates the tables unless they exist. Each statement changes nothing the second time, and
    * then needs no lock.
    */
  def create(connection: Connection): Unit = {
    // `Database` waits instead.
    connection.query("PRAGMA busy_timeout = 0")(_ => ()): Unit
    // SQLite returns the mode that it keeps when it can't change it, as for an empty path, which opens a temporary database.
    val modes = connection.query("PRAGMA journal_mode = WAL")(_.getString(1))
    if (!modes.contains("wal")) throw new SQLException("The database can't use the WAL mode, which needs a file on a local disk")
    connection.run("""CREATE TABLE IF NOT EXISTS crucible_keys (
                        name    TEXT    NOT NULL,
                        id      TEXT    NOT NULL,
                        key     TEXT    NOT NULL,
                        version INTEGER NOT NULL,
                        value   TEXT,
                        wake    INTEGER,
                        PRIMARY KEY (name, id, key)
                      ) WITHOUT ROWID""")
    connection.run("CREATE INDEX IF NOT EXISTS crucible_keys_wake ON crucible_keys (key, wake) WHERE wake IS NOT NULL")
    connection.run("""CREATE TABLE IF NOT EXISTS crucible_stream_entries (
                        name     TEXT    NOT NULL,
                        id       TEXT    NOT NULL,
                        key      TEXT    NOT NULL,
                        position INTEGER NOT NULL,
                        entry    TEXT    NOT NULL,
                        PRIMARY KEY (name, id, key, position)
                      ) WITHOUT ROWID""")
  }
}
