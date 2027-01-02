// 【模块职责】管理 L008 旁路反黑装备状态表与持久化贡献托管表，提供残血/结算硬锁与反套利分账上限计算。
// 【上游入口与下游输出】由 L008AntiKickPolicyEngine、L008TimeoutAndVoteCoordinator 及上游战斗房间回调调用，经 P12WaveStateDao 读写独立旁路表。
// 【线程模型与不变量】所有状态变更在 P12WaveStateDao.runAtomic 事务内执行；antikick_locked 同场战斗内单调不可逆，只读查询不建表。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改表结构或分账口径后运行 L008AntiKickAndVoteGuardTest 与 PhaseEPvpRaidRegression。
package org.jfzr.expansion.l008;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao;

public final class L008RaidGuardStore {
  public static final int DEFAULT_BOSS_HP_RATIO_BPS = 10_000;
  public static final int DEFAULT_ANTIKICK_THRESHOLD_BPS = 3_000;
  public static final long DEFAULT_MIN_CONTRIB_DAMAGE = 1_000L;
  public static final long DEFAULT_KICK_INITIATOR_COOLDOWN_MS = 60_000L;
  public static final long DEFAULT_KICK_TARGET_COOLDOWN_MS = 60_000L;
  public static final String PROP_MIN_CONTRIB_DAMAGE = "jfzr.l008.minContribDamage";
  public static final String PROP_KICK_INITIATOR_COOLDOWN_MS = "jfzr.l008.kickInitiatorCooldownMs";
  public static final String PROP_KICK_TARGET_COOLDOWN_MS = "jfzr.l008.kickTargetCooldownMs";
  public static final String COOLDOWN_SCOPE_INITIATOR = "INITIATOR";
  public static final String COOLDOWN_SCOPE_TARGET = "TARGET";

  static final String TABLE_GUARD_STATE = "l008_raid_guard_state";
  static final String TABLE_CONTRIB_ESCROW = "l008_raid_contrib_escrow";
  static final String TABLE_KICK_COOLDOWN = "l008_raid_kick_cooldown";

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS l008_raid_guard_state ("
        + "raid_serial INTEGER PRIMARY KEY, "
        + "boss_hp_ratio_bps INTEGER NOT NULL DEFAULT 10000, "
        + "antikick_threshold_bps INTEGER NOT NULL DEFAULT 3000, "
        + "antikick_locked INTEGER NOT NULL DEFAULT 0, "
        + "lock_reason TEXT NOT NULL DEFAULT '', "
        + "settlement_lock_until_ms INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL)",
    "CREATE TABLE IF NOT EXISTS l008_raid_contrib_escrow ("
        + "raid_serial INTEGER NOT NULL, "
        + "character_id INTEGER NOT NULL, "
        + "peak_damage_dealt INTEGER NOT NULL DEFAULT 0, "
        + "protected_share INTEGER NOT NULL DEFAULT 1, "
        + "updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (raid_serial, character_id))",
    "CREATE TABLE IF NOT EXISTS l008_raid_kick_cooldown ("
        + "raid_serial INTEGER NOT NULL, "
        + "scope TEXT NOT NULL, "
        + "character_id INTEGER NOT NULL, "
        + "cooldown_until_ms INTEGER NOT NULL, "
        + "updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (raid_serial, scope, character_id))"
  };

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

  public record LootCapQuote(
      int raidSerial,
      int remainingEligibleCount,
      int protectedEscrowCount,
      int effectiveDenominator,
      long maxGoldPerMember,
      long maxDiaPerMember) {}

  private L008RaidGuardStore() {}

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

  public static long configuredKickInitiatorCooldownMs() {
    return configuredNonNegativeLong(PROP_KICK_INITIATOR_COOLDOWN_MS, DEFAULT_KICK_INITIATOR_COOLDOWN_MS);
  }

  public static long configuredKickTargetCooldownMs() {
    return configuredNonNegativeLong(PROP_KICK_TARGET_COOLDOWN_MS, DEFAULT_KICK_TARGET_COOLDOWN_MS);
  }

  private static long configuredNonNegativeLong(String prop, long fallback) {
    String raw = System.getProperty(prop);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      return Math.max(0L, Long.parseLong(raw.trim()));
    } catch (NumberFormatException ignored) {
      return fallback;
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
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
  }

