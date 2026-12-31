package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.BaseStatusSchema;

public final class L149BaseStatusSchemaTest {
  private static final String DETAIL_SUM_VALUE_SQL =
      "SELECT COALESCE(SUM(value), 0) FROM p12_base_status_state WHERE character_id = ?";

  private static final String LEGACY_CREATE_SQL =
      "CREATE TABLE p12_base_status_state ("
          + "character_id INTEGER NOT NULL, "
          + "instance_id INTEGER NOT NULL, "
          + "base_status_id TEXT NOT NULL, "
          + "current_value REAL NOT NULL DEFAULT 0, "
          + "increase_steps INTEGER NOT NULL DEFAULT 0, "
          + "override_count INTEGER NOT NULL DEFAULT 0, "
          + "block_expiration_ms INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, instance_id))";

  private static final String INSERT_STATE_SQL =
      "INSERT INTO p12_base_status_state "
          + "(character_id, instance_id, base_status_id, current_value, "
          + "increase_steps, override_count, block_expiration_ms, updated_at) "
          + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l149-base-status-schema-test");
    verifyFreshDatabaseVirtualColumn(tempDir.resolve("fresh.db"));
    verifyLegacyTableBackfillAnd0xC7FEQuery(tempDir.resolve("legacy.db"));
    verifyIdempotentEnsureAcrossReopen(tempDir.resolve("idempotent.db"));
    System.out.println("L149BaseStatusSchemaTest PASS");
  }

  private static void verifyFreshDatabaseVirtualColumn(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      BaseStatusSchema.ensureBaseStatusSchema(stateDao);

      insertRow(db, 101, 1001L, "ATK", 12.5, 1);
      insertRow(db, 101, 1002L, "STR", 7.25, 2);
      insertRow(db, 202, 2001L, "ATK", 99.0, 1);

      double sum101 = querySumValue(db, 101);
      checkApprox(sum101, 19.75, "Fresh DB SUM(value) must match SUM(current_value) for char 101");

      double sumEmpty = querySumValue(db, 999);
      checkApprox(sumEmpty, 0.0, "Fresh DB SUM(value) must return 0.0 for char without rows");

      updateCurrentValue(db, 101, 1001L, 30.5);
      double updatedSum101 = querySumValue(db, 101);
      checkApprox(updatedSum101, 37.75, "Virtual value column must reflect current_value updates");
    }
  }

  private static void verifyLegacyTableBackfillAnd0xC7FEQuery(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute(LEGACY_CREATE_SQL);
      }
      insertRow(db, 303, 3001L, "ATK", 15.0, 1);
      insertRow(db, 303, 3002L, "CRI", 4.5, 1);

      boolean failedBeforeMigration = false;
      try {
        querySumValue(db, 303);
      } catch (SQLException expected) {
        failedBeforeMigration = expected.getMessage().contains("no such column: value");
      }
      check(failedBeforeMigration, "Legacy table must fail with no such column: value before migration");

      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      BaseStatusSchema.ensureBaseStatusSchema(stateDao);

      double sum303 = querySumValue(db, 303);
      checkApprox(sum303, 19.5, "Migrated legacy table must serve 0xC7FE SUM(value) query");

      updateCurrentValue(db, 303, 3002L, 10.5);
      double updatedSum303 = querySumValue(db, 303);
      checkApprox(updatedSum303, 25.5, "Migrated virtual column must stay synced with current_value");
    }
  }

  private static void verifyIdempotentEnsureAcrossReopen(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao stateDao = new P12WaveStateDao(db);
      BaseStatusSchema.ensureBaseStatusSchema(stateDao);
      BaseStatusSchema.ensureBaseStatusSchema(stateDao);
      insertRow(db, 404, 4001L, "ATK", 42.0, 3);
    }

    try (Database reopenedDb = new Database(dbPath.toString())) {
      P12WaveStateDao reopenedDao = new P12WaveStateDao(reopenedDb);
      BaseStatusSchema.ensureBaseStatusSchema(reopenedDao);
      BaseStatusSchema.ensureBaseStatusSchema(reopenedDao);
      double sum404 = querySumValue(reopenedDb, 404);
      checkApprox(sum404, 42.0, "Reopened DB ensureBaseStatusSchema must remain idempotent");
    }
  }

  private static void insertRow(
      Database db, int charId, long instanceId, String statusId, double currentValue, int steps)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(INSERT_STATE_SQL)) {
      ps.setInt(1, charId);
      ps.setLong(2, instanceId);
      ps.setString(3, statusId);
      ps.setDouble(4, currentValue);
      ps.setInt(5, steps);
      ps.setInt(6, 0);
      ps.setLong(7, 0L);
      ps.setLong(8, 1700000000L);
      ps.executeUpdate();
    }
  }

  private static void updateCurrentValue(
      Database db, int charId, long instanceId, double newValue) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "UPDATE p12_base_status_state SET current_value = ? "
                    + "WHERE character_id = ? AND instance_id = ?")) {
      ps.setDouble(1, newValue);
      ps.setInt(2, charId);
      ps.setLong(3, instanceId);
      ps.executeUpdate();
    }
  }

  private static double querySumValue(Database db, int charId) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(DETAIL_SUM_VALUE_SQL)) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "Aggregation query must return one row");
        return rs.getDouble(1);
      }
    }
  }

  private static void checkApprox(double actual, double expected, String message) {
    if (Math.abs(actual - expected) > 1e-6) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
