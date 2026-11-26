package com.zalochat.server.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;

/** HikariCP → MySQL utf8mb4 (thông số theo docs/DATA-SCHEMA.md §1). */
public final class DbPool implements AutoCloseable {

  private final HikariDataSource ds;

  public DbPool(ServerConfig cfg) {
    HikariConfig hc = new HikariConfig();
    hc.setJdbcUrl(cfg.dbUrl());
    hc.setUsername(cfg.dbUser());
    hc.setPassword(cfg.dbPassword());
    hc.setMaximumPoolSize(20);
    hc.setMinimumIdle(5);
    hc.setConnectionTimeout(10_000);
    hc.setConnectionInitSql("SET NAMES utf8mb4");
    hc.setPoolName("zalochat-db");
    this.ds = new HikariDataSource(hc);
  }

  @FunctionalInterface
  public interface SqlWork<T> {
    T run(Connection c) throws SQLException;
  }

  /** Chạy một việc đọc/ghi lẻ (autocommit) và tự đóng Connection. */
  public <T> T read(SqlWork<T> work) throws SQLException {
    try (Connection c = getConnection()) {
      return work.run(c);
    }
  }

  /** Chạy trong 1 JDBC transaction; deadlock (SQLState 40001) thì thử lại tối đa 3 lần — nên {@code work} chỉ được chạm DB. */
  public <T> T tx(SqlWork<T> work) throws SQLException {
    for (int attempt = 1; ; attempt++) {
      try (Connection c = getConnection()) {
        c.setAutoCommit(false);
        try {
          T result = work.run(c);
          c.commit();
          return result;
        } catch (SQLException | RuntimeException e) {
          c.rollback();
          throw e;
        }
      } catch (SQLException e) {
        if (attempt < 3 && "40001".equals(e.getSQLState())) continue;
        throw e;
      }
    }
  }

  /** Người gọi phải đóng Connection bằng try-with-resources. */
  public Connection getConnection() throws SQLException {
    return ds.getConnection();
  }

  @Override
  public void close() {
    ds.close();
  }
}
