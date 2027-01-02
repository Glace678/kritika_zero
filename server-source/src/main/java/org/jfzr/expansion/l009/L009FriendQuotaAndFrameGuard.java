/* 【模块职责】提供好友接收方待审配额、软删幽灵排除、TTL 清理、滑动窗口限流、严格文本/u16 宽串校验与 65,529B 单帧分片守护。
 * 【上游入口与下游输出】供 FriendLedger、SocialBody、RoleTextFields 与 FriendPushBridge 按 L009_wiring.md 挂载；读写 p12_friend_relation 与自举表 l009_friend_apply_rate。
 * 【线程模型与不变量】全部为无状态静态方法，复用调用方 SQLite Connection 事务；单帧预算严格 <= 65,529B，u16 宽串长度严格 <= 65,535 码元。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改配额、校验或分片规则后运行 org.jfzr.expansion.L009FriendQuotaAndFrameGuardTest。
 */

package org.jfzr.expansion.l009;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.ToIntFunction;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;

public final class L009FriendQuotaAndFrameGuard {
  public static final int MAX_INCOMING_PENDING = 50;
  public static final long DEFAULT_PENDING_TTL_MILLIS = 7L * 24L * 60L * 60L * 1000L;
  public static final int DEFAULT_RATE_WINDOW_LIMIT = 20;
  public static final long DEFAULT_RATE_WINDOW_MILLIS = 60_000L;
  public static final int MAX_IDENTITY_CODE_UNITS = 32;
  public static final int MAX_MEMO_UTF16_BYTES = 1_204;
  public static final int MAX_WSTR_CODE_UNITS = 65_535;
  public static final int MAX_OUTBOUND_FRAME_BYTES = 65_529;
  public static final int DEFAULT_SAFE_FRAME_PAYLOAD_BYTES = 60_000;
  public static final int FRAME_HEADER_OVERHEAD_BYTES = 6;
  public static final int CONTAINER_HEADER_OVERHEAD_BYTES = 12;
  public static final int ENTRY_HEADER_OVERHEAD_BYTES = 4;
  public static final String FEATURE_SWITCH_PROP = "jfzr.l009.friendGuard.enabled";

  private static final String KIND_BEST_FRIEND = "BEST_FRIEND";