  public static GuardState updateBossHpRatio(
      P12WaveStateDao dao, int raidSerial, int hpRatioBps, long nowMs) {
    if (dao == null || raidSerial <= 0) {
      return null;
    }
    ensureSchema(dao);
    return dao.runAtomic(true, conn -> updateBossHpRatioInTx(conn, raidSerial, hpRatioBps, nowMs));
  }

  public static GuardState updateBossHpRatioInTx(
      Connection conn, int raidSerial, int hpRatioBps, long nowMs) throws SQLException {
    ensureSchema(conn);
    int clampedHp = Math.max(0, Math.min(DEFAULT_BOSS_HP_RATIO_BPS, hpRatioBps));
    GuardState prev = loadGuardStateInTx(conn, raidSerial);
    int threshold = prev != null ? prev.antikickThresholdBps() : DEFAULT_ANTIKICK_THRESHOLD_BPS;
    boolean shouldLock = clampedHp <= threshold || (prev != null && prev.antikickLocked());
    String reason = resolveLockReason(prev, clampedHp <= threshold, "BOSS_LOW_HP");
    long settleUntil = prev != null ? prev.settlementLockUntilMs() : 0L;
    upsertGuardStateInTx(conn, raidSerial, clampedHp, threshold, shouldLock, reason, settleUntil, nowMs);
    return new GuardState(raidSerial, clampedHp, threshold, shouldLock, reason, settleUntil, nowMs);
  }

  public static GuardState engageSettlementLock(
      P12WaveStateDao dao, int raidSerial, long durationMs, long nowMs) {
    if (dao == null || raidSerial <= 0) {
      return null;
    }
    ensureSchema(dao);
    return dao.runAtomic(true, conn -> engageSettlementLockInTx(conn, raidSerial, durationMs, nowMs));
  }

  public static GuardState engageSettlementLockInTx(
      Connection conn, int raidSerial, long durationMs, long nowMs) throws SQLException {
    ensureSchema(conn);
    GuardState prev = loadGuardStateInTx(conn, raidSerial);
    int hpRatio = prev != null ? prev.bossHpRatioBps() : DEFAULT_BOSS_HP_RATIO_BPS;
    int threshold = prev != null ? prev.antikickThresholdBps() : DEFAULT_ANTIKICK_THRESHOLD_BPS;
    long requestedUntil = nowMs + Math.max(0L, durationMs);
    long settleUntil = prev != null ? Math.max(prev.settlementLockUntilMs(), requestedUntil) : requestedUntil;
    String reason = resolveLockReason(prev, true, "SETTLEMENT_WINDOW");
    upsertGuardStateInTx(conn, raidSerial, hpRatio, threshold, true, reason, settleUntil, nowMs);
    return new GuardState(raidSerial, hpRatio, threshold, true, reason, settleUntil, nowMs);
  }

  public static void resetOnRaidRetry(P12WaveStateDao dao, int raidSerial, long nowMs) {
    if (dao == null || raidSerial <= 0) {
      return;
    }
    ensureSchema(dao);
    dao.runAtomic(true, conn -> {
      upsertGuardStateInTx(
          conn, raidSerial, DEFAULT_BOSS_HP_RATIO_BPS, DEFAULT_ANTIKICK_THRESHOLD_BPS,
          false, "", 0L, nowMs);
      return null;
    });
  }

  public static GuardState loadGuardState(P12WaveStateDao dao, int raidSerial) {
    if (dao == null || raidSerial <= 0) {
      return null;
    }
    return dao.runRead(conn -> {
      if (!hasTable(conn, TABLE_GUARD_STATE)) {
        return null;
      }
      return loadGuardStateInTx(conn, raidSerial);
    });
  }

