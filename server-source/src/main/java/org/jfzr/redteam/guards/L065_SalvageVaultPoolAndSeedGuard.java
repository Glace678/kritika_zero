/* 【模块职责】提供恢复仓按来源分池容量校验、TTL/FIFO 安全淘汰、确定性分解随机源与恢复手续费扣留策略。
 * 【上游入口与下游输出】供 SalvageVaultSnapshot、MerchantRecoveryVault、DisassembleSync 与 SalvageRecoveryVault 接线调用，读写恢复仓与元表。
 * 【线程模型与不变量】无共享可变状态，线程安全；所有写操作须在 SQLite 即时写锁与 PRAGMA foreign_keys=1 下执行，淘汰后立即释放 StockIdentity 活跃托管。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改分池淘汰、随机派生域或手续费策略后必须运行 L065_SalvageVaultLockupAndRerollFuzzTest 与 build.py。
 */
package org.jfzr.redteam.guards;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.ResultSet;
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
 * L065 零冲突守卫胶囊：
 * 1) 按来源池（SALVAGE 分解池 / MERCHANT 商人回购池）独立计额与 TTL/FIFO 自动淘汰，解除 64 格共池永久锁死；
 * 2) 淘汰时级联清理子表及商人出售投影行，确保 StockIdentity 活跃托管计数归零；
 * 3) 基于 HMAC-SHA256(secret, characterId, itemSerial, recipeKey) 派生确定性随机源，消除恢复重摇 _Jackpot 套利；
 * 4) 提供恢复手续费扣留策略，阻止零金币成本反复恢复。
 */
public final class L065_SalvageVaultPoolAndSeedGuard {
  public static final int DEFAULT_POOL_CAPACITY = L065_SalvageVaultGuard_PR1173.DEFAULT_POOL_CAPACITY;
  public static final long DEFAULT_TTL_MS = 7L * 24L * 60L * 60L * 1000L;
  public static final int MAX_RETAIN_BPS = 10_000;
  public static final int DEFAULT_RESTORE_FEE_RETAIN_BPS = MAX_RETAIN_BPS;

  private static final String HMAC_ALGORITHM = "HmacSHA256";
  private static final byte[] SEED_DOMAIN_V2 =
      "jfzr.l065.salvage.seed.v2:".getBytes(StandardCharsets.UTF_8);
  private static final String SALVAGE_TABLE = "p14_salvage_recovery";
  private static final String MERCHANT_TABLE = "p14_merchant_recovery";
  private static final String MERCHANT_SALE_TABLE = "track2_merchant_sale";
  private static final String META_TABLE = "p14_salvage_recovery_meta";
  private static final DateTimeFormatter SQLITE_UTC_FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

  public enum PoolSource {
    SALVAGE,
    MERCHANT
  }

  public record EvictionReport(
      PoolSource pool,
      int ttlEvicted,
      int fifoEvicted,
      long remainingInPool,
      List<Long> evictedTicketIds) {
    public EvictionReport {
      Objects.requireNonNull(pool, "pool");
      evictedTicketIds = List.copyOf(evictedTicketIds);
    }

    public int totalEvicted() {
      return ttlEvicted + fifoEvicted;
    }
  }

  public record FeeSettlement(int originalFee, int retainedFee, int refundFee) {}

  private record TicketMeta(long ticketId, String createdAt, Long capturedAtMs) {}

  private L065_SalvageVaultPoolAndSeedGuard() {}

  /** 统计指定角色在目标来源池中的活跃票据数量，复用既有分池隔离查询。 */
  public static long countPoolTickets(Connection connection, long owner, PoolSource pool)
      throws SQLException {
    Objects.requireNonNull(pool, "pool");
    return L065_SalvageVaultGuard_PR1173.countPoolTickets(
        connection, owner, pool == PoolSource.MERCHANT);
  }

  /** 记录票据捕获时间戳（毫秒），复用既有元表写入逻辑。 */
  public static void recordCaptureTime(Connection connection, long ticketId, long capturedAtMs)
      throws SQLException {
    L065_SalvageVaultGuard_PR1173.recordCaptureTime(connection, ticketId, capturedAtMs);
  }

