package crucible.postgres.internal

import com.augustnagro.magnum.{sql, DbTx}

/**
  * The tables of the store. Each row has the `name` and the `id` of its partition. A value or a stream has a row in
  * `crucible_keys` from its first write, by the text of its key, whose version is that of the value or the number of entries
  * of the stream, and the entries of a stream are numbered from 1. A line, the entries of a queue in one partition, has a row
  * in `crucible_lines` as long as it has entries: `head` is when the first is due, `free` when it can be taken again, `token`
  * that of the claim that holds it and `clock` the last time that the store read for it. Times are in milliseconds.
  */
private[postgres] object Tables {

  // The key of the lock that the nodes take in turn to create the tables, since two transactions that create one at the
  // same time fail. It is "crucible" in ASCII.
  private val Lock = 7165919026930150501L

  def create()(using DbTx): Unit = {
    sql"SELECT 1 FROM pg_advisory_xact_lock($Lock)".query[Int].run(): Unit
    // The key comes first, so that the primary key also finds the partitions that have one.
    sql"""CREATE TABLE IF NOT EXISTS crucible_keys (
            key     text   NOT NULL,
            name    text   NOT NULL,
            id      text   NOT NULL,
            version bigint NOT NULL,
            value   text,
            PRIMARY KEY (key, name, id)
          )""".update.run(): Unit
    sql"""CREATE TABLE IF NOT EXISTS crucible_stream_entries (
            key      text   NOT NULL,
            name     text   NOT NULL,
            id       text   NOT NULL,
            position bigint NOT NULL,
            entry    text   NOT NULL,
            PRIMARY KEY (key, name, id, position)
          )""".update.run(): Unit
    sql"""CREATE TABLE IF NOT EXISTS crucible_lines (
            queue text   NOT NULL,
            name  text   NOT NULL,
            id    text   NOT NULL,
            head  bigint,
            free  bigint NOT NULL,
            clock bigint NOT NULL,
            token bigint,
            PRIMARY KEY (queue, name, id)
          )""".update.run(): Unit
    sql"CREATE INDEX IF NOT EXISTS crucible_lines_ready ON crucible_lines (greatest(head, free)) WHERE head IS NOT NULL".update.run(): Unit
    sql"""CREATE TABLE IF NOT EXISTS crucible_queue_entries (
            queue text   NOT NULL,
            name  text   NOT NULL,
            id    text   NOT NULL,
            due   bigint NOT NULL,
            seq   bigint GENERATED ALWAYS AS IDENTITY,
            value text   NOT NULL,
            PRIMARY KEY (queue, name, id, due, seq)
          )""".update.run(): Unit
    sql"CREATE SEQUENCE IF NOT EXISTS crucible_tokens".update.run(): Unit
  }
}
