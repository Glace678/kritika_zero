// 【模块职责】封装本地点数及库存操作的 SQLite 即时写事务。
// 【上游入口与下游输出】经济服务将命令交给 write；钱包辅助方法读写 game_character.gold。
// 【线程模型与不变量】先取得 BEGIN IMMEDIATE，再执行命令；异常回滚，不含网络 IO。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整钱包边界时覆盖余额不足、溢出和中途失败。

package org.jfzr.economy;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;

/** Command is evaluated after SQLite has granted the write reservation. No network IO here. */
public final class EconomyTransaction {
  private record CurrencyAuditEvent(
      long characterId,
      EconomyAndProtocolValidator.Source source,
      long before,
      long delta,
      long after) {}

  private static final ThreadLocal<List<CurrencyAuditEvent>> PENDING_AUDITS = new ThreadLocal<>();

  interface Work<T> {
    T run(Connection connection) throws Exception;
  }

  static <T> T write(Database db, Work<T> work) throws Exception {
    List<CurrencyAuditEvent> previous = PENDING_AUDITS.get();
    List<CurrencyAuditEvent> staged = new ArrayList<>(4);
    PENDING_AUDITS.set(staged);
    T result;
    boolean committed = false;
    try (Connection connection = db.open();
        Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      result = commitOrRollback(connection, tx, work);
      committed = true;
    } finally {
      if (previous == null) {
        PENDING_AUDITS.remove();
      } else {
        PENDING_AUDITS.set(previous);
      }
    }
    if (committed && !staged.isEmpty()) {
      if (previous != null) {
        previous.addAll(staged);
      } else {
        dispatchCurrencyAudits(db, staged);
      }
    }
    return result;
  }

  static void recordCurrencyChange(
      long characterId,
      EconomyAndProtocolValidator.Source source,
      long before,
      long delta,
      long after) {
    List<CurrencyAuditEvent> queue = PENDING_AUDITS.get();
    if (queue == null || characterId <= 0L || delta == 0L) {
      return;
    }
    EconomyAndProtocolValidator.Source safeSource =
        source == null || source == EconomyAndProtocolValidator.Source.UNSPECIFIED
            ? EconomyAndProtocolValidator.Source.SHOP
            : source;
    queue.add(new CurrencyAuditEvent(characterId, safeSource, before, delta, after));
  }

  private static void dispatchCurrencyAudits(Database db, List<CurrencyAuditEvent> events) {
    for (CurrencyAuditEvent event : events) {
      FairPlayReportBridge.auditCurrencyDelta(
          db, event.characterId(), event.source(), event.before(), event.delta(), event.after());
    }
  }

  private static <T> T commitOrRollback(Connection connection, Statement tx, Work<T> work)
      throws Exception {
    try {
      T result = work.run(connection);
      tx.execute("COMMIT");
      return result;
    } catch (Exception | Error original) {
      try {
        tx.execute("ROLLBACK");
      } catch (SQLException rollback) {
        original.addSuppressed(rollback);
      }
      throw original;
    }
  }

  static long wallet(Connection connection, long owner) throws SQLException {
    String sql =
        "SELECT gold FROM game_character WHERE id=?" + activeCharacterClause(connection, "");
    try (PreparedStatement findGameCharacter = connection.prepareStatement(sql)) {
      findGameCharacter.setLong(1, owner);
      try (ResultSet rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown role");
        }
        return rows.getLong(1);
      }
    }
  }

  static long gold(Connection connection, long owner, long delta) throws SQLException {
    long old = wallet(connection, owner), next = Math.addExact(old, delta);
    if (next < 0 || next > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Insufficient gold or wallet limit");
    }

    String sql =
        "UPDATE game_character SET gold=? WHERE id=? AND gold=?"
            + activeCharacterClause(connection, "");
    try (var updateGameCharacter = connection.prepareStatement(sql)) {
      updateGameCharacter.setLong(1, next);
      updateGameCharacter.setLong(2, owner);
      updateGameCharacter.setLong(3, old);
      if (updateGameCharacter.executeUpdate() != 1) {
        throw new SQLException("Wallet not updated");
      }
    }
    if (delta != 0L) {
      recordCurrencyChange(owner, EconomyAndProtocolValidator.Source.SHOP, old, delta, next);
    }
    return next;
  }

  static int change(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }
      return statement.executeUpdate();
    }
  }

  static long lastId(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rs = statement.executeQuery("SELECT last_insert_rowid()")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private EconomyTransaction() {}



  public static String activeCharacterClause(Connection connection, String alias)
      throws SQLException {
    if (!TradeModels.columnExists(connection, "game_character", "delete_at")) {
      return "";
    }
    String prefix = alias == null || alias.isBlank() ? "" : alias + ".";
    return " AND " + prefix + "delete_at IS NULL";
  }

  public static void requireActiveCharacter(Connection connection, long owner)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      return;
    }
    String sql =
        "SELECT 1 FROM game_character WHERE id=?" + activeCharacterClause(connection, "");
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown role");
        }
      }
    }
  }

  public static void assertNoActiveTradeEscrow(
      Connection connection, long characterId, String action) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_trade_escrow")) {
      return;
    }
    String sql =
        "SELECT 1 FROM p12_trade_escrow"
            + " WHERE state IN ('OPEN','LOCKED') AND (initiator_id=? OR partner_id=?) LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          throw new IllegalArgumentException("Active trade escrow blocks " + action);
        }
      }
    }
  }
}
