/* 【模块职责】维护世界领主排期实例、共享血量池、伤害贡献榜和幂等奖励领取的 SQLite 事务。
 * 【上游入口与下游输出】供 WorldBossQueries 与路由层调用；输出实例视图、排行、领取结果及回执数据。
 * 【线程模型与不变量】所有变更走 WriteTxn(BEGIN IMMEDIATE)；已击杀或过期拒绝记伤，重复领奖严格幂等。
 * 【安全修改指南（供人类与轻量 AI 阅读）】勿信客户端上报的击杀状态或奖励数额；查询空态时不得建表或写库。
 */

package org.jfzr.world.zenithboss;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.WriteTxn;

public final class WorldBossService {
  static final ZoneOffset SERVER_ZONE = ZoneOffset.ofHours(8);

  public record BossInstance(
      long instanceId,
      int bossIndex,
      int bossLevel,
      String stageId,
      String npcId,
      long maxHp,
      long currentHp,
      String status,
      long windowStartEpoch,
      long windowEndEpoch,
      long finishCharacterId,
      String finishPlayerName,
      long finishGuildId,
      int finishClassType,
      long killedAtEpoch) {
    public boolean activeAt(Instant now) {
      long sec = now.getEpochSecond();
      return "ACTIVE".equals(status) && sec >= windowStartEpoch && sec < windowEndEpoch;
    }

    public boolean claimable() {
      return "KILLED".equals(status) || "EXPIRED".equals(status);
    }

    public String effectiveStatus(Instant now) {
      if ("ACTIVE".equals(status)) {
        long sec = now.getEpochSecond();
        if (sec < windowStartEpoch) {
          return "SCHEDULED";
        }
        if (sec >= windowEndEpoch) {
          return "EXPIRED";
        }
      }
      return status;
    }

    public boolean claimableAt(Instant now) {
      String effective = effectiveStatus(now);
      return "KILLED".equals(effective) || "EXPIRED".equals(effective);
    }
  }

  public record DamageEntry(
      int rank,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long totalDamage,
      int hitCount,
      double sharePercent) {}

  public record GuildDamageEntry(
      int rank,
      long guildId,
      long totalDamage,
      int memberCount,
      double sharePercent) {
    public GuildDamageEntry(int rank, long guildId, long totalDamage, int memberCount) {
      this(rank, guildId, totalDamage, memberCount, 0.0);
    }
  }

  public record PageResult<T>(
      List<T> items,
      int pageIndex,
      int pageSize,
      int pageCount,
      long totalCount) {
    public PageResult {
      items = List.copyOf(items);
    }
  }
  public record DamageResult(
      boolean applied,
      String reason,
      long appliedDamage,
      long remainingHp,
      boolean killedNow,
      String status) {}

  public record RewardClaimResult(
      boolean claimed,
      boolean alreadyClaimed,
      String reason,
      int rank,
      int finishBonusPoints,
      int rewardPoints,
      List<WorldBossCatalog.Item> items) {}

  private WorldBossService() {}

