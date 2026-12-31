// 【模块职责】管理 L008 旁路反黑装备状态表与持久化伤害贡献托管表，并计算防套利分账上限。
// 【上游入口与下游输出】供 L008AntiKickPolicyEngine_PR1004、L008TimeoutAndVoteCoordinator_PR1004 与上游战斗回调读写 SQLite。
// 【线程模型与不变量】无状态持久化存储层；所有写操作走 P12WaveStateDao.runAtomic，残血锁单向置位不回退。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止改动存量 raid_* 表结构；修改后运行 L008AntiKickAndVoteGuardTest_PR1004。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao;

public final class L008RaidGuardStore_PR1004 {
  public static final String FLAG_ENABLED = "jfzr.l008.antikick.enabled";
  public static final String PROP_MIN_CONTRIB_DAMAGE = "jfzr.l008.minContribDamage";
  public static final int FULL_HP_BPS = 10_000;
  public static final int DEFAULT_ANTIKICK_THRESHOLD_BPS = 3_000;
  public static final long DEFAULT_MIN_CONTRIB_DAMAGE = 1_000L;

  public static final String REASON_BOSS_LOW_HP = "BOSS_LOW_HP";
  public static final String REASON_SETTLEMENT_WINDOW = "SETTLEMENT_WINDOW";
  public static final String REASON_FINAL_PHASE = "FINAL_PHASE";

  private static final String DDL_GUARD_STATE =
      "CREATE TABLE IF NOT EXISTS l008_raid_guard_state ("
          + "raid_serial INTEGER PRIMARY KEY, "
          + "boss_hp_ratio_bps INTEGER NOT NULL DEFAULT 10000, "
          + "antikick_threshold_bps INTEGER NOT NULL DEFAULT 3000, "
          + "antikick_locked INTEGER NOT NULL DEFAULT 0, "
          + "lock_reason TEXT NOT NULL DEFAULT '', "
          + "settlement_lock_until_ms INTEGER NOT NULL DEFAULT 0, "
          + "updated_at INTEGER NOT NULL)";

