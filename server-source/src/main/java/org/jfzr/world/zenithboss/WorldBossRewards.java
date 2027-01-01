/* 【模块职责】基于世界领主目录与伤害排名计算奖励条目并执行幂等领取写入。
 * 【上游入口与下游输出】由 WorldBossService 在 WriteTxn 内调用，输出 RewardClaimResult。
 * 【线程模型与不变量】主键 (instance_id, character_id) 保证单次发放，重复领取严格返回 alreadyClaimed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整奖励区间需对齐 WorldBossCatalog，禁止无贡献者领奖。
 */

package org.jfzr.world.zenithboss;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.dao.RewardInventory;

public final class WorldBossRewards {
  public static final int FINISH_POINTS = 500;
  private static final int DEFAULT_BASE_POINTS = 100;

  private WorldBossRewards() {}

  static WorldBossService.RewardClaimResult claimTx(Connection conn, long instanceId,
      long characterId, WorldBossCatalog catalog, Instant now)
      throws SQLException, RewardInventory.Full {
    if (catalog == null || !catalog.enabled()) {
      return empty("catalog_unavailable", false);
    }
    Optional<WorldBossService.BossInstance> opt = WorldBossService.findById(conn, instanceId);
    if (opt.isEmpty()) {
      return empty("not_found", false);
    }
    WorldBossService.BossInstance inst = opt.get();
    if (catalog.tiers().get(inst.bossLevel()) == null) {
      return empty("catalog_unavailable", false);
    }
    if ("ACTIVE".equals(inst.status()) && now.getEpochSecond() >= inst.windowEndEpoch()) {
      WorldBossService.expireInstanceTx(conn, instanceId, now.getEpochSecond());
    } else if (!inst.claimable()) {
      return empty("not_finished", false);
    }
    if (isSuperseded(conn, inst, now)) {
      return empty("window_superseded", false);
    }
    if (WorldBossService.hasClaimed(conn, instanceId, characterId)) {
      return empty("already_claimed", true);
    }
    int rank = contributionRank(conn, instanceId, characterId);
    if (rank == 0) {
      return empty("no_contribution", false);
    }
    return persistClaimAndGrant(conn, inst, characterId, catalog, rank, now);
  }

  private static WorldBossService.RewardClaimResult persistClaimAndGrant(
      Connection conn,
      WorldBossService.BossInstance inst,
      long characterId,
      WorldBossCatalog catalog,
      int rank,
      Instant now)
      throws SQLException, RewardInventory.Full {
    long instanceId = inst.instanceId();
    boolean isFinisher = inst.finishCharacterId() == characterId;
    int finishBonus = isFinisher ? FINISH_POINTS : 0;
    int totalPoints = computePoints(rank, isFinisher);
    long dealt = WorldBossService.playerDamage(conn, instanceId, characterId);
    long totalContributors = contributorCount(conn, instanceId);
    long guildId = WorldBossService.playerGuildId(conn, instanceId, characterId);
    int guildRank = guildId > 0L ? guildContributionRank(conn, instanceId, guildId) : 0;
    List<WorldBossCatalog.Item> items = resolveItems(
        catalog, inst.bossLevel(), rank, guildRank, isFinisher, dealt, inst.maxHp(), totalContributors);
    if (items.isEmpty()) {
      return empty("catalog_unavailable", false);
    }
    if (!insertClaim(
            conn, instanceId, characterId, rank, finishBonus, totalPoints, items, now)) {
      if (WorldBossService.hasClaimed(conn, instanceId, characterId)) {
        return empty("already_claimed", true);
      }
      throw new SQLException("World boss reward receipt was not written");
    }
    grantInventoryItems(conn, characterId, items, "World boss");
    return new WorldBossService.RewardClaimResult(
        true, false, "claimed", rank, finishBonus, totalPoints, items);
  }

  public static int computePoints(int rank, boolean isFinisher) {
    if (rank <= 0) {
      return 0;
    }
    long rankBonus = Math.max(50L, 400L - (rank - 1L) * 50L);
    int finishBonus = isFinisher ? FINISH_POINTS : 0;
    return (int) (DEFAULT_BASE_POINTS + rankBonus + finishBonus);
  }

