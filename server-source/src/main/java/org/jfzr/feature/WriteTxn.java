package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Acquires SQLite's writer reservation before reading mutable state; early exits roll back. */
public final class WriteTxn implements AutoCloseable {
  private final Connection connection;
  private boolean active;

  public WriteTxn(Connection connection) throws SQLException {
    this.connection = connection;
    execute("BEGIN IMMEDIATE");
    active = true;
  }

  private void execute(String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  public void commit() throws SQLException {
    if (!active) {
      throw new SQLException("Already finished");
    }

    execute("COMMIT");
    active = false;
  }

  public void rollback() throws SQLException {
    if (active) {
      execute("ROLLBACK");
      active = false;
    }
  }

  @Override
  public void close() throws SQLException {
    rollback();
  }
}
