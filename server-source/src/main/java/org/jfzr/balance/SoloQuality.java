package org.jfzr.balance;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import org.jfzr.data.Database;
import org.jfzr.feature.FeaturePackets;

public final class SoloQuality {
  private SoloQuality() {}

  public static void activate(Database db) {
    try (var connection = db.open();
        var insertSoloRuntimePolicy =
            connection.prepareStatement(
                "INSERT INTO solo_runtime_policy(id,enabled) VALUES(1,?) ON CONFLICT(id) DO UPDATE SET enabled=excluded.enabled")) {
      insertSoloRuntimePolicy.setInt(1, db.solo().enabled() ? 1 : 0);
      insertSoloRuntimePolicy.executeUpdate();
      SoloProgressionPolicy.init(connection, db.solo().enabled());
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot apply local balance profile", sqlFailure);
    }
  }

  public static boolean active(Connection connection) throws SQLException {
    // Legacy probes may open a pre-migration DB directly.
    try (var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='solo_runtime_policy'")) {
      if (!rows.next()) {
        return false;
      }
    }
    try (var currentStatement = connection.createStatement();
        var currentRows =
            currentStatement.executeQuery("SELECT enabled FROM solo_runtime_policy WHERE id=1")) {
      return currentRows.next() && currentRows.getInt(1) == 1;
    }
  }

  public static String effectiveMembership(Database db, long acct, String actual) {
    if (!db.solo().enabled()) {
      return actual;
    }

    try (var connection = db.open()) {
      return effectiveMembership(connection, db.solo(), acct, actual);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read earned membership", sqlFailure);
    }
  }

  public static String effectiveMembership(
      Connection connection, SoloBalance rules, long account, String actual) throws SQLException {
    if (!rules.enabled()) {
      return actual;
    }

    try (var findGameCharacter =
        connection.prepareStatement(
            "SELECT 1 FROM game_character WHERE account_id=? AND level>=? AND delete_at IS NULL LIMIT 1")) {
      findGameCharacter.setLong(1, account);
      findGameCharacter.setInt(2, rules.membershipLevel());
      try (var rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          return actual;
        }
      }
    }
    // A virtual entitlement, never overwrite a purchased expiry. Returning to vanilla restores it.
    var end = LocalDateTime.now().plusDays(31).withNano(0);
    var paid = FeaturePackets.parseExpire(actual);
    if (paid != null && paid.isAfter(end)) {
      return actual;
    }

    return end.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
  }
}