  private static final String DDL_CONTRIB_ESCROW =
      "CREATE TABLE IF NOT EXISTS l008_raid_contrib_escrow ("
          + "raid_serial INTEGER NOT NULL, "
          + "character_id INTEGER NOT NULL, "
          + "peak_damage_dealt INTEGER NOT NULL DEFAULT 0, "
          + "protected_share INTEGER NOT NULL DEFAULT 1, "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (raid_serial, character_id))";

  public record GuardState(
      int raidSerial,
      int bossHpRatioBps,
      int antikickThresholdBps,
      boolean antikickLocked,
      String lockReason,
      long settlementLockUntilMs,
      long updatedAt) {}

  public record ContribEscrow(
      int raidSerial,
      int characterId,
      long peakDamageDealt,
      boolean protectedShare,
      long updatedAt) {}

  public record EscrowLootCap(
      int remainingEligibleCount,
      int protectedEscrowCount,
      int effectiveDivisor,
      long maxGoldPerMember,
      long maxDiaPerMember) {}

  private L008RaidGuardStore_PR1004() {}

  public static boolean isEnabled() {
    return Boolean.parseBoolean(System.getProperty(FLAG_ENABLED, "true"));
  }

  public static long configuredMinContribDamage() {
    String raw = System.getProperty(PROP_MIN_CONTRIB_DAMAGE);
    if (raw == null || raw.isBlank()) {
      return DEFAULT_MIN_CONTRIB_DAMAGE;
    }
    try {
      return Math.max(1L, Long.parseLong(raw.trim()));
    } catch (NumberFormatException ignored) {
      return DEFAULT_MIN_CONTRIB_DAMAGE;
    }
  }

  public static void ensureSchema(P12WaveStateDao dao) {
    if (dao == null) {
      return;
    }
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return null;
    });
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(DDL_GUARD_STATE);
      stmt.execute(DDL_CONTRIB_ESCROW);
    }
  }

  public static GuardState updateBossHpRatio(
      P12WaveStateDao dao, int raidSerial, int hpRatioBps, long nowMs) {
    if (dao == null || raidSerial <= 0) {
      throw new IllegalArgumentException("Invalid raidSerial or dao");
    }
    int clampedBps = Math.max(0, Math.min(FULL_HP_BPS, hpRatioBps));
    long ts = resolveNow(nowMs);
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      GuardState existing = loadGuardStateInTx(conn, raidSerial);
      int threshold = existing != null
          ? existing.antikickThresholdBps()
          : DEFAULT_ANTIKICK_THRESHOLD_BPS;
      boolean wasLocked = existing != null && existing.antikickLocked();
      boolean shouldLock = wasLocked || clampedBps <= threshold;
      String reason = resolveLockReason(existing, shouldLock, REASON_BOSS_LOW_HP);
      long settleUntil = existing != null ? existing.settlementLockUntilMs() : 0L;
      upsertGuardStateInTx(
          conn, raidSerial, clampedBps, threshold, shouldLock, reason, settleUntil, ts);
      syncMemberContribEscrowInTx(conn, raidSerial, configuredMinContribDamage(), ts);
      return new GuardState(
          raidSerial, clampedBps, threshold, shouldLock, reason, settleUntil, ts);
    });
  }

  public static GuardState engageSettlementLock(
      P12WaveStateDao dao, int raidSerial, long durationMs, long nowMs) {
    if (dao == null || raidSerial <= 0) {
      throw new IllegalArgumentException("Invalid raidSerial or dao");
    }
    long ts = resolveNow(nowMs);
    long safeDuration = Math.max(1L, durationMs);
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      GuardState existing = loadGuardStateInTx(conn, raidSerial);
      int hpBps = existing != null ? existing.bossHpRatioBps() : FULL_HP_BPS;
      int threshold = existing != null
          ? existing.antikickThresholdBps()
          : DEFAULT_ANTIKICK_THRESHOLD_BPS;
      long prevUntil = existing != null ? existing.settlementLockUntilMs() : 0L;
      long nextUntil = Math.max(prevUntil, ts + safeDuration);
      String reason = REASON_SETTLEMENT_WINDOW;
      upsertGuardStateInTx(
          conn, raidSerial, hpBps, threshold, true, reason, nextUntil, ts);
      syncMemberContribEscrowInTx(conn, raidSerial, configuredMinContribDamage(), ts);
      return new GuardState(raidSerial, hpBps, threshold, true, reason, nextUntil, ts);
    });
  }

  public static boolean resetOnRaidRetry(P12WaveStateDao dao, int raidSerial, long nowMs) {
    if (dao == null || raidSerial <= 0) {
      return false;
    }
    long ts = resolveNow(nowMs);
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      String state = loadRaidStateInTx(conn, raidSerial);
      if (state != null && !"FAILED".equals(state) && !"RECRUITING".equals(state)) {
        return false;
      }
      upsertGuardStateInTx(
          conn, raidSerial, FULL_HP_BPS, DEFAULT_ANTIKICK_THRESHOLD_BPS, false, "", 0L, ts);
      return true;
    });
  }

  public static GuardState loadGuardState(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return null;
    }
    return dao.runRead(conn -> {
      if (!tableExists(conn, "l008_raid_guard_state")) {
        return null;
      }
      return loadGuardStateInTx(conn, raidSerial);
    });
  }

  public static GuardState loadGuardStateInTx(Connection conn, int raidSerial) throws SQLException {
    String sql = "SELECT boss_hp_ratio_bps, antikick_threshold_bps, antikick_locked, "
        + "lock_reason, settlement_lock_until_ms, updated_at "
        + "FROM l008_raid_guard_state WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuardState(
            raidSerial,
            rs.getInt(1),
            rs.getInt(2),
            rs.getInt(3) != 0,
            rs.getString(4),
            rs.getLong(5),
            rs.getLong(6));
      }
    }
  }

  public static void recordMemberContrib(
      P12WaveStateDao dao, int raidSerial, int characterId, long damageDealt, long nowMs) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return;
    }
    long ts = resolveNow(nowMs);
    long minContrib = configuredMinContribDamage();
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      upsertContribEscrowInTx(conn, raidSerial, characterId, Math.max(0L, damageDealt), minContrib, ts);
      return null;
    });
  }

  public static void syncMemberContribEscrowInTx(
      Connection conn, int raidSerial, long minContribDamage, long nowMs) throws SQLException {
    if (!tableExists(conn, "raid_member")) {
      return;
    }
    String selectSql = "SELECT character_id, damage_dealt FROM raid_member WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int charId = rs.getInt(1);
          long dmg = Math.max(0L, rs.getLong(2));
          upsertContribEscrowInTx(conn, raidSerial, charId, dmg, minContribDamage, nowMs);
        }
      }
    }
  }

  public static void snapshotSingleMemberContribInTx(
      Connection conn, int raidSerial, int characterId, long minContribDamage, long nowMs)
      throws SQLException {
    if (!tableExists(conn, "raid_member")) {
      return;
    }
    String sql = "SELECT damage_dealt FROM raid_member WHERE raid_serial = ? AND character_id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          long dmg = Math.max(0L, rs.getLong(1));
          upsertContribEscrowInTx(conn, raidSerial, characterId, dmg, minContribDamage, nowMs);
        }
      }
    }
  }

  public static EscrowLootCap computeEscrowLootCap(
      P12WaveStateDao dao, int raidSerial, long goldPool, long diaPool) {
    return computeEscrowLootCap(dao, raidSerial, goldPool, diaPool, configuredMinContribDamage());
  }

  public static EscrowLootCap computeEscrowLootCap(
      P12WaveStateDao dao, int raidSerial, long goldPool, long diaPool, long minContribDamage) {
    if (dao == null || raidSerial <= 0) {
      return new EscrowLootCap(0, 0, 1, Math.max(0L, goldPool), Math.max(0L, diaPool));
    }
    long threshold = Math.max(1L, minContribDamage);
    long ts = System.currentTimeMillis();
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      syncMemberContribEscrowInTx(conn, raidSerial, threshold, ts);
      return computeEscrowLootCapInTx(conn, raidSerial, goldPool, diaPool, threshold);
    });
  }

  public static EscrowLootCap computeEscrowLootCapInTx(
      Connection conn, int raidSerial, long goldPool, long diaPool, long minContribDamage)
      throws SQLException {
    long threshold = Math.max(1L, minContribDamage);
    int remaining = countRemainingEligibleInTx(conn, raidSerial, threshold);
    int protectedCount = countProtectedEscrowInTx(conn, raidSerial, threshold);
    int divisor = Math.max(1, Math.max(remaining, protectedCount));
    long safeGold = Math.max(0L, goldPool);
    long safeDia = Math.max(0L, diaPool);
    return new EscrowLootCap(
        remaining, protectedCount, divisor, safeGold / divisor, safeDia / divisor);
  }

  public static ContribEscrow loadMemberEscrow(
      P12WaveStateDao dao, int raidSerial, int characterId) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return null;
    }
    return dao.runRead(conn -> {
      if (!tableExists(conn, "l008_raid_contrib_escrow")) {
        return null;
      }
      String sql = "SELECT peak_damage_dealt, protected_share, updated_at "
          + "FROM l008_raid_contrib_escrow WHERE raid_serial = ? AND character_id = ?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, raidSerial);
        ps.setInt(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            return null;
          }
          return new ContribEscrow(
              raidSerial, characterId, rs.getLong(1), rs.getInt(2) != 0, rs.getLong(3));
        }
      }
    });
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void upsertGuardStateInTx(
      Connection conn, int raidSerial, int hpBps, int thresholdBps,
      boolean locked, String reason, long settleUntilMs, long updatedAt) throws SQLException {
    String sql = "INSERT INTO l008_raid_guard_state("
        + "raid_serial, boss_hp_ratio_bps, antikick_threshold_bps, antikick_locked, "
        + "lock_reason, settlement_lock_until_ms, updated_at) VALUES(?,?,?,?,?,?,?) "
        + "ON CONFLICT(raid_serial) DO UPDATE SET "
        + "boss_hp_ratio_bps = excluded.boss_hp_ratio_bps, "
        + "antikick_threshold_bps = excluded.antikick_threshold_bps, "
        + "antikick_locked = excluded.antikick_locked, "
        + "lock_reason = excluded.lock_reason, "
        + "settlement_lock_until_ms = excluded.settlement_lock_until_ms, "
        + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, hpBps);
      ps.setInt(3, thresholdBps);
      ps.setInt(4, locked ? 1 : 0);
      ps.setString(5, reason == null ? "" : reason);
      ps.setLong(6, settleUntilMs);
      ps.setLong(7, updatedAt);
      ps.executeUpdate();
    }
  }

  private static void upsertContribEscrowInTx(
      Connection conn, int raidSerial, int characterId, long damageDealt,
      long minContribDamage, long updatedAt) throws SQLException {
    int protectedFlag = damageDealt >= minContribDamage ? 1 : 0;
    String sql = "INSERT INTO l008_raid_contrib_escrow("
        + "raid_serial, character_id, peak_damage_dealt, protected_share, updated_at) "
        + "VALUES(?,?,?,?,?) "
        + "ON CONFLICT(raid_serial, character_id) DO UPDATE SET "
        + "peak_damage_dealt = MAX(peak_damage_dealt, excluded.peak_damage_dealt), "
        + "protected_share = CASE WHEN MAX(peak_damage_dealt, excluded.peak_damage_dealt) >= ? "
        + "THEN 1 ELSE 0 END, "
        + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.setLong(3, damageDealt);
      ps.setInt(4, protectedFlag);
      ps.setLong(5, updatedAt);
      ps.setLong(6, minContribDamage);
      ps.executeUpdate();
    }
  }

  private static int countRemainingEligibleInTx(
      Connection conn, int raidSerial, long minContribDamage) throws SQLException {
    if (!tableExists(conn, "raid_member")) {
      return 0;
    }
    String sql = "SELECT COUNT(*) FROM raid_member "
        + "WHERE raid_serial = ? AND member_state = 1 AND damage_dealt >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, minContribDamage);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countProtectedEscrowInTx(
      Connection conn, int raidSerial, long minContribDamage) throws SQLException {
    String sql = "SELECT COUNT(*) FROM l008_raid_contrib_escrow "
        + "WHERE raid_serial = ? AND protected_share = 1 AND peak_damage_dealt >= ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, minContribDamage);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String loadRaidStateInTx(Connection conn, int raidSerial) throws SQLException {
    if (!tableExists(conn, "raid_instance")) {
      return null;
    }
    String sql = "SELECT state FROM raid_instance WHERE raid_serial = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static String resolveLockReason(
      GuardState existing, boolean shouldLock, String triggerReason) {
    if (!shouldLock) {
      return "";
    }
    if (existing != null && existing.lockReason() != null && !existing.lockReason().isEmpty()) {
      return existing.lockReason();
    }
    return triggerReason;
  }

  private static long resolveNow(long nowMs) {
    return nowMs > 0L ? nowMs : System.currentTimeMillis();
  }
}
