package shop.app

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}

object Settings {
  val port: Int = sys.env.getOrElse("PORT", "8080").toInt

  // By default, the database that compose.yaml starts.
  def connect(): HikariDataSource = {
    val config = new HikariConfig
    config.setJdbcUrl(sys.env.getOrElse("DATABASE_URL", "jdbc:postgresql://localhost:5432/shop"))
    config.setUsername(sys.env.getOrElse("DATABASE_USER", "shop"))
    config.setPassword(sys.env.getOrElse("DATABASE_PASSWORD", "shop"))
    new HikariDataSource(config)
  }
}
