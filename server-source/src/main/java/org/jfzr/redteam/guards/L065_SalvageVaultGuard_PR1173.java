/* 【模块职责】提供分解回收保险箱的确定性 PRNG 派生、分池容量隔离计数与受控超期/显式放弃清理守卫。
 * 【上游入口与下游输出】供 DisassembleSync/DisassembleService/SalvageVaultSnapshot/MerchantRecoveryVault 接线调用，读写 p14_salvage_recovery 及可选元表。
 * 【线程模型与不变量】无共享可变状态，线程安全；所有写操作由调用方持有 SQLite 即时写锁执行，强制外键级联并严格隔离商人回购池。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改派生域或清理条件后必须运行 JewelImprintCraftFuzzTest_PR1173 与既有 Salvage 回归套件。
 */
package org.jfzr.redteam.guards;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 零冲突守卫胶囊（L065）：
 * 1) 基于 HMAC-SHA256(serverSecret, equipmentUid) 为每件装备派生确定性 SplittableRandom，消除恢复重摇套利；
 * 2) 按 p14_merchant_recovery 关联严格隔离分解池与商人回购池计数；
 * 3) 提供受控 TTL 清理与显式放弃能力，解决 64 格硬上限永久锁死问题。
 */
public final class L065_SalvageVaultGuard_PR1173 {
  public static final int DEFAULT_POOL_CAPACITY = 64;

  private static final String HMAC_ALGORITHM = "HmacSHA256";
  private static final byte[] DOMAIN_PREFIX =
      "jfzr.l065.salvage.v1:".getBytes(StandardCharsets.UTF_8);
  private static final String SALVAGE_TABLE = "p14_salvage_recovery";
  private static final String MERCHANT_TABLE = "p14_merchant_recovery";
  private static final String META_TABLE = "p14_salvage_recovery_meta";
  private static final DateTimeFormatter SQLITE_UTC_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  private L065_SalvageVaultGuard_PR1173() {}

  /**
   * 按服务端密钥与装备物理唯一 UID 派生确定性 SplittableRandom。
   * 同一装备反复“分解 -> 恢复 -> 再分解”将获得完全一致的随机流，彻底消除零成本重摇 _Jackpot 套利。
   */
  public static SplittableRandom deterministicSalvageRng(byte[] secret, long equipmentUid) {
    if (secret == null || secret.length == 0) {
      throw new IllegalArgumentException("Server salvage secret must not be null or empty");
    }
    if (equipmentUid == 0L) {
      throw new IllegalArgumentException("Equipment UID must be non-zero");
    }
    try {
      Mac mac = Mac.getInstance(HMAC_ALGORITHM);
      mac.init(new SecretKeySpec(secret, HMAC_ALGORITHM));
      mac.update(DOMAIN_PREFIX);
      byte[] uidBytes = ByteBuffer.allocate(Long.BYTES).putLong(equipmentUid).array();
      byte[] digest = mac.doFinal(uidBytes);
      long seed = ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
      return new SplittableRandom(seed);
    } catch (GeneralSecurityException error) {
      throw new IllegalStateException("HMAC-SHA256 provider unavailable", error);
    }
  }

  /**
   * 统计指定角色在分解池（merchantPool=false）或商人回购池（merchantPool=true）中的活跃凭据数。
   * 两池按 p14_merchant_recovery 关联严格隔离，互不挤占配额。
   */
  public static long countPoolTickets(Connection connection, long owner, boolean merchantPool)
      throws SQLException {
    requireConnectionAndOwner(connection, owner);
    if (!tableExists(connection, SALVAGE_TABLE)) {
      return 0L;
    }
    boolean hasMerchant = tableExists(connection, MERCHANT_TABLE);
    if (merchantPool) {
      if (!hasMerchant) {
        return 0L;
      }
      String sql = """
          SELECT count(*) FROM p14_salvage_recovery v
          JOIN p14_merchant_recovery m ON m.ticket = v.ticket
          WHERE v.character_id = ?
          """;
      return queryLong(connection, sql, owner);
    }
    String sql = hasMerchant
        ? """
          SELECT count(*) FROM p14_salvage_recovery v
          WHERE v.character_id = ?
            AND NOT EXISTS (SELECT 1 FROM p14_merchant_recovery m WHERE m.ticket = v.ticket)
          """
        : "SELECT count(*) FROM p14_salvage_recovery WHERE character_id = ?";
    return queryLong(connection, sql, owner);
  }

