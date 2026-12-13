package org.jfzr.feature;

import io.netty.util.concurrent.DefaultEventExecutorGroup;
import java.nio.file.*;
import java.sql.*;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.Database;

/** Isolated executable invariant test; refuses to touch an existing database. */
public final class ReadLeaseCheck {
  private static void require(boolean b) throws SQLException {
    if (!b) {
      throw new SQLException("Read lease invariant");
    }
  }

  private static void verifyExpiredHandles(
      PreparedStatement[] old, ResultSet[] cursor, PreparedStatement findN) throws SQLException {
    try {
      old[0].executeQuery();
      throw new AssertionError("Old statement escaped");
    } catch (SQLException expected) {
    }
    try {
      cursor[0].next();
      throw new AssertionError("Old cursor escaped");
    } catch (SQLException expected) {
    }
    try (var missing = findN.executeQuery()) {
      require(!missing.next());
    }
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 1 || Files.exists(Path.of(args[0]))) {
      throw new IllegalArgumentException("Use a new scratch database");
    }

    var db = new Database(args[0]);
    var group = new DefaultEventExecutorGroup(1);
    var loop = group.next();
    try {
      try (var connection = db.open();
          var writeTxn = new WriteTxn(connection);
          var currentStatement = connection.createStatement()) {
        currentStatement.execute("CREATE TABLE n(k INTEGER PRIMARY KEY)");
        currentStatement.execute("INSERT INTO n VALUES (1),(2)");
        writeTxn.commit();
      }
      final PreparedStatement[] old = new PreparedStatement[1];
      final ResultSet[] cursor = new ResultSet[1];
      for (int i = 1; i <= 2; i++) {
        final int v = i;
        loop.submit(
                () -> {
                  try (var currentConnection = db.open();
                      var findN = currentConnection.prepareStatement("SELECT k FROM n WHERE k=?")) {
                    if (v == 2) {
                      verifyExpiredHandles(old, cursor, findN);
                    }
                    findN.setInt(1, v);
                    try (var rows = findN.executeQuery()) {
                      require(rows.next() && rows.getInt(1) == v && !rows.next());
                      old[0] = findN;
                      cursor[0] = rows;
                    }
                  }
                  return null;
                })
            .get(10, TimeUnit.SECONDS);
      }
      require(db.statementCacheHits() > 0 && db.openLeaseCounts()[0] == 0);
      loop.submit(
              () -> {
                try (var localConnection = db.open();
                    var insertN = localConnection.prepareStatement("INSERT INTO n VALUES(3)")) {
                  insertN.executeUpdate();
                }
                return null;
              })
          .get();
      require(
          db.openLeaseCounts()[0] == 0
              && db.openLeaseCounts()[1] == 0
              && db.openLeaseCounts()[2] == 0);
    } finally {
      db.close();
      group.shutdownGracefully(0, 1, TimeUnit.SECONDS).sync();
    }
    for (int n : db.openLeaseCounts()) {
      require(n == 0);
    }

    System.out.println(
        "ReadLeaseCheck: cleared bindings, expired JDBC handles, writer retired and zero handles"
            + " after close");
  }
}