  /**
   * 分池容量校验与安全淘汰：
   * 先淘汰目标池中超过 TTL 的过期票据；若剩余数量加 next 仍超过 poolCapacity，再按 FIFO（ticket ASC）淘汰最旧票据。
   * 仅作用于目标来源池，绝不跨池误删；删除票据时同步清理商人投影行以保证 StockIdentity 活跃托管归零。
   */
  public static EvictionReport ensurePoolCapacityWithEviction(
      Connection connection,
      long owner,
      int next,
      PoolSource pool,
      int poolCapacity,
      long nowEpochMs,
      long ttlMs)
      throws SQLException {
    validateEvictionArgs(connection, owner, next, pool, poolCapacity, nowEpochMs, ttlMs);
    requireForeignKeysEnabled(connection);
    if (!tableExists(connection, SALVAGE_TABLE)) {
      return new EvictionReport(pool, 0, 0, 0L, List.of());
    }
    boolean hasMerchant = tableExists(connection, MERCHANT_TABLE);
    if (pool == PoolSource.MERCHANT && !hasMerchant) {
      return new EvictionReport(pool, 0, 0, 0L, List.of());
    }
    List<TicketMeta> ordered = loadOrderedPoolTickets(connection, owner, pool, hasMerchant);
    List<Long> ttlTargets = selectExpiredTickets(ordered, nowEpochMs, ttlMs);
    List<Long> evictedIds = new ArrayList<>();
    int ttlEvicted = evictTickets(connection, owner, pool, hasMerchant, ttlTargets, evictedIds);
    long afterTtl = ordered.size() - (long) ttlEvicted;
    int fifoEvicted = evictOldestIfFull(
        connection, owner, pool, hasMerchant, ordered, ttlTargets, afterTtl, next, poolCapacity, evictedIds);
    long remaining = countPoolTickets(connection, owner, pool);
    if (remaining + next > poolCapacity) {
      throw new IllegalStateException("Pool capacity still exceeded after eviction");
    }
    return new EvictionReport(pool, ttlEvicted, fifoEvicted, remaining, evictedIds);
  }

  /**
   * 基于 (characterId, itemSerial, recipeKey) 与服务端密钥派生 64 位确定性种子。
   * 同一角色对同一装备序列与同一配方键重复“分解 -> 恢复 -> 再分解”将得到完全一致的种子。
   */
  public static long deterministicSeed(
      byte[] secret, long characterId, long itemSerial, String recipeKey) {
    if (secret == null || secret.length == 0) {
      throw new IllegalArgumentException("Server salvage secret must not be null or empty");
    }
    if (characterId <= 0L) {
      throw new IllegalArgumentException("Character id must be positive");
    }
    if (itemSerial == 0L) {
      throw new IllegalArgumentException("Item serial must be non-zero");
    }
    if (recipeKey == null || recipeKey.isBlank()) {
      throw new IllegalArgumentException("Recipe key must not be null or blank");
    }
    byte[] recipeBytes = recipeKey.trim().getBytes(StandardCharsets.UTF_8);
    ByteBuffer payload = ByteBuffer.allocate(Long.BYTES * 2 + Integer.BYTES + recipeBytes.length);
    payload.putLong(characterId).putLong(itemSerial).putInt(recipeBytes.length).put(recipeBytes);
    try {
      Mac mac = Mac.getInstance(HMAC_ALGORITHM);
      mac.init(new SecretKeySpec(secret, HMAC_ALGORITHM));
      mac.update(SEED_DOMAIN_V2);
      byte[] digest = mac.doFinal(payload.array());
      return ByteBuffer.wrap(digest, 0, Long.BYTES).getLong();
    } catch (GeneralSecurityException error) {
      throw new IllegalStateException("HMAC-SHA256 provider unavailable", error);
    }
  }

  /** 基于 (characterId, itemSerial, recipeKey) 派生确定性 SplittableRandom。 */
  public static SplittableRandom deterministicSalvageRng(
      byte[] secret, long characterId, long itemSerial, String recipeKey) {
    return new SplittableRandom(deterministicSeed(secret, characterId, itemSerial, recipeKey));
  }