  private L009FriendQuotaAndFrameGuard() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(FEATURE_SWITCH_PROP, "true"));
  }

  public static int countIncomingPending(Connection conn, String targetName) throws SQLException {
    Objects.requireNonNull(conn, "connection must not be null");
    requireValidTarget(targetName);
    String sql = """
        SELECT COUNT(*)
        FROM p12_friend_relation peer
        JOIN game_character sender
          ON sender.id = peer.character_id AND sender.delete_at IS NULL
        JOIN game_character target
          ON target.name = peer.target_name AND target.delete_at IS NULL
        WHERE peer.target_name = ?
          AND peer.relation_type = 'FRIEND'
          AND NOT EXISTS (
            SELECT 1 FROM p12_friend_relation own
            WHERE own.character_id = target.id
              AND own.target_name = sender.name
              AND own.relation_type = 'FRIEND'
          )
        """;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, targetName);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  public static void checkIncomingPendingQuota(Connection conn, String targetName)
      throws SQLException {
    checkIncomingPendingQuota(conn, targetName, MAX_INCOMING_PENDING);
  }

  public static void checkIncomingPendingQuota(Connection conn, String targetName, int maxPending)
      throws SQLException {
    if (maxPending <= 0) {
      throw new IllegalArgumentException("maxPending must be positive: " + maxPending);
    }
    int activePending = countIncomingPending(conn, targetName);
    if (activePending >= maxPending) {
      throw new BusinessRejectionException("recipient_pending_limit_reached");
    }
  }

  public static int countActiveByKind(Connection conn, int characterId, String kind)
      throws SQLException {
    Objects.requireNonNull(conn, "connection must not be null");
    if (kind == null || kind.isBlank()) {
      throw new IllegalArgumentException("relation kind must not be blank");
    }
    if (KIND_BEST_FRIEND.equals(kind)) {
      return countActiveBestFriends(conn, characterId);
    }
    String sql = """
        SELECT COUNT(*)
        FROM p12_friend_relation rel
        JOIN game_character target
          ON target.name = rel.target_name AND target.delete_at IS NULL
        WHERE rel.character_id = ? AND rel.relation_type = ?
        """;
    return querySingleInt(conn, sql, characterId, kind);
  }

  public static int purgeExpiredPendingApplies(Connection conn, long nowMillis)
      throws SQLException {
    return purgeExpiredPendingApplies(conn, nowMillis, DEFAULT_PENDING_TTL_MILLIS);
  }

  public static int purgeExpiredPendingApplies(Connection conn, long nowMillis, long ttlMillis)
      throws SQLException {
    Objects.requireNonNull(conn, "connection must not be null");
    if (ttlMillis <= 0L) {
      throw new IllegalArgumentException("ttlMillis must be positive: " + ttlMillis);
    }
    long cutoffMillis = nowMillis - ttlMillis;
    String sql = """
        DELETE FROM p12_friend_relation
        WHERE relation_type = 'FRIEND'
          AND updated_at < ?
          AND NOT EXISTS (
            SELECT 1
            FROM game_character sender
            JOIN game_character target
              ON target.name = p12_friend_relation.target_name
             AND target.delete_at IS NULL
            JOIN p12_friend_relation peer
              ON peer.character_id = target.id
             AND peer.target_name = sender.name
             AND peer.relation_type = 'FRIEND'
            WHERE sender.id = p12_friend_relation.character_id
              AND sender.delete_at IS NULL
          )
        """;
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, cutoffMillis);
      return stmt.executeUpdate();
    }
  }

  public static void ensureRateLimitSchema(Connection conn) throws SQLException {
    Objects.requireNonNull(conn, "connection must not be null");
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          """
          CREATE TABLE IF NOT EXISTS l009_friend_apply_rate (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            sender_character_id INTEGER NOT NULL,
            target_name TEXT NOT NULL,
            created_at INTEGER NOT NULL
          )
          """);
      stmt.execute(
          """
          CREATE INDEX IF NOT EXISTS idx_l009_friend_apply_rate_sender_time
            ON l009_friend_apply_rate (sender_character_id, created_at)
          """);
    }
  }

  public static void checkAndRecordApplyRate(
      Connection conn, int senderCharacterId, String targetName, long nowMillis)
      throws SQLException {
    checkAndRecordApplyRate(
        conn,
        senderCharacterId,
        targetName,
        nowMillis,
        DEFAULT_RATE_WINDOW_LIMIT,
        DEFAULT_RATE_WINDOW_MILLIS);
  }

  public static void checkAndRecordApplyRate(
      Connection conn,
      int senderCharacterId,
      String targetName,
      long nowMillis,
      int maxAppliesInWindow,
      long windowMillis)
      throws SQLException {
    Objects.requireNonNull(conn, "connection must not be null");
    requireValidTarget(targetName);
    if (maxAppliesInWindow <= 0 || windowMillis <= 0L) {
      throw new IllegalArgumentException("rate window parameters must be positive");
    }
    ensureRateLimitSchema(conn);
    long windowStart = nowMillis - windowMillis;
    pruneSenderRateWindow(conn, senderCharacterId, windowStart);
    int recentCount = countSenderRateWindow(conn, senderCharacterId, windowStart);
    if (recentCount >= maxAppliesInWindow) {
      throw new BusinessRejectionException("friend_apply_rate_limited");
    }
    insertRateRecord(conn, senderCharacterId, targetName, nowMillis);
  }

  public static String validateIdentityText(String raw) {
    return validateIdentityText(raw, MAX_IDENTITY_CODE_UNITS);
  }

  public static String validateIdentityText(String raw, int maxCodeUnits) {
    if (maxCodeUnits <= 0) {
      throw new IllegalArgumentException("maxCodeUnits must be positive: " + maxCodeUnits);
    }
    if (raw == null || raw.isBlank() || !raw.equals(raw.strip())) {
      throw new BusinessRejectionException("missing or padded identity");
    }
    if (raw.length() > maxCodeUnits) {
      throw new BusinessRejectionException("identity too long");
    }
    if (containsForbiddenTextChar(raw)) {
      throw new BusinessRejectionException("invalid identity characters");
    }
    return raw;
  }

  public static String validateMemoByteBudget(String escapedMemo) {
    return validateMemoByteBudget(escapedMemo, MAX_MEMO_UTF16_BYTES);
  }

  public static String validateMemoByteBudget(String escapedMemo, int maxUtf16Bytes) {
    if (maxUtf16Bytes < 4) {
      throw new IllegalArgumentException("maxUtf16Bytes must be at least 4: " + maxUtf16Bytes);
    }
    if (escapedMemo == null) {
      throw new BusinessRejectionException("missing memo");
    }
    if (containsForbiddenTextChar(escapedMemo)) {
      throw new BusinessRejectionException("invalid memo characters");
    }
    int codeUnitsWithNul = escapedMemo.length() + 1;
    int wireBytes = 2 + codeUnitsWithNul * 2;
    if (codeUnitsWithNul > MAX_WSTR_CODE_UNITS || wireBytes > maxUtf16Bytes) {
      throw new BusinessRejectionException("memo_byte_budget_exceeded");
    }
    return escapedMemo;
  }

  public static int estimateWstrBytes(String value) {
    int length = value == null ? 0 : value.length();
    return 2 + (length + 1) * 2;
  }

  public static byte[] encodeSafeWstr(String value) {
    if (value == null) {
      throw new IllegalArgumentException("wstr value must not be null");
    }
    if (hasInvalidWstrChar(value)) {
      throw new IllegalArgumentException(
          "wstr contains embedded NUL, unpaired surrogate, or Unicode noncharacter");
    }
    int codeUnits = value.length() + 1;
    if (codeUnits > MAX_WSTR_CODE_UNITS) {
      throw new IllegalArgumentException(
          "wstr code unit length exceeds u16 limit 65535: " + codeUnits);
    }
    byte[] payload = (value + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    int actualUnits = payload.length / 2;
    if (actualUnits > MAX_WSTR_CODE_UNITS) {
      throw new IllegalArgumentException(
          "encoded wstr code unit length exceeds u16 limit 65535: " + actualUnits);
    }
    byte[] buffer = new byte[2 + payload.length];
    buffer[0] = (byte) (actualUnits & 0xFF);
    buffer[1] = (byte) ((actualUnits >>> 8) & 0xFF);
    System.arraycopy(payload, 0, buffer, 2, payload.length);
    return buffer;
  }

  public static <T> List<List<T>> sliceEntriesWithinFrameBudget(
      List<T> entries, ToIntFunction<T> byteEstimator) {
    return sliceEntriesWithinFrameBudget(entries, byteEstimator, DEFAULT_SAFE_FRAME_PAYLOAD_BYTES);
  }

  public static <T> List<List<T>> sliceEntriesWithinFrameBudget(
      List<T> entries, ToIntFunction<T> byteEstimator, int maxPayloadBytes) {
    return sliceEntriesWithinFrameBudget(
        entries,
        byteEstimator,
        maxPayloadBytes,
        CONTAINER_HEADER_OVERHEAD_BYTES,
        ENTRY_HEADER_OVERHEAD_BYTES);
  }

  public static <T> List<List<T>> sliceEntriesWithinFrameBudget(
      List<T> entries,
      ToIntFunction<T> byteEstimator,
      int maxPayloadBytes,
      int containerHeaderBytes,
      int entryHeaderBytes) {
    Objects.requireNonNull(entries, "entries must not be null");
    Objects.requireNonNull(byteEstimator, "byteEstimator must not be null");
    if (maxPayloadBytes <= 0 || maxPayloadBytes > MAX_OUTBOUND_FRAME_BYTES) {
      throw new IllegalArgumentException(
          "maxPayloadBytes must be in 1.." + MAX_OUTBOUND_FRAME_BYTES + ": " + maxPayloadBytes);
    }
    if (containerHeaderBytes < 0 || entryHeaderBytes < 0) {
      throw new IllegalArgumentException("header overhead bytes must be non-negative");
    }
    int availablePayloadBytes =
        maxPayloadBytes - FRAME_HEADER_OVERHEAD_BYTES - containerHeaderBytes;
    if (availablePayloadBytes <= 0) {
      throw new IllegalArgumentException(
          "frame budget exhausted by header overhead: " + maxPayloadBytes);
    }
    if (entries.isEmpty()) {
      return List.of();
    }
    List<List<T>> batches = new ArrayList<>();
    List<T> currentBatch = new ArrayList<>();
    int currentBytes = 0;
    for (T entry : entries) {
      int entryBytes =
          validateEntryBytes(
              byteEstimator.applyAsInt(entry), entryHeaderBytes, availablePayloadBytes);
      if (!currentBatch.isEmpty() && currentBytes > availablePayloadBytes - entryBytes) {
        batches.add(List.copyOf(currentBatch));
        currentBatch.clear();
        currentBytes = 0;
      }
      currentBatch.add(entry);
      currentBytes += entryBytes;
    }
    if (!currentBatch.isEmpty()) {
      batches.add(List.copyOf(currentBatch));
    }
    return List.copyOf(batches);
  }

  private static int validateEntryBytes(
      int entryBytes, int entryHeaderBytes, int availablePayloadBytes) {
    if (entryBytes < 0) {
      throw new IllegalArgumentException("entry byte size must be non-negative: " + entryBytes);
    }
    long totalEntryBytes = (long) entryBytes + entryHeaderBytes;
    if (totalEntryBytes > availablePayloadBytes) {
      throw new IllegalArgumentException(
          "single entry exceeds frame payload budget: "
              + totalEntryBytes
              + " > "
              + availablePayloadBytes);
    }
    return (int) totalEntryBytes;
  }

  private static boolean containsForbiddenTextChar(String value) {
    if (hasInvalidWstrChar(value)) {
      return true;
    }
    return value
        .codePoints()
        .anyMatch(
            cp ->
                Character.isISOControl(cp)
                    || Character.getType(cp) == Character.FORMAT
                    || cp == 0x2028
                    || cp == 0x2029);
  }

  private static boolean hasInvalidWstrChar(String value) {
    int len = value.length();
    for (int i = 0; i < len; i++) {
      char ch = value.charAt(i);
      if (ch == '\u0000') {
        return true;
      }
      if (Character.isHighSurrogate(ch)) {
        if (i + 1 >= len || !Character.isLowSurrogate(value.charAt(i + 1))) {
          return true;
        }
        int cp = Character.toCodePoint(ch, value.charAt(++i));
        if (isUnicodeNoncharacter(cp)) {
          return true;
        }
      } else if (Character.isLowSurrogate(ch) || isUnicodeNoncharacter(ch)) {
        return true;
      }
    }
    return false;
  }

  private static boolean isUnicodeNoncharacter(int cp) {
    return (cp >= 0xFDD0 && cp <= 0xFDEF)
        || (cp & 0xFFFF) == 0xFFFE
        || (cp & 0xFFFF) == 0xFFFF;
  }

  private static int countActiveBestFriends(Connection conn, int characterId) throws SQLException {
    if (!tableExists(conn, "p12_best_friend_relation")) {
      return 0;
    }
    String accountJoin =
        tableExists(conn, "account")
            ? "JOIN account peerAcct ON peerAcct.login = rel.target_login AND peerAcct.banned = 0\n"
            : "";
    String bestSql =
        "SELECT COUNT(*) FROM p12_best_friend_relation rel\n"
            + "JOIN game_character ch ON ch.id = rel.character_id AND ch.delete_at IS NULL\n"
            + "JOIN game_character actor ON actor.id = ? AND actor.delete_at IS NULL\n"
            + accountJoin
            + "WHERE ch.account_id = actor.account_id";
    return querySingleInt(conn, bestSql, characterId, null);
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_schema WHERE type = 'table' AND name = ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, tableName);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void requireValidTarget(String targetName) {
    if (targetName == null || targetName.isBlank()) {
      throw new BusinessRejectionException("missing target identity");
    }
  }

  private static int querySingleInt(Connection conn, String sql, int characterId, String kind)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      if (kind != null) {
        stmt.setString(2, kind);
      }
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void pruneSenderRateWindow(
      Connection conn, int senderCharacterId, long windowStart) throws SQLException {
    String sql = "DELETE FROM l009_friend_apply_rate WHERE sender_character_id = ? AND created_at < ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, senderCharacterId);
      stmt.setLong(2, windowStart);
      stmt.executeUpdate();
    }
  }

  private static int countSenderRateWindow(
      Connection conn, int senderCharacterId, long windowStart) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM l009_friend_apply_rate WHERE sender_character_id = ? AND created_at >= ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, senderCharacterId);
      stmt.setLong(2, windowStart);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void insertRateRecord(
      Connection conn, int senderCharacterId, String targetName, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT INTO l009_friend_apply_rate(sender_character_id, target_name, created_at) VALUES(?, ?, ?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, senderCharacterId);
      stmt.setString(2, targetName);
      stmt.setLong(3, nowMillis);
      stmt.executeUpdate();
    }
  }
}
