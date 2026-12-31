/* 【模块职责】基于只读 SQLite 快照连接安全读取账号历史动作序列与货币流转边。
 * 【上游入口与下游输出】接收调用方通过 Database.readOnlySnapshot 打开的连接，输出 AccountTelemetry 与 TransferEdge。
 * 【线程模型与不变量】启动前强制校验 PRAGMA query_only=1，仅执行纯 SELECT 查询，缺表时安全降级为空集。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁引入写语句；变更表字段映射后须运行 L119BotClusterCorrelatorTest 验证降级与拒绝路径。
 */

package org.jfzr.forensics;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.forensics.L119BehaviorFingerprintExtractor.ActionEvent;

public final class L119ReadOnlySnapshotReader {
  private static final DateTimeFormatter SQLITE_SECONDS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
  private static final DateTimeFormatter SQLITE_MILLIS_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
  private static final long EPOCH_MILLIS_THRESHOLD = 1_000_000_000_000L;

  private static final String SQL_TABLE_EXISTS =
      "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1";

  private static final String SQL_DUNGEON_ENTRIES =
      "SELECT c.account_id, e.entered_at "
          + "FROM character_dungeon_entry e "
          + "JOIN game_character c ON c.id = e.character_id";

  private static final String SQL_QUEST_HISTORY =
      "SELECT c.account_id, q.accepted_at, q.completed_at, q.submitted_at "
          + "FROM character_quest_history q "
          + "JOIN game_character c ON c.id = q.character_id";

  private static final String SQL_MERCHANT_SALES =
      "SELECT c.account_id, s.created_at "
          + "FROM track2_merchant_sale s "
          + "JOIN game_character c ON c.id = s.owner";

  private static final String SQL_TRADE_TRANSFERS =
      "SELECT t.trade_id, t.initiator_id, t.partner_id, t.updated_at, "
          + "ci.account_id AS initiator_account, cp.account_id AS partner_account, "
          + "e.owner_id, e.asset, e.amount "
          + "FROM trade_sessions t "
          + "JOIN trade_escrow_currency e ON e.trade_id = t.trade_id "
          + "JOIN game_character ci ON ci.id = t.initiator_id "
          + "JOIN game_character cp ON cp.id = t.partner_id "
          + "WHERE t.status = 'COMMITTED' AND e.state = 'SETTLED' AND e.amount > 0";

  private L119ReadOnlySnapshotReader() {}

  public record AccountTelemetry(long accountId, List<ActionEvent> events) {
    public AccountTelemetry {
      events = List.copyOf(Objects.requireNonNull(events, "events must not be null"));
    }
  }

  public record TransferEdge(
      long fromAccountId,
      long toAccountId,
      String asset,
      long amount,
      long timestampMs,
      String tradeId) {
    public TransferEdge {
      Objects.requireNonNull(asset, "asset must not be null");
      Objects.requireNonNull(tradeId, "tradeId must not be null");
    }
  }

  public record SnapshotData(
      Map<Long, AccountTelemetry> accountTelemetry, List<TransferEdge> transferEdges) {
    public SnapshotData {
      accountTelemetry =
          Map.copyOf(Objects.requireNonNull(accountTelemetry, "accountTelemetry must not be null"));
      transferEdges =
          List.copyOf(Objects.requireNonNull(transferEdges, "transferEdges must not be null"));
    }
  }

  public static SnapshotData readSnapshot(Connection connection) throws SQLException {
    verifyQueryOnly(connection);
    if (!tableExists(connection, "game_character")) {
      return new SnapshotData(Map.of(), List.of());
    }
    Map<Long, List<ActionEvent>> eventsByAccount = new LinkedHashMap<>();
    if (tableExists(connection, "character_dungeon_entry")) {
      readDungeonEntries(connection, eventsByAccount);
    }
    if (tableExists(connection, "character_quest_history")) {
      readQuestHistory(connection, eventsByAccount);
    }
    if (tableExists(connection, "track2_merchant_sale")) {
      readMerchantSales(connection, eventsByAccount);
    }
    List<TransferEdge> transfers = readTransferEdges(connection);
    Map<Long, AccountTelemetry> telemetry = buildTelemetryMap(eventsByAccount);
    return new SnapshotData(telemetry, transfers);
  }

  public static void verifyQueryOnly(Connection connection) throws SQLException {
    if (connection == null) {
      throw new IllegalStateException("Read-only snapshot connection must not be null");
    }
    try (Statement stmt = connection.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA query_only")) {
      if (!rs.next() || rs.getInt(1) != 1) {
        throw new IllegalStateException(
            "Refusing snapshot read: connection does not have PRAGMA query_only = ON");
      }
    }
  }