  static int contributionRank(Connection conn, long instanceId, long characterId)
      throws SQLException {
    if (characterId <= 0L) {
      return 0;
    }
    // Preserve the displayed damage, first-update, then character-ID ordering for all positive contributors.
    String sql = "SELECT 1 + (SELECT count(*) FROM wb_damage_log better"
        + " WHERE better.instance_id=mine.instance_id AND ("
        + "better.total_damage>mine.total_damage OR (better.total_damage=mine.total_damage"
        + " AND (better.updated_at<mine.updated_at OR (better.updated_at=mine.updated_at"
        + " AND better.character_id<mine.character_id)))))"
        + " FROM wb_damage_log mine WHERE mine.instance_id=? AND mine.character_id=?"
        + " AND mine.total_damage>0";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, instanceId);
      query.setLong(2, characterId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }
        long rank = rows.getLong(1);
        return rank > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) rank;
      }
    }
  }

  static boolean isSuperseded(
      Connection conn, WorldBossService.BossInstance inst, Instant now) throws SQLException {
    if (inst == null || now == null || !WorldBossService.hasSchema(conn)) {
      return false;
    }
    String sql =
        "SELECT 1 FROM wb_instances"
            + " WHERE instance_id <> ? AND window_start > ?"
            + " AND (window_start <= ? OR status IN ('KILLED', 'EXPIRED'))"
            + " LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inst.instanceId());
      ps.setLong(2, inst.windowStartEpoch());
      ps.setLong(3, now.getEpochSecond());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  static int guildContributionRank(Connection conn, long instanceId, long guildId)
      throws SQLException {
    if (guildId <= 0L || !WorldBossService.hasSchema(conn)) {
      return 0;
    }
    String sql =
        "WITH agg AS ("
            + " SELECT guild_id, SUM(total_damage) AS guild_damage,"
            + " MAX(updated_at) AS last_updated_at FROM wb_damage_log"
            + " WHERE instance_id=? AND guild_id > 0 AND total_damage > 0 GROUP BY guild_id"
            + ") SELECT 1 + (SELECT count(*) FROM agg better WHERE"
            + " better.guild_damage > mine.guild_damage OR ("
            + " better.guild_damage = mine.guild_damage AND ("
            + " better.last_updated_at < mine.last_updated_at OR ("
            + " better.last_updated_at = mine.last_updated_at"
            + " AND better.guild_id < mine.guild_id))))"
            + " FROM agg mine WHERE mine.guild_id=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, instanceId);
      query.setLong(2, guildId);
      try (ResultSet rows = query.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }
        long rank = rows.getLong(1);
        return rank > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) rank;
      }
    }
  }

  static long guildContributorCount(Connection conn, long instanceId) throws SQLException {
    if (!WorldBossService.hasSchema(conn)) {
      return 0L;
    }
    String sql =
        "SELECT count(DISTINCT guild_id) FROM wb_damage_log"
            + " WHERE instance_id=? AND guild_id > 0 AND total_damage > 0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long contributorCount(Connection conn, long instanceId) throws SQLException {
    String sql = "SELECT count(*) FROM wb_damage_log WHERE instance_id=? AND total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean insertClaim(Connection conn, long instanceId, long characterId, int rank,
      int finishBonus, int totalPoints, List<WorldBossCatalog.Item> items, Instant now)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO wb_reward_claims"
        + "(instance_id,character_id,rank_pos,finish_bonus,reward_points,reward_items,claimed_at)"
        + " VALUES(?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      ps.setInt(3, rank);
      ps.setInt(4, finishBonus);
      ps.setInt(5, totalPoints);
      ps.setString(6, encodeItems(items));
      ps.setLong(7, now.getEpochSecond());
      return ps.executeUpdate() > 0;
    }
  }

  private static WorldBossService.RewardClaimResult empty(String reason, boolean already) {
    return new WorldBossService.RewardClaimResult(false, already, reason, 0, 0, 0, List.of());
  }

  public static List<WorldBossCatalog.Item> resolveItems(
      WorldBossCatalog catalog,
      int bossLevel,
      int rank,
      int guildRank,
      boolean isFinisher,
      long playerDamage,
      long maxHp,
      long totalContributors) {
    List<WorldBossCatalog.Item> out = new ArrayList<>();
    WorldBossCatalog.Rewards tier = catalog == null ? null : catalog.tiers().get(bossLevel);
    if (tier != null) {
      addTierItems(
          out, catalog, tier, rank, guildRank, isFinisher, playerDamage, maxHp, totalContributors);
    }
    return List.copyOf(out);
  }

  private static void addTierItems(
      List<WorldBossCatalog.Item> out,
      WorldBossCatalog catalog,
      WorldBossCatalog.Rewards tier,
      int rank,
      int guildRank,
      boolean isFinisher,
      long playerDamage,
      long maxHp,
      long totalContributors) {
    if (isFinisher && tier.finish() != null) {
      addRewardItem(out, catalog, tier.finish());
    }
    addRankingItems(out, catalog, tier, rank, guildRank);
    addDamageTierItem(out, catalog, tier, playerDamage, maxHp);
    addPercentileItems(out, catalog, tier, rank, totalContributors);
  }

  public static void addRankingItems(List<WorldBossCatalog.Item> out, WorldBossCatalog catalog,
      WorldBossCatalog.Rewards tier, int rank, int guildRank) {
    for (WorldBossCatalog.RankBand band : tier.rank()) {
      if (rank >= band.range().first() && rank <= band.range().last()) {
        addRewardItem(out, catalog, band.reward());
      }
    }
    if (guildRank >= 1) {
      String guildReward = tier.guild().get(guildRank);
      if (guildReward != null) {
        addRewardItem(out, catalog, guildReward);
      }
    }
  }

  public static void addPercentileItems(List<WorldBossCatalog.Item> out, WorldBossCatalog catalog,
      WorldBossCatalog.Rewards tier, int rank, long totalContributors) {
    if (rank >= 1 && totalContributors > 0L) {
      int percentile = (int) Math.min(100L, ((rank - 1L) * 100L) / totalContributors + 1L);
      for (WorldBossCatalog.RankBand band : tier.percentile()) {
        if (percentile >= band.range().first() && percentile <= band.range().last()) {
          addRewardItem(out, catalog, band.reward());
        }
      }
    }
  }

  public static void addDamageTierItem(
      List<WorldBossCatalog.Item> out,
      WorldBossCatalog catalog,
      WorldBossCatalog.Rewards tier,
      long playerDamage,
      long maxHp) {
    if (maxHp <= 0L || tier.damage().isEmpty()) {
      return;
    }
    int damagePercent = playerDamage >= maxHp
        ? 100
        : (int) Math.min(100L, (long) (((double) playerDamage * 100.0) / maxHp));
    String matched = null;
    int bestThreshold = -1;
    for (Map.Entry<Integer, String> entry : tier.damage().entrySet()) {
      int threshold = entry.getKey();
      if (damagePercent >= threshold && threshold > bestThreshold) {
        bestThreshold = threshold;
        matched = entry.getValue();
      }
    }
    if (matched != null) {
      addRewardItem(out, catalog, matched);
    }
  }

  public static void addRewardItem(
      List<WorldBossCatalog.Item> out, WorldBossCatalog catalog, String rewardId) {
    if (rewardId == null) return;
    WorldBossCatalog.Item item = catalog.items().get(rewardId);
    if (item != null) {
      out.add(item);
    }
  }

  public static void grantInventoryItems(
      Connection conn, long characterId, List<WorldBossCatalog.Item> items, String failureContext)
      throws SQLException, RewardInventory.Full {
    for (WorldBossCatalog.Item item : items) {
      if (item.id() == null || item.id().isBlank() || item.quantity() <= 0) {
        continue;
      }
      try {
        RewardInventory.give(conn, characterId, item.id(), item.quantity());
      } catch (RewardInventory.Full | SQLException | RuntimeException failure) {
        throw failure;
      } catch (Exception failure) {
        throw new SQLException(failureContext + " reward inventory grant failed", failure);
      }
    }
  }

  public static String encodeItems(List<WorldBossCatalog.Item> items) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < items.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(items.get(i).id()).append(':').append(items.get(i).quantity());
    }
    return sb.toString();
  }
}