  /**
   * 计算恢复手续费扣留与退还金额。
   * 当 originalFee > 0 且 retainBps > 0 时采用向上取整扣留（至少扣留 1 金币），确保恢复存在正向损耗。
   */
  public static FeeSettlement computeRestoreFeeSettlement(int originalFee, int retainBps) {
    if (originalFee < 0) {
      throw new IllegalArgumentException("Original salvage fee must be non-negative");
    }
    if (retainBps < 0 || retainBps > MAX_RETAIN_BPS) {
      throw new IllegalArgumentException("Retain basis points must be between 0 and 10000");
    }
    if (originalFee == 0 || retainBps == 0) {
      return new FeeSettlement(originalFee, 0, originalFee);
    }
    long numerator = (long) originalFee * retainBps + (MAX_RETAIN_BPS - 1L);
    int retained = (int) Math.min(originalFee, numerator / MAX_RETAIN_BPS);
    return new FeeSettlement(originalFee, retained, originalFee - retained);
  }

  /** 默认恢复手续费扣留策略：扣留 100% 原分解手续费（退还 0 金币）。 */
  public static FeeSettlement computeRestoreFeeSettlement(int originalFee) {
    return computeRestoreFeeSettlement(originalFee, DEFAULT_RESTORE_FEE_RETAIN_BPS);
  }

  private static void validateEvictionArgs(
      Connection connection,
      long owner,
      int next,
      PoolSource pool,
      int poolCapacity,
      long nowEpochMs,
      long ttlMs) {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(pool, "pool");
    if (owner <= 0L) {
      throw new IllegalArgumentException("Owner character id must be positive");
    }
    if (next <= 0 || poolCapacity <= 0) {
      throw new IllegalArgumentException("Invalid pool capacity request");
    }
    if (next > poolCapacity) {
      throw new IllegalArgumentException("Requested slots exceed pool capacity");
    }
    if (nowEpochMs < 0L || ttlMs < 0L) {
      throw new IllegalArgumentException("Timestamps and TTL must be non-negative");
    }
  }

  private static int evictOldestIfFull(
      Connection connection,
      long owner,
      PoolSource pool,
      boolean hasMerchant,
      List<TicketMeta> ordered,
      List<Long> alreadyEvicted,
      long remainingAfterTtl,
      int next,
      int poolCapacity,
      List<Long> evictedIds)
      throws SQLException {
    long overflow = remainingAfterTtl + next - poolCapacity;
    if (overflow <= 0L) {
      return 0;
    }
    var fifoTargets = new ArrayList<Long>((int) overflow);
    for (TicketMeta meta : ordered) {
      if (fifoTargets.size() >= overflow) {
        break;
      }
      if (!alreadyEvicted.contains(meta.ticketId())) {
        fifoTargets.add(meta.ticketId());
      }
    }
    return evictTickets(connection, owner, pool, hasMerchant, fifoTargets, evictedIds);
  }