  static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_TABLE_EXISTS)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void readDungeonEntries(
      Connection connection, Map<Long, List<ActionEvent>> eventsByAccount) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_DUNGEON_ENTRIES);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        long accountId = rs.getLong(1);
        addEventIfValid(
            eventsByAccount,
            accountId,
            rs.getString(2),
            L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER);
      }
    }
  }

  private static void readQuestHistory(
      Connection connection, Map<Long, List<ActionEvent>> eventsByAccount) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_QUEST_HISTORY);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        long accountId = rs.getLong(1);
        addEventIfValid(
            eventsByAccount,
            accountId,
            rs.getString(2),
            L119BehaviorFingerprintExtractor.ACTION_QUEST_ACCEPT);
        addEventIfValid(
            eventsByAccount,
            accountId,
            rs.getString(3),
            L119BehaviorFingerprintExtractor.ACTION_QUEST_COMPLETE);
        addEventIfValid(
            eventsByAccount,
            accountId,
            rs.getString(4),
            L119BehaviorFingerprintExtractor.ACTION_QUEST_SUBMIT);
      }
    }
  }

  private static void readMerchantSales(
      Connection connection, Map<Long, List<ActionEvent>> eventsByAccount) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_MERCHANT_SALES);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        long accountId = rs.getLong(1);
        addEventIfValid(
            eventsByAccount,
            accountId,
            rs.getString(2),
            L119BehaviorFingerprintExtractor.ACTION_MERCHANT_SALE);
      }
    }
  }

  private static List<TransferEdge> readTransferEdges(Connection connection) throws SQLException {
    if (!tableExists(connection, "trade_sessions")
        || !tableExists(connection, "trade_escrow_currency")) {
      return List.of();
    }
    List<TransferEdge> edges = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(SQL_TRADE_TRANSFERS);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        TransferEdge edge = parseTransferEdge(rs);
        if (edge != null) {
          edges.add(edge);
        }
      }
    }
    edges.sort(Comparator.comparingLong(TransferEdge::timestampMs));
    return edges;
  }

  private static TransferEdge parseTransferEdge(ResultSet rs) throws SQLException {
    String tradeId = rs.getString("trade_id");
    long initiatorId = rs.getLong("initiator_id");
    long partnerId = rs.getLong("partner_id");
    long ownerId = rs.getLong("owner_id");
    long initiatorAccount = rs.getLong("initiator_account");
    long partnerAccount = rs.getLong("partner_account");
    long fromAccount;
    long toAccount;
    if (ownerId == initiatorId) {
      fromAccount = initiatorAccount;
      toAccount = partnerAccount;
    } else if (ownerId == partnerId) {
      fromAccount = partnerAccount;
      toAccount = initiatorAccount;
    } else {
      return null;
    }
    long timestampMs = parseTimestampMs(rs.getString("updated_at"));
    if (timestampMs < 0L) {
      return null;
    }
    String asset = rs.getString("asset");
    long amount = rs.getLong("amount");
    return new TransferEdge(fromAccount, toAccount, asset, amount, timestampMs, tradeId);
  }

  private static Map<Long, AccountTelemetry> buildTelemetryMap(
      Map<Long, List<ActionEvent>> eventsByAccount) {
    Map<Long, AccountTelemetry> result = new LinkedHashMap<>();
    for (Map.Entry<Long, List<ActionEvent>> entry : eventsByAccount.entrySet()) {
      List<ActionEvent> list = entry.getValue();
      list.sort(Comparator.comparingLong(ActionEvent::timestampMs));
      result.put(entry.getKey(), new AccountTelemetry(entry.getKey(), list));
    }
    return result;
  }

  private static void addEventIfValid(
      Map<Long, List<ActionEvent>> eventsByAccount,
      long accountId,
      String rawTimestamp,
      String actionCode) {
    long ts = parseTimestampMs(rawTimestamp);
    if (ts < 0L) {
      return;
    }
    eventsByAccount
        .computeIfAbsent(accountId, ignored -> new ArrayList<>())
        .add(new ActionEvent(ts, actionCode));
  }

  static long parseTimestampMs(String raw) {
    if (raw == null) {
      return -1L;
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      return -1L;
    }
    if (isAsciiDigits(trimmed)) {
      long numeric = Long.parseLong(trimmed);
      return numeric >= EPOCH_MILLIS_THRESHOLD ? numeric : numeric * 1000L;
    }
    try {
      return Instant.parse(trimmed).toEpochMilli();
    } catch (DateTimeParseException ignored) {
      return parseSqliteDateTime(trimmed);
    }
  }

  private static long parseSqliteDateTime(String text) {
    try {
      DateTimeFormatter fmt = text.contains(".") ? SQLITE_MILLIS_FMT : SQLITE_SECONDS_FMT;
      return LocalDateTime.parse(text, fmt).toInstant(ZoneOffset.UTC).toEpochMilli();
    } catch (DateTimeParseException ignored) {
      return -1L;
    }
  }

  private static boolean isAsciiDigits(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }
}
