# Stores

Use a database to keep data across restarts or share a store across servers. By default, the store keeps everything in one table. You can also [map an aggregate or view to your own table](#using-your-own-tables) for SQL queries.

| Database | Module | Store class |
| --- | --- | --- |
| [Postgres](#postgres) | `puredomain-postgres` | `puredomain.postgres.PostgresStore` |
| [Spanner](#spanner) | `puredomain-spanner` | `puredomain.spanner.SpannerStore` |

## Connect the runtime

The examples use Postgres. All stores take the same parameters. For another database, choose its module and class from the table above.

Add the [application dependencies](./project-setup.md#choosing-the-application-dependencies), configure a connection pool with your JDBC URL and pass it to the store as a `DataSource`. Without a pool, each call to the store opens a new connection.

The application owns the pool. Open it before the runtime so it closes last.

```scala ignore
import scala.util.Using
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import puredomain.postgres.PostgresStore
import puredomain.runtime.*
import shop.*

def runPostgres(config: HikariConfig, payments: Payments)(
  serve: Runtime[Shop] => Unit
): Unit =
  Using.resource(new HikariDataSource(config)) { pool =>
    Using.resource(Runtime(Shop, PostgresStore(pool), payments))(serve)
  }
```

The [shop's settings](https://github.com/ghostdogpr/puredomain/blob/main/examples/shop/app/src/main/scala/shop/app/Settings.scala) show how to configure the pool from environment variables.

## Choosing the table name

At startup, the store creates `puredomain_rows` if it is missing. To choose a different name, pass `rows` when opening the store.

```scala ignore
PostgresStore(pool, rows = "tbl_row")
```

Servers of the same application are meant to share the table. PureDomain finds data by the names of the aggregates, views and policies, which don't say which application they belong to. If two applications share a table and both have an `Order` aggregate, each one reads and changes the orders of the other. Give each application its own `rows` name.

::: warning Renaming an existing store
Changing `rows` doesn't move any data. If the store can't find a table with the new name, it creates an empty one. To keep your data, stop every server, rename the table in the database, then restart all servers with the new name.
:::

## Using your own tables

By default, the store keeps states and view values as JSON. If you want to list them in SQL or join them with other tables, you can keep an aggregate or a view in a table of your own instead.

For example, the shop could keep its [`Sales` view](./views.md#defining-a-view) in this table. Create it before opening the store, using the column types and primary key syntax of your database.

```sql
CREATE TABLE sales (
  sku      text PRIMARY KEY,
  reserved int  NOT NULL,
  sold     int  NOT NULL
)
```

Extend `Table` to read and write a row with [Magnum](https://github.com/AugustNagro/magnum), which comes with the store. You can use this `SalesTable` unchanged across stores.

```scala ignore
import com.augustnagro.magnum.{sql, DbCon, DbTx}
import puredomain.jdbc.Table
import shop.*

object SalesTable extends Table(Sales) {
  def read(sku: Sku)(using DbCon): Option[Sales.Item] =
    sql"SELECT reserved, sold FROM sales WHERE sku = ${sku.value}"
      .query[(Int, Int)]
      .run()
      .headOption
      .map(Sales.Item(_, _))

  def write(sku: Sku, item: Sales.Item)(using DbTx): Unit =
    sql"""INSERT INTO sales (sku, reserved, sold)
          VALUES (${sku.value}, ${item.reserved}, ${item.sold})
          ON CONFLICT (sku) DO UPDATE SET
            reserved = EXCLUDED.reserved,
            sold = EXCLUDED.sold""".update.run()
}
```

Pass the table to the store.

```scala ignore
PostgresStore(pool, tables = List(SalesTable))
```

The table holds the only copy of the counts. Your application creates it and is the only owner of its schema. Any query can read the rows, but once PureDomain uses the table, only PureDomain should write them.

`read` must return exactly what `write` was given. For example, if you store the items of a `Map` as rows, their order is lost unless a column keeps it.

By default, `readAll` calls `read` for each id. Override it to read a page with one query. The store passes at least one id. Omit missing rows.

```scala ignore
override def readAll(skus: Vector[Sku])(using DbCon): Map[Sku, Sales.Item] = {
  val list = skus.map(sku => sql"${sku.value}").reduce((a, b) => sql"$a, $b")
  sql"SELECT sku, reserved, sold FROM sales WHERE sku IN ($list)"
    .query[(String, Int, Int)].run()
    .map((sku, reserved, sold) => Sku(sku) -> Sales.Item(reserved, sold)).toMap
}
```

This query uses one parameter per product. For large pages, split the ids into batches that fit the query parameter limit of [10,000 on Spanner](https://docs.cloud.google.com/spanner/quotas) or [65,535 on Postgres](https://www.postgresql.org/docs/current/limits.html).

If you give the runtime a `JsonValueCodec` for the id or the value instead of the derived one, give the same codec to the table.

You can also give an `Aggregate` or a `StateMachine` a table and [start from existing rows](#starting-from-existing-rows).

You can't keep an `EventSourced` aggregate in your own table. Instead, define a view with the data you want to query and give it a table. When you [raise the version of a view](./views.md#adding-or-changing-a-view), give the new version another table.

When you [delete an instance](./runtime.md#deleting-an-instance), `Table.delete` writes `initial` to its row. Override it with a SQL `DELETE` if you need to remove the row.

::: warning Adding a table to an existing store
If PureDomain has already saved states or values as JSON, they stay as JSON until they next change, so joins miss them. It's best to add the table before PureDomain saves any data for this aggregate or view. Stop every server that runs without the table first, since it can't read what the table holds. For the same reason, you can't remove the table from the store later without losing access to its data.
:::

## Starting from existing rows

An `Aggregate` or a `StateMachine` starts from the rows that are already in its table, so you can use PureDomain with an `orders` table that your application already fills. Queries see these orders, and commands are decided on them. An order without a row starts at `initial`. If PureDomain has already saved an order as JSON, it uses that state, and overwrites the row when the state next changes.

Give the table an `ids` query that lists all ids in an order that commands don't change. Avoid sorting by `updated_at`.

```scala ignore
object OrderTable extends Table(
      Order,
      ids = sql"SELECT id FROM orders ORDER BY id".query[String].run().map(OrderId(_))
    ) {
  // read and write, as above
}
```

- Before you start the runtime, stop the code that wrote to the table. If this code changes an order between the moment PureDomain reads it and its first write, its change is lost.
- Existing rows have no past events and no scheduled commands. For example, if an order in the [shop](./shop-checkout.md) was already placed, the payment policy doesn't run for it, and it isn't cancelled after 30 minutes.
- Both [`queryAll` and `queryAllBy`](./aggregates.md#listing-instances) include existing rows. Rows PureDomain has never saved come first in `oldest`, in the order of `ids`. The runtime uses the same order to [fill a view](./views.md#adding-or-changing-a-view).
- A new view that reads the aggregate needs a `fill` if its table has rows. Without one, the runtime doesn't start.
- The view's own table must be empty. The view ignores existing rows and overwrites them as it saves its values.

## Postgres

For `rows = "tbl_row"`, the indexes are `tbl_row_group_ready_idx` and `tbl_row_group_due_idx`. Once the table exists, the application can use a role without permission to create tables.

You can also separate applications by giving each its own schema. Set the schema on the JDBC connection. `PostgresStore` preserves case and treats the whole `rows` argument as the table name. Passing `rows = "shop.tbl_row"` creates a table named `shop.tbl_row` in the current schema, including the dot.

## Spanner

Use a GoogleSQL database with [Google's JDBC driver](https://docs.cloud.google.com/spanner/docs/use-oss-jdbc).

For `rows = "tbl_row"`, the store creates the indexes `tbl_row_id`, `tbl_row_ready` and `tbl_row_due` if they're missing. Once all three are ready, opening the store runs no DDL.

In the store's table, the JSON for an aggregate state, a view value or all the events of one command must fit in a single string. The limit of 2,621,440 characters includes PureDomain's metadata. If the string is too long, the write fails with `CodecFailure`.

::: warning Using your own tables
Leave the JDBC driver's `auto_batch_dml` setting off, as it is by default. With it on, the driver delays each write statement and assumes it changes one row. If the actual count differs, the whole write fails. For example, if `Table.write` deletes an order's old lines before inserting the new ones, the `DELETE` changes no rows for a new order.
:::
