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
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.forensics.L119BehaviorFingerprintExtractor.ActionEvent;

public final class L119ReadOnlySnapshotReader {
  public static final String ACTION_ITEM_ACQUIRED_LEGACY = "ITEM_ACQUIRED_LEGACY";

  private static final DateTimeFormatter SQLITE_FLEXIBLE_FMT =
      new DateTimeFormatterBuilder()
          .appendPattern("yyyy-MM-dd HH:mm:ss")
          .optionalStart()
          .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
          .optionalEnd()
          .toFormatter();
  private static final long EPOCH_MILLIS_THRESHOLD = 1_000_000_000_000L;
  private static final int MAX_SIGNED_LONG_DIGITS = 19;
  private static final long MAX_SECONDS_FOR_MILLIS = Long.MAX_VALUE / 1000L;
  private static final ZoneOffset PRODUCTION_DUNGEON_OFFSET = ZoneOffset.ofHours(8);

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

  public enum TimestampResolution {
    MILLISECOND_LEVEL,
    SECOND_LEVEL
  }

  public record SnapshotReadConfig(
      ZoneOffset dungeonEntryOffset,
      ZoneOffset questHistoryOffset,
      ZoneOffset tradeSessionOffset,
      boolean includeLegacyMerchantSaleTimestamp,
      boolean deduplicateIdenticalQuestTimestamps) {
    public SnapshotReadConfig {
      Objects.requireNonNull(dungeonEntryOffset, "dungeonEntryOffset must not be null");
      Objects.requireNonNull(questHistoryOffset, "questHistoryOffset must not be null");
      Objects.requireNonNull(tradeSessionOffset, "tradeSessionOffset must not be null");
    }

    public static SnapshotReadConfig productionDefaults() {
      return new SnapshotReadConfig(
          PRODUCTION_DUNGEON_OFFSET, ZoneOffset.UTC, ZoneOffset.UTC, false, true);
    }
  }

  public record ReadDiagnostics(
      long skippedInvalidTimestamps,
      long skippedMerchantSaleRows,
      long deduplicatedQuestCompleteEvents) {
    public static final ReadDiagnostics EMPTY = new ReadDiagnostics(0L, 0L, 0L);

    public ReadDiagnostics {
      if (skippedInvalidTimestamps < 0L
          || skippedMerchantSaleRows < 0L
          || deduplicatedQuestCompleteEvents < 0L) {
        throw new IllegalArgumentException("Diagnostic counts must not be negative");
      }
    }
  }

