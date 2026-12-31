/* 【模块职责】执行带反划水资格门控与有效参战分母清洗的世界领主原子领奖事务，100% 保留原版目录档位表。
 * 【上游入口与下游输出】由领奖接线层或测试调用；在 WriteTxn 内联动 L017EffectiveContributionFilter 与 RewardInventory。
 * 【线程模型与不变量】未达标角色严禁写 wb_reward_claims 或发奖，满包整体回滚；重复领奖严格幂等返回 already_claimed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止篡改 WorldBossCatalog 档位定义；修改后运行 L017AntiLeechingTest 校验。
 */

package org.jfzr.expansion.l017;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017GatedRewardClaimService {
  private static final int DEFAULT_FINISH_POINTS = 500;
  private static final int DEFAULT_BASE_POINTS = 100;

  private L017GatedRewardClaimService() {}

  public static WorldBossService.RewardClaimResult claimReward(
      Database db, long instanceId, long characterId, WorldBossCatalog catalog, Instant now)
      throws SQLException {
    return claimReward(
        db, instanceId, characterId, catalog, now, L017AntiLeechEligibilityGate.DEFAULT);
  }

  public static WorldBossService.RewardClaimResult claimReward(
      Database db,
      long instanceId,
      long characterId,
      WorldBossCatalog catalog,
      Instant now,
      L017AntiLeechEligibilityGate gate)
      throws SQLException {
    if (characterId <= 0L) {
      return empty("invalid_character", false);
    }
    Instant clock = now == null ? Instant.now() : now;
    L017AntiLeechEligibilityGate activeGate =
        gate == null ? L017AntiLeechEligibilityGate.DEFAULT : gate;
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      WorldBossService.RewardClaimResult res =
          claimTx(conn, instanceId, characterId, catalog, clock, activeGate);
      tx.commit();
      return res;
    } catch (RewardInventory.Full full) {
      return empty("inventory_full", false);
    }
  }

  public static WorldBossService.RewardClaimResult claimTx(
      Connection conn,
      long instanceId,
      long characterId,
      WorldBossCatalog catalog,
      Instant now,
      L017AntiLeechEligibilityGate gate)
      throws SQLException, RewardInventory.Full {
    Optional<WorldBossService.BossInstance> opt = WorldBossService.findById(conn, instanceId);
    if (opt.isEmpty()) {
      return empty("not_found", false);
    }
    WorldBossService.BossInstance inst = opt.get();
    WorldBossService.RewardClaimResult precheck = verifyWindowAndClaimState(conn, inst, characterId, now);
    if (precheck != null) {
      return precheck;
    }
    var decision = L017EffectiveContributionFilter.evaluateCharacter(conn, instanceId, characterId, gate);
    if (!decision.eligible()) {
      return empty(decision.reason(), false);
    }
    var snapshotOpt = L017EffectiveContributionFilter.snapshot(conn, instanceId, gate);
    if (snapshotOpt.isEmpty()) {
      return empty(L017AntiLeechEligibilityGate.REASON_NO_CONTRIBUTION, false);
    }
    return grantEffectiveRewardTx(conn, inst, snapshotOpt.get(), characterId, catalog, now);
  }

  private static WorldBossService.RewardClaimResult verifyWindowAndClaimState(
      Connection conn, WorldBossService.BossInstance inst, long characterId, Instant now)
      throws SQLException {
    if ("ACTIVE".equals(inst.status()) && now.getEpochSecond() >= inst.windowEndEpoch()) {
      expireInstanceTx(conn, inst.instanceId(), now.getEpochSecond());
    } else if (!inst.claimable()) {
      return empty("not_finished", false);
    }
    if (isSuperseded(conn, inst, now)) {
      return empty("window_superseded", false);
    }
    if (hasClaimed(conn, inst.instanceId(), characterId)) {
      return empty("already_claimed", true);
    }
    return null;
  }

  private static WorldBossService.RewardClaimResult grantEffectiveRewardTx(
      Connection conn,
      WorldBossService.BossInstance inst,
      L017EffectiveContributionFilter.EffectiveSnapshot snapshot,
      long characterId,
      WorldBossCatalog catalog,
      Instant now)
      throws SQLException, RewardInventory.Full {
    Optional<L017EffectiveContributionFilter.EffectiveContributor> contributorOpt =
        snapshot.findContributor(characterId);
    if (contributorOpt.isEmpty()) {
      return empty(L017AntiLeechEligibilityGate.REASON_INSUFFICIENT_CONTRIBUTION, false);
    }
    var contributor = contributorOpt.get();
    int rank = contributor.rank();
    boolean isFinisher = contributor.isFinisher();
    int finishBonus = isFinisher ? DEFAULT_FINISH_POINTS : 0;
    int totalPoints = computePoints(rank, isFinisher);
    int guildRank = snapshot.effectiveGuildRankOf(contributor.guildId());
    List<WorldBossCatalog.Item> items = resolveItems(
        catalog, inst.bossLevel(), rank, guildRank, isFinisher,
        contributor.totalDamage(), inst.maxHp(), snapshot.effectiveContributorCount());
    if (!insertClaim(conn, inst.instanceId(), characterId, rank, finishBonus, totalPoints, items, now)) {
      if (hasClaimed(conn, inst.instanceId(), characterId)) {
        return empty("already_claimed", true);
      }
      throw new SQLException("World boss reward receipt was not written");
    }
    grantInventoryItems(conn, characterId, items);
    return new WorldBossService.RewardClaimResult(
        true, false, "claimed", rank, finishBonus, totalPoints, items);
  }

  public static int computePoints(int rank, boolean isFinisher) {
    if (rank <= 0) {
      return 0;
    }
    long rankBonus = Math.max(50L, 400L - (rank - 1L) * 50L);
    int finishBonus = isFinisher ? DEFAULT_FINISH_POINTS : 0;
    return (int) (DEFAULT_BASE_POINTS + rankBonus + finishBonus);
  }

  public static List<WorldBossCatalog.Item> resolveItems(
      WorldBossCatalog catalog,
      int bossLevel,
      int rank,
      int guildRank,
      boolean isFinisher,
      long playerDamage,
      long maxHp,
      long effectiveContributors) {
    List<WorldBossCatalog.Item> out = new ArrayList<>();
    WorldBossCatalog.Rewards tier = catalog == null ? null : catalog.tiers().get(bossLevel);
    if (tier != null) {
      addTierItems(out, catalog, tier, rank, guildRank, isFinisher, playerDamage, maxHp, effectiveContributors);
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
      long effectiveContributors) {
    if (isFinisher && tier.finish() != null) {
      addRewardItem(out, catalog, tier.finish());
    }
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
    addDamageTierItem(out, catalog, tier, playerDamage, maxHp);
    addPercentileTierItems(out, catalog, tier, rank, effectiveContributors);
  }

  private static void addDamageTierItem(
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

  private static void addPercentileTierItems(
      List<WorldBossCatalog.Item> out,
      WorldBossCatalog catalog,
      WorldBossCatalog.Rewards tier,
      int rank,
      long effectiveContributors) {
    int percentile = L017EffectiveContributionFilter.computePercentile(rank, effectiveContributors);
    if (percentile <= 0) {
      return;
    }
    for (WorldBossCatalog.RankBand band : tier.percentile()) {
      if (percentile >= band.range().first() && percentile <= band.range().last()) {
        addRewardItem(out, catalog, band.reward());
      }
    }
  }

  private static void addRewardItem(
      List<WorldBossCatalog.Item> out, WorldBossCatalog catalog, String rewardId) {
    WorldBossCatalog.Item item = catalog.items().get(rewardId);
    if (item != null) {
      out.add(item);
    }
  }

  private static void expireInstanceTx(Connection conn, long instanceId, long epochSec)
      throws SQLException {
    String sql =
        "UPDATE wb_instances SET status='EXPIRED'"
            + " WHERE instance_id=? AND status='ACTIVE' AND window_end<=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, epochSec);
      ps.executeUpdate();
    }
  }

  private static boolean isSuperseded(
      Connection conn, WorldBossService.BossInstance inst, Instant now) throws SQLException {
    String sql =
        "SELECT 1 FROM wb_instances"
            + " WHERE instance_id <> ? AND window_start > ?"
            + " AND (window_start <= ? OR status IN ('KILLED', 'EXPIRED')) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, inst.instanceId());
      ps.setLong(2, inst.windowStartEpoch());
      ps.setLong(3, now.getEpochSecond());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean hasClaimed(Connection conn, long instanceId, long characterId)
      throws SQLException {
    String sql = "SELECT count(*) FROM wb_reward_claims WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) == 1;
      }
    }
  }

  private static boolean insertClaim(
      Connection conn,
      long instanceId,
      long characterId,
      int rank,
      int finishBonus,
      int totalPoints,
      List<WorldBossCatalog.Item> items,
      Instant now)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO wb_reward_claims"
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

  private static void grantInventoryItems(
      Connection conn, long characterId, List<WorldBossCatalog.Item> items)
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
        throw new SQLException("World boss reward inventory grant failed", failure);
      }
    }
  }

  private static String encodeItems(List<WorldBossCatalog.Item> items) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < items.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(items.get(i).id()).append(':').append(items.get(i).quantity());
    }
    return sb.toString();
  }

  private static WorldBossService.RewardClaimResult empty(String reason, boolean already) {
    return new WorldBossService.RewardClaimResult(false, already, reason, 0, 0, 0, List.of());
  }
}