  private static List<TicketMeta> loadOrderedPoolTickets(
      Connection connection, long owner, PoolSource pool, boolean hasMerchant) throws SQLException {
    boolean hasMeta = tableExists(connection, META_TABLE);
    String sql = buildPoolQuery(pool, hasMerchant, hasMeta);
    var list = new ArrayList<TicketMeta>();
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (var rows = ps.executeQuery()) {
        while (rows.next()) {
          Long capturedAtMs = hasMeta ? readNullableLong(rows, 3) : null;
          list.add(new TicketMeta(rows.getLong(1), rows.getString(2), capturedAtMs));
        }
      }
    }
    return list;
  }

  private static String buildPoolQuery(PoolSource pool, boolean hasMerchant, boolean hasMeta) {
    String select = hasMeta
        ? "SELECT v.ticket, v.created_at, meta.captured_at_ms FROM p14_salvage_recovery v "
            + "LEFT JOIN p14_salvage_recovery_meta meta ON meta.ticket = v.ticket "
        : "SELECT v.ticket, v.created_at FROM p14_salvage_recovery v ";
    if (pool == PoolSource.MERCHANT) {
      return select
          + "JOIN p14_merchant_recovery m ON m.ticket = v.ticket "
          + "WHERE v.character_id = ? ORDER BY v.ticket ASC";
    }
    String filter = hasMerchant
        ? " AND NOT EXISTS (SELECT 1 FROM p14_merchant_recovery m WHERE m.ticket = v.ticket)"
        : "";
    return select + "WHERE v.character_id = ?" + filter + " ORDER BY v.ticket ASC";
  }

  private static List<Long> selectExpiredTickets(
      List<TicketMeta> ordered, long nowEpochMs, long ttlMs) {
    if (ttlMs == Long.MAX_VALUE) {
      return List.of();
    }
    long cutoffEpochMs = nowEpochMs > ttlMs ? nowEpochMs - ttlMs : 0L;
    var expired = new ArrayList<Long>();
    for (TicketMeta meta : ordered) {
      long ticketEpochMs =
          meta.capturedAtMs() != null ? meta.capturedAtMs() : parseEpochMs(meta.createdAt());
      if (ticketEpochMs >= 0L && ticketEpochMs <= cutoffEpochMs) {
        expired.add(meta.ticketId());
      }
    }
    return expired;
  }

  private static int evictTickets(
      Connection connection,
      long owner,
      PoolSource pool,
      boolean hasMerchant,
      List<Long> tickets,
      List<Long> evictedIds)
      throws SQLException {
    if (tickets.isEmpty()) {
      return 0;
    }
    boolean hasMerchantSale =
        pool == PoolSource.MERCHANT && tableExists(connection, MERCHANT_SALE_TABLE);
    String deleteSql = buildDeleteSql(pool, hasMerchant);
    int deleted = 0;
    try (var ps = connection.prepareStatement(deleteSql)) {
      for (long ticketId : tickets) {
        if (hasMerchantSale) {
          deleteLinkedMerchantProjection(connection, owner, ticketId);
        }
        ps.setLong(1, ticketId);
        ps.setLong(2, owner);
        if (ps.executeUpdate() == 1) {
          deleted++;
          evictedIds.add(ticketId);
        }
      }
    }
    return deleted;
  }

  private static String buildDeleteSql(PoolSource pool, boolean hasMerchant) {
    if (pool == PoolSource.MERCHANT) {
      return """
          DELETE FROM p14_salvage_recovery
          WHERE ticket = ? AND character_id = ?
            AND EXISTS (SELECT 1 FROM p14_merchant_recovery m WHERE m.ticket = p14_salvage_recovery.ticket)
          """;
    }
    if (hasMerchant) {
      return """
          DELETE FROM p14_salvage_recovery
          WHERE ticket = ? AND character_id = ?
            AND NOT EXISTS (SELECT 1 FROM p14_merchant_recovery m WHERE m.ticket = p14_salvage_recovery.ticket)
          """;
    }
    return "DELETE FROM p14_salvage_recovery WHERE ticket = ? AND character_id = ?";
  }

  private static void deleteLinkedMerchantProjection(
      Connection connection, long owner, long ticketId) throws SQLException {
    String findSale = """
        SELECT m.legacy_sale FROM p14_merchant_recovery m
        JOIN p14_salvage_recovery v ON v.ticket = m.ticket
        WHERE m.ticket = ? AND v.character_id = ?
        """;
    Long legacySaleId = null;
    try (var ps = connection.prepareStatement(findSale)) {
      ps.setLong(1, ticketId);
      ps.setLong(2, owner);
      try (var rows = ps.executeQuery()) {
        if (rows.next()) {
          legacySaleId = rows.getLong(1);
        }
      }
    }
    if (legacySaleId == null) {
      return;
    }
    try (var del = connection.prepareStatement(
        "DELETE FROM track2_merchant_sale WHERE id = ? AND owner = ?")) {
      del.setLong(1, legacySaleId);
      del.setLong(2, owner);
      del.executeUpdate();
    }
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

  private static Long readNullableLong(ResultSet rows, int columnIndex) throws SQLException {
    long value = rows.getLong(columnIndex);
    return rows.wasNull() ? null : value;
  }

  private static void requireForeignKeysEnabled(Connection connection) throws SQLException {
    if (queryLong(connection, "SELECT foreign_keys FROM pragma_foreign_keys") != 1L) {
      throw new SQLException("PRAGMA foreign_keys must be enabled for cascade ticket eviction");
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    return queryLong(
        connection,
        "SELECT count(*) FROM sqlite_schema WHERE type = 'table' AND name = ?",
        tableName) == 1L;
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