  public record AccountTelemetry(
      long accountId, List<ActionEvent> events, TimestampResolution resolution) {
    public AccountTelemetry {
      events = List.copyOf(Objects.requireNonNull(events, "events must not be null"));
      Objects.requireNonNull(resolution, "resolution must not be null");
    }

    public AccountTelemetry(long accountId, List<ActionEvent> events) {
      this(accountId, events, TimestampResolution.SECOND_LEVEL);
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
      Map<Long, AccountTelemetry> accountTelemetry,
      List<TransferEdge> transferEdges,
      TimestampResolution resolution,
      ReadDiagnostics diagnostics) {
    public SnapshotData {
      accountTelemetry =
          Map.copyOf(Objects.requireNonNull(accountTelemetry, "accountTelemetry must not be null"));
      transferEdges =
          List.copyOf(Objects.requireNonNull(transferEdges, "transferEdges must not be null"));
      Objects.requireNonNull(resolution, "resolution must not be null");
      Objects.requireNonNull(diagnostics, "diagnostics must not be null");
    }

    public SnapshotData(
        Map<Long, AccountTelemetry> accountTelemetry, List<TransferEdge> transferEdges) {
      this(accountTelemetry, transferEdges, TimestampResolution.SECOND_LEVEL, ReadDiagnostics.EMPTY);
    }
  }

  private static final class DiagnosticsAccumulator {
    private long skippedInvalidTimestamps;
    private long skippedMerchantSaleRows;
    private long deduplicatedQuestCompleteEvents;

    private ReadDiagnostics snapshot() {
      return new ReadDiagnostics(
          skippedInvalidTimestamps, skippedMerchantSaleRows, deduplicatedQuestCompleteEvents);
    }
  }

  public static SnapshotData readSnapshot(Connection connection) throws SQLException {
    return readSnapshot(connection, SnapshotReadConfig.productionDefaults());
  }

  public static SnapshotData readSnapshot(Connection connection, SnapshotReadConfig config)
      throws SQLException {
    Objects.requireNonNull(config, "config must not be null");
    verifyQueryOnly(connection);
    if (!tableExists(connection, "game_character")) {
      return new SnapshotData(
          Map.of(), List.of(), TimestampResolution.SECOND_LEVEL, ReadDiagnostics.EMPTY);
    }
    DiagnosticsAccumulator diagnostics = new DiagnosticsAccumulator();
    Map<Long, List<ActionEvent>> eventsByAccount = new LinkedHashMap<>();
    if (tableExists(connection, "character_dungeon_entry")) {
      readDungeonEntries(connection, config, eventsByAccount, diagnostics);
    }
    if (tableExists(connection, "character_quest_history")) {
      readQuestHistory(connection, config, eventsByAccount, diagnostics);
    }
    if (tableExists(connection, "track2_merchant_sale")) {
      readMerchantSales(connection, config, eventsByAccount, diagnostics);
    }
    List<TransferEdge> transfers = readTransferEdges(connection, config, diagnostics);
    Map<Long, AccountTelemetry> telemetry = buildTelemetryMap(eventsByAccount);
    return new SnapshotData(
        telemetry, transfers, TimestampResolution.SECOND_LEVEL, diagnostics.snapshot());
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
      Connection connection,
      SnapshotReadConfig config,
      Map<Long, List<ActionEvent>> eventsByAccount,
      DiagnosticsAccumulator diagnostics)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_DUNGEON_ENTRIES);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        long accountId = rs.getLong(1);
        long ts = parseWithDiagnostics(rs.getString(2), config.dungeonEntryOffset(), diagnostics);
        appendEvent(
            eventsByAccount, accountId, ts, L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER);
      }
    }
  }

  private static void readQuestHistory(
      Connection connection,
      SnapshotReadConfig config,
      Map<Long, List<ActionEvent>> eventsByAccount,
      DiagnosticsAccumulator diagnostics)
      throws SQLException {
    ZoneOffset offset = config.questHistoryOffset();
    try (PreparedStatement ps = connection.prepareStatement(SQL_QUEST_HISTORY);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        long accountId = rs.getLong(1);
        long acceptedMs = parseWithDiagnostics(rs.getString(2), offset, diagnostics);
        long completedMs = parseWithDiagnostics(rs.getString(3), offset, diagnostics);
        long submittedMs = parseWithDiagnostics(rs.getString(4), offset, diagnostics);
        appendEvent(
            eventsByAccount,
            accountId,
            acceptedMs,
            L119BehaviorFingerprintExtractor.ACTION_QUEST_ACCEPT);
        appendQuestCompletionEvents(
            eventsByAccount, accountId, completedMs, submittedMs, config, diagnostics);
      }
    }
  }

  private static void appendQuestCompletionEvents(
      Map<Long, List<ActionEvent>> eventsByAccount,
      long accountId,
      long completedMs,
      long submittedMs,
      SnapshotReadConfig config,
      DiagnosticsAccumulator diagnostics) {
    boolean duplicated =
        config.deduplicateIdenticalQuestTimestamps()
            && completedMs >= 0L
            && submittedMs >= 0L
            && completedMs == submittedMs;
    if (duplicated) {
      diagnostics.deduplicatedQuestCompleteEvents++;
      appendEvent(
          eventsByAccount,
          accountId,
          submittedMs,
          L119BehaviorFingerprintExtractor.ACTION_QUEST_SUBMIT);
      return;
    }
    appendEvent(
        eventsByAccount,
        accountId,
        completedMs,
        L119BehaviorFingerprintExtractor.ACTION_QUEST_COMPLETE);
    appendEvent(
        eventsByAccount,
        accountId,
        submittedMs,
        L119BehaviorFingerprintExtractor.ACTION_QUEST_SUBMIT);
  }

  private static void readMerchantSales(
      Connection connection,
      SnapshotReadConfig config,
      Map<Long, List<ActionEvent>> eventsByAccount,
      DiagnosticsAccumulator diagnostics)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(SQL_MERCHANT_SALES);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (!config.includeLegacyMerchantSaleTimestamp()) {
          diagnostics.skippedMerchantSaleRows++;
          continue;
        }
        long accountId = rs.getLong(1);
        long ts = parseWithDiagnostics(rs.getString(2), ZoneOffset.UTC, diagnostics);
        appendEvent(eventsByAccount, accountId, ts, ACTION_ITEM_ACQUIRED_LEGACY);
      }
    }
  }

  private static List<TransferEdge> readTransferEdges(
      Connection connection, SnapshotReadConfig config, DiagnosticsAccumulator diagnostics)
      throws SQLException {
    if (!tableExists(connection, "trade_sessions")
        || !tableExists(connection, "trade_escrow_currency")) {
      return List.of();
    }
    List<TransferEdge> edges = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(SQL_TRADE_TRANSFERS);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        TransferEdge edge = parseTransferEdge(rs, config.tradeSessionOffset(), diagnostics);
        if (edge != null) {
          edges.add(edge);
        }
      }
    }
    edges.sort(Comparator.comparingLong(TransferEdge::timestampMs));
    return edges;
  }

  private static TransferEdge parseTransferEdge(
      ResultSet rs, ZoneOffset tradeOffset, DiagnosticsAccumulator diagnostics) throws SQLException {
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
    long timestampMs = parseWithDiagnostics(rs.getString("updated_at"), tradeOffset, diagnostics);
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
      result.put(
          entry.getKey(),
          new AccountTelemetry(entry.getKey(), list, TimestampResolution.SECOND_LEVEL));
    }
    return result;
  }

  private static long parseWithDiagnostics(
      String rawTimestamp, ZoneOffset naiveOffset, DiagnosticsAccumulator diagnostics) {
    long ts = parseTimestampMs(rawTimestamp, naiveOffset);
    if (ts < 0L && rawTimestamp != null && !rawTimestamp.isBlank()) {
      diagnostics.skippedInvalidTimestamps++;
    }
    return ts;
  }

  private static void appendEvent(
      Map<Long, List<ActionEvent>> eventsByAccount,
      long accountId,
      long timestampMs,
      String actionCode) {
    if (timestampMs < 0L) {
      return;
    }
    eventsByAccount
        .computeIfAbsent(accountId, ignored -> new ArrayList<>())
        .add(new ActionEvent(timestampMs, actionCode));
  }

  static long parseTimestampMs(String raw) {
    return parseTimestampMs(raw, ZoneOffset.UTC);
  }

  static long parseTimestampMs(String raw, ZoneOffset naiveOffset) {
    Objects.requireNonNull(naiveOffset, "naiveOffset must not be null");
    if (raw == null) {
      return -1L;
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      return -1L;
    }
    if (isAsciiDigits(trimmed)) {
      return parseNumericTimestampMs(trimmed);
    }
    try {
      return OffsetDateTime.parse(trimmed).toInstant().toEpochMilli();
    } catch (DateTimeParseException | ArithmeticException ignored) {
      return parseSqliteDateTime(trimmed, naiveOffset);
    }
  }

  private static long parseNumericTimestampMs(String digits) {
    if (digits.length() > MAX_SIGNED_LONG_DIGITS) {
      return -1L;
    }
    long numeric;
    try {
      numeric = Long.parseLong(digits);
    } catch (NumberFormatException ignored) {
      return -1L;
    }
    if (numeric < 0L) {
      return -1L;
    }
    if (numeric >= EPOCH_MILLIS_THRESHOLD) {
      return numeric;
    }
    if (numeric > MAX_SECONDS_FOR_MILLIS) {
      return -1L;
    }
    return numeric * 1000L;
  }

  private static long parseSqliteDateTime(String text, ZoneOffset naiveOffset) {
    try {
      return LocalDateTime.parse(text, SQLITE_FLEXIBLE_FMT).toInstant(naiveOffset).toEpochMilli();
    } catch (DateTimeParseException | ArithmeticException ignored) {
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