  /**
   * 分池容量守卫：仅校验目标池（分解池或商人回购池）配额，避免两池互相锁死。
   */
  public static void ensurePoolCapacity(
      Connection connection, long owner, int next, boolean merchantPool, int poolCapacity)
      throws SQLException {
    if (next <= 0 || poolCapacity <= 0) {
      throw new IllegalArgumentException("Invalid pool capacity request");
    }
    long existing = countPoolTickets(connection, owner, merchantPool);
    if (existing + next > poolCapacity) {
      String poolName = merchantPool ? "merchant" : "salvage";
      throw new IllegalArgumentException("Full " + poolName + " recovery vault");
    }
  }

  /**
   * 创建可选的凭据捕获时间戳元表，用于精确记录分解/写入时刻（不改动既有表结构）。
   */
  public static void ensureMetaTable(Connection connection) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    try (var sql = connection.createStatement()) {
      sql.execute("""
          CREATE TABLE IF NOT EXISTS p14_salvage_recovery_meta (
            ticket INTEGER PRIMARY KEY REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
            captured_at_ms INTEGER NOT NULL CHECK(captured_at_ms >= 0)
          ) STRICT
          """);
    }
  }

  /**
   * 记录指定凭据的精确捕获时间戳（毫秒），供后续 TTL 清理优先读取。
   */
  public static void recordCaptureTime(Connection connection, long ticketId, long capturedAtMs)
      throws SQLException {
    Objects.requireNonNull(connection, "connection");
    if (ticketId <= 0 || capturedAtMs < 0) {
      throw new IllegalArgumentException("Invalid ticket capture timestamp");
    }
    ensureMetaTable(connection);
    String sql = """
        INSERT INTO p14_salvage_recovery_meta(ticket, captured_at_ms) VALUES(?, ?)
        ON CONFLICT(ticket) DO UPDATE SET captured_at_ms = excluded.captured_at_ms
        """;
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, ticketId);
      ps.setLong(2, capturedAtMs);
      ps.executeUpdate();
    }
  }

  /**
   * 受控清理角色在分解池中的超期或显式放弃凭据（绝不触碰 p14_merchant_recovery 商人回购凭据）。
   * 当 cutoffEpochMs == Long.MAX_VALUE 时视为显式全量放弃分解池凭据；否则仅清理时间戳 <= cutoffEpochMs 的凭据。
   */
  public static int purgeExpiredOrDismissTickets(
      Connection connection, long owner, long cutoffEpochMs) throws SQLException {
    requireConnectionAndOwner(connection, owner);
    if (cutoffEpochMs < 0L) {
      throw new IllegalArgumentException("Cutoff epoch milliseconds must be non-negative");
    }
    requireForeignKeysEnabled(connection);
    if (!tableExists(connection, SALVAGE_TABLE)) {
      return 0;
    }
    boolean hasMerchant = tableExists(connection, MERCHANT_TABLE);
    List<Long> expiredTickets = findPurgeCandidates(connection, owner, cutoffEpochMs, hasMerchant);
    if (expiredTickets.isEmpty()) {
      return 0;
    }
    return deleteSalvageTickets(connection, owner, expiredTickets, hasMerchant);
  }

  /**
   * 显式放弃角色在分解池中的单条凭据；若目标凭据属于商人回购池则拒绝删除。
   */
  public static int dismissTicket(Connection connection, long owner, long ticketId)
      throws SQLException {
    requireConnectionAndOwner(connection, owner);
    if (ticketId <= 0L) {
      throw new IllegalArgumentException("Ticket id must be positive");
    }
    requireForeignKeysEnabled(connection);
    if (!tableExists(connection, SALVAGE_TABLE)) {
      return 0;
    }
    boolean hasMerchant = tableExists(connection, MERCHANT_TABLE);
    return deleteSalvageTickets(connection, owner, List.of(ticketId), hasMerchant);
  }

  private static List<Long> findPurgeCandidates(
      Connection connection, long owner, long cutoffEpochMs, boolean hasMerchant)
      throws SQLException {
    boolean hasMeta = tableExists(connection, META_TABLE);
    String sql = buildCandidateQuery(hasMeta, hasMerchant);
    var candidates = new ArrayList<Long>();
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (var rows = ps.executeQuery()) {
        while (rows.next()) {
          long ticket = rows.getLong(1);
          String createdAt = rows.getString(2);
          Long capturedAtMs = hasMeta ? readNullableLong(rows, 3) : null;
          if (isEligibleForPurge(createdAt, capturedAtMs, cutoffEpochMs)) {
            candidates.add(ticket);
          }
        }
      }
    }
    return candidates;
  }

  private static String buildCandidateQuery(boolean hasMeta, boolean hasMerchant) {
    String select = hasMeta
        ? "SELECT v.ticket, v.created_at, meta.captured_at_ms FROM p14_salvage_recovery v "
            + "LEFT JOIN p14_salvage_recovery_meta meta ON meta.ticket = v.ticket "
        : "SELECT v.ticket, v.created_at FROM p14_salvage_recovery v ";
    String where = "WHERE v.character_id = ?";
    if (hasMerchant) {
      where += " AND NOT EXISTS (SELECT 1 FROM p14_merchant_recovery m WHERE m.ticket = v.ticket)";
    }
    return select + where + " ORDER BY v.ticket ASC";
  }

  private static boolean isEligibleForPurge(
      String createdAt, Long capturedAtMs, long cutoffEpochMs) {
    if (cutoffEpochMs == Long.MAX_VALUE) {
      return true;
    }
    long ticketEpochMs = capturedAtMs != null ? capturedAtMs : parseEpochMs(createdAt);
    return ticketEpochMs >= 0L && ticketEpochMs <= cutoffEpochMs;
  }

  private static int deleteSalvageTickets(
      Connection connection, long owner, List<Long> tickets, boolean hasMerchant)
      throws SQLException {
    String sql = hasMerchant
        ? """
          DELETE FROM p14_salvage_recovery
          WHERE ticket = ? AND character_id = ?
            AND NOT EXISTS (SELECT 1 FROM p14_merchant_recovery m WHERE m.ticket = p14_salvage_recovery.ticket)
          """
        : "DELETE FROM p14_salvage_recovery WHERE ticket = ? AND character_id = ?";
    int deleted = 0;
    try (var ps = connection.prepareStatement(sql)) {
      for (long ticket : tickets) {
        ps.setLong(1, ticket);
        ps.setLong(2, owner);
        deleted += ps.executeUpdate();
      }
    }
    return deleted;
  }

  private static long parseEpochMs(String raw) {
    if (raw == null || raw.isBlank()) {
      return -1L;
    }
    String text = raw.trim();
    if (isAllDigits(text)) {
      long numeric = Long.parseLong(text);
      return numeric >= 1_000_000_000_000L ? numeric : Math.multiplyExact(numeric, 1000L);
    }
    try {
      if (text.contains("T")) {
        return Instant.parse(text).toEpochMilli();
      }
      return LocalDateTime.parse(text, SQLITE_UTC_FORMAT).toInstant(ZoneOffset.UTC).toEpochMilli();
    } catch (DateTimeParseException ignored) {
      return -1L;
    }
  }

  private static boolean isAllDigits(String text) {
    for (int i = 0; i < text.length(); i++) {
      if (!Character.isDigit(text.charAt(i))) {
        return false;
      }
    }
    return !text.isEmpty();
  }

  private static Long readNullableLong(java.sql.ResultSet rows, int columnIndex) throws SQLException {
    long value = rows.getLong(columnIndex);
    return rows.wasNull() ? null : value;
  }

  private static void requireConnectionAndOwner(Connection connection, long owner) {
    Objects.requireNonNull(connection, "connection");
    if (owner <= 0L) {
      throw new IllegalArgumentException("Owner character id must be positive");
    }
  }

  private static void requireForeignKeysEnabled(Connection connection) throws SQLException {
    if (queryLong(connection, "SELECT foreign_keys FROM pragma_foreign_keys") != 1L) {
      throw new SQLException("PRAGMA foreign_keys must be enabled for cascade ticket purge");
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT count(*) FROM sqlite_schema WHERE type = 'table' AND name = ?";
    return queryLong(connection, sql, tableName) == 1L;
  }

  private static long queryLong(Connection connection, String sql, Object... args)
      throws SQLException {
    try (var ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Expected scalar result");
        }
        return rs.getLong(1);
      }
    }
  }
}
