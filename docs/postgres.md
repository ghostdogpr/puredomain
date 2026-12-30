# Postgres

Use `PostgresStore` to keep data across restarts or share a store across servers. By default, the store keeps everything in one table. You can also [map an aggregate or view to your own table](#using-your-own-tables) for SQL queries.

## Connect the runtime

Add the [Postgres dependencies](./project-setup.md#choosing-the-application-dependencies) and pass a JDBC `DataSource` to `PostgresStore`. The application owns the pool. Open it before the runtime so it closes last.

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

At startup, `PostgresStore` creates `puredomain_rows` if it is missing. Once the table exists, the application can use a role without permission to create tables. To choose a different name, pass `rows` when opening the store.

```scala ignore
PostgresStore(pool, rows = "tbl_row")
```

The indexes for this example are `tbl_row_group_ready_idx` and `tbl_row_group_due_idx`.

The store preserves case. Set the schema on the JDBC connection. Passing `rows = "shop.tbl_row"` creates a table named `shop.tbl_row` in the current schema, including the dot.

Servers of the same application are meant to share the table. PureDomain finds data by the names of the aggregates, views and policies, which don't say which application they belong to. If two applications use the same schema and the same table name, and both have an `Order` aggregate, each one reads and changes the orders of the other. Give each application its own schema or its own `rows` name.

::: warning Renaming an existing store
Changing this argument doesn't move any data. If the store can't find a table with the new name, it creates an empty one. To keep your data, stop every server, rename the table in Postgres, then restart all servers with the new name.
:::

## Using your own tables

`PostgresStore` keeps states and view values as JSON. If you want to list them in SQL or join them with other tables, you can keep an aggregate or a view in a table of your own instead. For example, the shop could keep its [`Sales` view](./views.md#defining-a-view) in this table.

```sql
CREATE TABLE sales (
  sku      text PRIMARY KEY,
  reserved int  NOT NULL,
  sold     int  NOT NULL
)
```

Extend `Table` to read and write a row with [Magnum](https://github.com/AugustNagro/magnum), which comes with `puredomain-postgres`. Then pass the table to the store.

```scala ignore
import com.augustnagro.magnum.{sql, DbCon, DbTx}
import puredomain.postgres.{PostgresStore, Table}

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

PostgresStore(pool, tables = List(SalesTable))
```

The table holds the only copy of the counts. Your application creates it and is the only owner of its schema. Any query can read the rows, but once PureDomain uses the table, only PureDomain should write them.

`read` must return exactly what `write` was given. For example, if you store the items of a `Map` as rows, their order is lost unless a column keeps it.

If you give the runtime a `JsonValueCodec` for the id or the value instead of the derived one, give the same codec to the table.

You can do the same for an `Aggregate` or a `StateMachine`. Its table also takes `ids`, a query for the ids of all the rows, which the runtime uses to [start from existing rows](#starting-from-existing-rows).

```scala ignore
object OrderTable extends Table(
      Order,
      ids = sql"SELECT id FROM orders ORDER BY id".query[String].run().map(OrderId(_))
    ) {
  // read and write, as above
}
```

You can't keep an `EventSourced` aggregate in your own table. Instead, define a view with the data you want to query and give it a table. When you [raise the version of a view](./views.md#adding-or-changing-a-view), give the new version another table.

When you [delete an instance](./runtime.md#deleting-an-instance), `Table.delete` writes `initial` to its row. Override it with a SQL `DELETE` if you need to remove the row.

::: warning Adding a table to an existing store
If PureDomain has already saved states or values as JSON, they stay as JSON until they next change, so joins miss them. It's best to add the table before PureDomain saves any data for this aggregate or view. Stop every server that runs without the table first, since it can't read what the table holds. For the same reason, you can't remove the table from the store later without losing access to its data.
:::

## Starting from existing rows

An `Aggregate` or a `StateMachine` starts from the rows that are already in its table, so you can use PureDomain with an `orders` table that your application already fills. Queries see these orders, and commands are decided on them. An order without a row starts at `initial`. If PureDomain has already saved an order as JSON, it uses that state, and overwrites the row when the state next changes.

- Before you start the runtime, stop the code that wrote to the table. If this code changes an order between the moment PureDomain reads it and its first write, its change is lost.
- Existing rows have no past events and no scheduled commands. For example, if an order in the [shop](./shop-checkout.md) was already placed, the payment policy doesn't run for it, and it isn't cancelled after 30 minutes.
- To [fill a view](./views.md#adding-or-changing-a-view) from an aggregate's table, the runtime reads the rows of the `ids` that you give to its table. Rows PureDomain has never written come first in `oldest`, in the order of `ids`.
- A new view that reads the aggregate needs a `fill` if its table has rows. Without one, the runtime doesn't start.
- The view's own table must be empty. The view ignores existing rows and overwrites them as it saves its values.