  public static void ensureSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      tx.commit();
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS wb_instances ("
              + "instance_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "boss_index INTEGER NOT NULL, boss_level INTEGER NOT NULL,"
              + "stage_id TEXT NOT NULL, npc_id TEXT NOT NULL,"
              + "max_hp INTEGER NOT NULL CHECK(max_hp > 0),"
              + "current_hp INTEGER NOT NULL CHECK(current_hp >= 0),"
              + "status TEXT NOT NULL CHECK(status IN ('ACTIVE','KILLED','EXPIRED')),"
              + "window_start INTEGER NOT NULL, window_end INTEGER NOT NULL,"
              + "finish_character_id INTEGER NOT NULL DEFAULT 0,"
              + "finish_player_name TEXT NOT NULL DEFAULT '',"
              + "finish_guild_id INTEGER NOT NULL DEFAULT 0,"
              + "finish_class_type INTEGER NOT NULL DEFAULT 0,"
              + "killed_at INTEGER NOT NULL DEFAULT 0,"
              + "UNIQUE(boss_index, window_start))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS wb_damage_log ("
              + "instance_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
              + "player_name TEXT NOT NULL, guild_id INTEGER NOT NULL DEFAULT 0,"
              + "class_type INTEGER NOT NULL DEFAULT 0,"
              + "total_damage INTEGER NOT NULL DEFAULT 0 CHECK(total_damage >= 0),"
              + "hit_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL,"
              + "PRIMARY KEY(instance_id, character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS wb_reward_claims ("
              + "instance_id INTEGER NOT NULL, character_id INTEGER NOT NULL,"
              + "rank_pos INTEGER NOT NULL, finish_bonus INTEGER NOT NULL,"
              + "reward_points INTEGER NOT NULL, reward_items TEXT NOT NULL,"
              + "claimed_at INTEGER NOT NULL, PRIMARY KEY(instance_id, character_id))");
    }
  }

  static boolean hasSchema(Connection conn) throws SQLException {
    String sql = "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='wb_instances'";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 1;
    }
  }

  public static long computeScaledDamage(
      WorldBossCatalog catalog, long rawDamage, boolean isElemental) {
    return WorldBossDamageStore.computeScaledDamage(catalog, rawDamage, isElemental);
  }

  public static DamageResult recordScaledDamage(
      Connection conn,
      WorldBossCatalog catalog,
      long instanceId,
      String charId,
      String guildId,
      long rawDamage,
      boolean isElemental,
      Instant now)
      throws SQLException {
    return WorldBossDamageStore.recordScaledDamage(conn, catalog, instanceId, charId, guildId, rawDamage, isElemental, now);
  }

  public static DamageResult recordScaledDamage(
      Database db,
      WorldBossCatalog catalog,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      boolean isElemental,
      Instant now)
      throws SQLException {
    long scaledDamage = computeScaledDamage(catalog, rawDamage, isElemental);
    if (db == null || characterId <= 0L || scaledDamage <= 0L) {
      return new DamageResult(false, "invalid_damage", 0L, 0L, false, "REJECTED");
    }
    return recordDamage(
        db, instanceId, characterId, playerName, guildId, classType, scaledDamage,
        now == null ? Instant.now() : now);
  }

  public static Optional<BossInstance> ensureWindowAt(
      Database db, WorldBossCatalog catalog, Instant now) throws SQLException {
    if (db == null || catalog == null || !catalog.enabled()) {
      return Optional.empty();
    }
    Instant clock = now == null ? Instant.now() : now;
    Optional<WorldBossCatalog.Window> win = catalog.scheduledWindow(clock, SERVER_ZONE);
    if (win.isEmpty() || !win.get().contains(clock)) {
      expireOverdue(db, clock);
      return Optional.empty();
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      Optional<BossInstance> res = ensureWindowAt(conn, catalog, clock);
      tx.commit();
      return res;
    }
  }

  public static Optional<BossInstance> ensureWindowAt(
      Connection conn, WorldBossCatalog catalog, Instant now) throws SQLException {
    return WorldBossWindows.ensureWindowAt(conn, catalog, now);
  }

  public static Optional<BossInstance> spawnForWindow(
      Database db, WorldBossCatalog catalog, Instant now, int bossIndex, int bossLevel)
      throws SQLException {
    if (catalog == null || !catalog.enabled()) {
      return Optional.empty();
    }
    Optional<WorldBossCatalog.Window> win = catalog.scheduledWindow(now, SERVER_ZONE);
    if (win.isEmpty() || !win.get().contains(now)) {
      return Optional.empty();
    }
    WorldBossCatalog.Encounter enc = catalog.encounters().get(bossIndex);
    Long hp = catalog.health().get(bossLevel);
    if (enc == null || hp == null || hp <= 0L) {
      return Optional.empty();
    }
    WorldBossCatalog.Window w = win.get();
    return Optional.of(
        spawnInstance(
            db, bossIndex, bossLevel, enc.stage(), enc.npc(), hp, w.starts(), w.ends(), now));
  }

  public static BossInstance spawnInstance(
      Database db,
      int bossIndex,
      int bossLevel,
      String stageId,
      String npcId,
      long maxHp,
      Instant starts,
      Instant ends)
      throws SQLException {
    return spawnInstance(
        db, bossIndex, bossLevel, stageId, npcId, maxHp, starts, ends, Instant.now());
  }

  public static BossInstance spawnInstance(
      Database db,
      int bossIndex,
      int bossLevel,
      String stageId,
      String npcId,
      long maxHp,
      Instant starts,
      Instant ends,
      Instant now)
      throws SQLException {
    return WorldBossWindows.spawnInstance(db, bossIndex, bossLevel, stageId, npcId, maxHp, starts, ends, now);
  }

  public static int expireOverdue(Database db, Instant now) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      if (!hasSchema(conn)) {
        return 0;
      }
      int updated = expireOverdueTx(conn, now.getEpochSecond());
      tx.commit();
      return updated;
    }
  }

  static int expireOverdueTx(Connection conn, long epochSec) throws SQLException {
    return WorldBossWindows.expireOverdueTx(conn, epochSec);
  }

  static boolean expireInstanceTx(Connection conn, long instanceId, long epochSec)
      throws SQLException {
    return WorldBossWindows.expireInstanceTx(conn, instanceId, epochSec);
  }

  public static Optional<BossInstance> findById(Connection conn, long instanceId)
      throws SQLException {
    return WorldBossWindows.findById(conn, instanceId);
  }

  public static Optional<BossInstance> latestInstance(Connection conn) throws SQLException {
    return latestInstance(conn, Instant.now());
  }

  public static Optional<BossInstance> latestInstance(Connection conn, Instant now)
      throws SQLException {
    return WorldBossWindows.latestInstance(conn, now);
  }

  public static Optional<BossInstance> latestUnclaimedRewardInstance(
      Connection conn, long characterId, Instant now) throws SQLException {
    return WorldBossWindows.latestUnclaimedRewardInstance(conn, characterId, now);
  }

  public static DamageResult recordDamage(
      Database db,
      long instanceId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      Instant now)
      throws SQLException {
    if (characterId <= 0L || rawDamage <= 0L) {
      return new DamageResult(false, "invalid_damage", 0L, 0L, false, "REJECTED");
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      DamageResult result = WorldBossDamageStore.applyDamageTx(
          conn, instanceId, characterId, playerName, guildId, classType, rawDamage, now);
      tx.commit();
      return result;
    }
  }

  public static List<DamageEntry> leaderboard(Database db, long instanceId, int limit)
      throws SQLException {
    try (Connection conn = db.open()) {
      return leaderboard(conn, instanceId, limit);
    }
  }

  static List<DamageEntry> leaderboard(Connection conn, long instanceId, int limit)
      throws SQLException {
    return WorldBossStandings.leaderboard(conn, instanceId, limit);
  }

  public static PageResult<DamageEntry> leaderboardPage(
      Database db, long instanceId, int pageIndex, int pageSize) throws SQLException {
    try (Connection conn = db.open()) {
      return leaderboardPage(conn, instanceId, pageIndex, pageSize);
    }
  }

  static PageResult<DamageEntry> leaderboardPage(
      Connection conn, long instanceId, int pageIndex, int pageSize) throws SQLException {
    return WorldBossStandings.leaderboardPage(conn, instanceId, pageIndex, pageSize);
  }

  public static PageResult<GuildDamageEntry> guildLeaderboardPage(
      Database db, long instanceId, int pageIndex, int pageSize) throws SQLException {
    try (Connection conn = db.open()) {
      return guildLeaderboardPage(conn, instanceId, pageIndex, pageSize);
    }
  }

  static PageResult<GuildDamageEntry> guildLeaderboardPage(
      Connection conn, long instanceId, int pageIndex, int pageSize) throws SQLException {
    return WorldBossStandings.guildLeaderboardPage(conn, instanceId, pageIndex, pageSize);
  }

  static long totalDamage(Connection conn, long instanceId) throws SQLException {
    return WorldBossStandings.totalDamage(conn, instanceId);
  }

  static long playerDamage(Connection conn, long instanceId, long characterId) throws SQLException {
    return WorldBossStandings.playerDamage(conn, instanceId, characterId);
  }

  static long playerGuildId(Connection conn, long instanceId, long characterId)
      throws SQLException {
    return WorldBossStandings.playerGuildId(conn, instanceId, characterId);
  }

  static boolean hasClaimed(Connection conn, long instanceId, long characterId) throws SQLException {
    return WorldBossStandings.hasClaimed(conn, instanceId, characterId);
  }

  public static RewardClaimResult claimReward(
      Database db, long instanceId, long characterId, WorldBossCatalog catalog, Instant now)
      throws SQLException {
    if (characterId <= 0L) {
      return new RewardClaimResult(false, false, "invalid_character", 0, 0, 0, List.of());
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      RewardClaimResult res = WorldBossRewards.claimTx(conn, instanceId, characterId, catalog, now);
      tx.commit();
      return res;
    } catch (RewardInventory.Full full) {
      return new RewardClaimResult(false, false, "inventory_full", 0, 0, 0, List.of());
    }
  }

  static boolean hasOverdueActive(Connection conn, long epochSec) throws SQLException {
    return WorldBossWindows.hasOverdueActive(conn, epochSec);
  }

  static long contributorCount(Connection conn, long instanceId) throws SQLException {
    return WorldBossStandings.contributorCount(conn, instanceId);
  }

  static long guildCount(Connection conn, long instanceId) throws SQLException {
    return WorldBossStandings.guildCount(conn, instanceId);
  }

  static List<GuildDamageEntry> guildLeaderboard(Connection conn, long instanceId, int limit)
      throws SQLException {
    return WorldBossStandings.guildLeaderboard(conn, instanceId, limit);
  }

  static GuildDamageEntry guildRankFor(Connection conn, long instanceId, long guildId)
      throws SQLException {
    return WorldBossStandings.guildRankFor(conn, instanceId, guildId);
  }

  static boolean hasSupersededUnclaimedContribution(
      Connection conn, long latestInstanceId, long characterId, Instant now) throws SQLException {
    return WorldBossWindows.hasSupersededUnclaimedContribution(conn, latestInstanceId, characterId, now);
  }
}