  public static GuardState loadGuardStateInTx(Connection conn, int raidSerial) throws SQLException {
    if (!hasTable(conn, TABLE_GUARD_STATE)) {
      return null;
    }
    String sql = "SELECT raid_serial, boss_hp_ratio_bps, antikick_threshold_bps, antikick_locked, "
        + "lock_reason, settlement_lock_until_ms, updated_at "
        + "FROM l008_raid_guard_state WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new GuardState(
            rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4) != 0,
            rs.getString(5), rs.getLong(6), rs.getLong(7));
      }
    }
  }

  public static void recordContribution(
      P12WaveStateDao dao, int raidSerial, int characterId,
      long peakDamageDealt, long minDamageThreshold, long nowMs) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return;
    }
    ensureSchema(dao);
    dao.runAtomic(true, conn -> {
      boolean protectedShare = peakDamageDealt >= Math.max(1L, minDamageThreshold);
      upsertEscrowInTx(conn, raidSerial, characterId, Math.max(0L, peakDamageDealt), protectedShare, nowMs);
      return null;
    });
  }

  public static int syncRaidEscrowFromMembers(
      P12WaveStateDao dao, int raidSerial, long minDamageThreshold, long nowMs) {
    if (dao == null || raidSerial <= 0) {
      return 0;
    }
    ensureSchema(dao);
    return dao.runAtomic(true, conn -> syncRaidEscrowInTx(conn, raidSerial, minDamageThreshold, nowMs));
  }

  public static int syncRaidEscrowInTx(
      Connection conn, int raidSerial, long minDamageThreshold, long nowMs) throws SQLException {
    ensureSchema(conn);
    if (!hasTable(conn, "raid_member")) {
      return 0;
    }
    long minDmg = Math.max(1L, minDamageThreshold);
    int synced = 0;
    String sql = "SELECT character_id, damage_dealt FROM raid_member WHERE raid_serial=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int charId = rs.getInt(1);
          long dmg = Math.max(0L, rs.getLong(2));
          upsertEscrowInTx(conn, raidSerial, charId, dmg, dmg >= minDmg, nowMs);
          synced++;
        }
      }
    }
    return synced;
  }

  public static void snapshotMemberBeforeRemovalInTx(
      Connection conn, int raidSerial, int characterId, long minDamageThreshold, long nowMs)
      throws SQLException {
    ensureSchema(conn);
    if (!hasTable(conn, "raid_member")) {
      return;
    }
    long dmg = loadMemberDamageInTx(conn, raidSerial, characterId);
    if (dmg < 0L) {
      return;
    }
    boolean protectedShare = dmg >= Math.max(1L, minDamageThreshold);
    upsertEscrowInTx(conn, raidSerial, characterId, dmg, protectedShare, nowMs);
  }

  public static ContribEscrow loadEscrow(P12WaveStateDao dao, int raidSerial, int characterId) {
    if (dao == null || raidSerial <= 0 || characterId <= 0) {
      return null;
    }
    return dao.runRead(conn -> loadEscrowInTx(conn, raidSerial, characterId));
  }

  public static ContribEscrow loadEscrowInTx(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    if (!hasTable(conn, TABLE_CONTRIB_ESCROW)) {
      return null;
    }
    String sql = "SELECT raid_serial, character_id, peak_damage_dealt, protected_share, updated_at "
        + "FROM l008_raid_contrib_escrow WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ContribEscrow(
            rs.getInt(1), rs.getInt(2), rs.getLong(3), rs.getInt(4) != 0, rs.getLong(5));
      }
    }
  }

  public static LootCapQuote computeAntiArbitrageLootCap(
      P12WaveStateDao dao, int raidSerial, long goldPool, long diaPool, long minDamageThreshold) {
    if (dao == null || raidSerial <= 0) {
      return new LootCapQuote(raidSerial, 0, 0, 0, 0L, 0L);
    }
    return dao.runRead(
        conn -> computeAntiArbitrageLootCapInTx(conn, raidSerial, goldPool, diaPool, minDamageThreshold));
  }

  public static LootCapQuote computeAntiArbitrageLootCapInTx(
      Connection conn, int raidSerial, long goldPool, long diaPool, long minDamageThreshold)
      throws SQLException {
    long minDmg = Math.max(1L, minDamageThreshold);
    int remaining = countEligibleMembersInTx(conn, raidSerial, minDmg);
    int escrowed = countProtectedEscrowInTx(conn, raidSerial, minDmg);
    int denom = Math.max(remaining, escrowed);
    long safeGold = Math.max(0L, goldPool);
    long safeDia = Math.max(0L, diaPool);
    long maxGold = denom > 0 ? safeGold / denom : 0L;
    long maxDia = denom > 0 ? safeDia / denom : 0L;
    return new LootCapQuote(raidSerial, remaining, escrowed, denom, maxGold, maxDia);
  }

  public static long cappedMemberShare(long totalPool, int effectiveDenominator, int memberIndex) {
    if (totalPool <= 0L || effectiveDenominator <= 0 || memberIndex < 0) {
      return 0L;
    }
    long base = totalPool / effectiveDenominator;
    long rem = totalPool % effectiveDenominator;
    return base + (memberIndex < rem ? 1L : 0L);
  }

  public static boolean isKickCooldownActiveInTx(
      Connection conn, int raidSerial, String scope, int characterId, long nowMs) throws SQLException {
    return L008KickCooldownStore.isActiveInTx(conn, raidSerial, scope, characterId, nowMs);
  }

  public static void recordKickCooldownInTx(
      Connection conn, int raidSerial, String scope, int characterId, long cooldownMs, long nowMs)
      throws SQLException {
    L008KickCooldownStore.recordInTx(conn, raidSerial, scope, characterId, cooldownMs, nowMs);
  }

  public static void clearRaidKickCooldownsInTx(Connection conn, int raidSerial) throws SQLException {
    L008KickCooldownStore.clearRaidInTx(conn, raidSerial);
  }

  static boolean hasTable(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String resolveLockReason(GuardState prev, boolean triggerNow, String newReason) {
    if (prev != null && prev.antikickLocked() && !prev.lockReason().isEmpty()) {
      return prev.lockReason();
    }
    return triggerNow ? newReason : "";
  }

  private static void upsertGuardStateInTx(
      Connection conn, int raidSerial, int bossHpBps, int thresholdBps, boolean locked,
      String lockReason, long settleUntilMs, long nowMs) throws SQLException {
    String sql = "INSERT INTO l008_raid_guard_state("
        + "raid_serial, boss_hp_ratio_bps, antikick_threshold_bps, antikick_locked, "
        + "lock_reason, settlement_lock_until_ms, updated_at) "
        + "VALUES(?,?,?,?,?,?,?) "
        + "ON CONFLICT(raid_serial) DO UPDATE SET "
        + "boss_hp_ratio_bps=excluded.boss_hp_ratio_bps, "
        + "antikick_threshold_bps=excluded.antikick_threshold_bps, "
        + "antikick_locked=excluded.antikick_locked, "
        + "lock_reason=excluded.lock_reason, "
        + "settlement_lock_until_ms=excluded.settlement_lock_until_ms, "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, bossHpBps);
      ps.setInt(3, thresholdBps);
      ps.setInt(4, locked ? 1 : 0);
      ps.setString(5, lockReason == null ? "" : lockReason);
      ps.setLong(6, settleUntilMs);
      ps.setLong(7, nowMs);
      ps.executeUpdate();
    }
  }

  private static void upsertEscrowInTx(
      Connection conn, int raidSerial, int characterId,
      long damageDealt, boolean protectedShare, long nowMs) throws SQLException {
    String sql = "INSERT INTO l008_raid_contrib_escrow("
        + "raid_serial, character_id, peak_damage_dealt, protected_share, updated_at) "
        + "VALUES(?,?,?,?,?) "
        + "ON CONFLICT(raid_serial, character_id) DO UPDATE SET "
        + "peak_damage_dealt=MAX(peak_damage_dealt, excluded.peak_damage_dealt), "
        + "protected_share=MAX(protected_share, excluded.protected_share), "
        + "updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      ps.setLong(3, damageDealt);
      ps.setInt(4, protectedShare ? 1 : 0);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static long loadMemberDamageInTx(Connection conn, int raidSerial, int characterId)
      throws SQLException {
    String sql = "SELECT damage_dealt FROM raid_member WHERE raid_serial=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0L, rs.getLong(1)) : -1L;
      }
    }
  }

  private static int countEligibleMembersInTx(Connection conn, int raidSerial, long minDmg)
      throws SQLException {
    if (!hasTable(conn, "raid_member")) {
      return 0;
    }
    String sql = "SELECT COUNT(*) FROM raid_member WHERE raid_serial=? AND damage_dealt>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, minDmg);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countProtectedEscrowInTx(Connection conn, int raidSerial, long minDmg)
      throws SQLException {
    if (!hasTable(conn, TABLE_CONTRIB_ESCROW)) {
      return 0;
    }
    String sql = "SELECT COUNT(*) FROM l008_raid_contrib_escrow "
        + "WHERE raid_serial=? AND protected_share=1 AND peak_damage_dealt>=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, raidSerial);
      ps.setLong(2, minDmg);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }
}
