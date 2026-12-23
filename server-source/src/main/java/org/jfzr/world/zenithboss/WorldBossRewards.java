/* 【模块职责】基于世界领主目录与伤害排名计算奖励条目并执行幂等领取写入。
 * 【上游入口与下游输出】由 WorldBossService 在 WriteTxn 内调用，输出 RewardClaimResult。
 * 【线程模型与不变量】主键 (instance_id, character_id) 保证单次发放，重复领取严格返回 alreadyClaimed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整奖励区间需对齐 WorldBossCatalog，禁止无贡献者领奖。
 */

package org.jfzr.world.zenithboss;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

final class WorldBossRewards {
  private static final int DEFAULT_FINISH_POINTS = 500;
  private static final int DEFAULT_BASE_POINTS = 100;

  private WorldBossRewards() {}

  static WorldBossService.RewardClaimResult claimTx(Connection conn, long instanceId,
      long characterId, WorldBossCatalog catalog, Instant now) throws SQLException {
    Optional<WorldBossService.BossInstance> opt = WorldBossService.findById(conn, instanceId);
    if (opt.isEmpty()) {
      return empty("not_found", false);
    }
    WorldBossService.BossInstance inst = opt.get();
    if (!inst.claimable()) {
      return empty("not_finished", false);
    }
    if (WorldBossService.hasClaimed(conn, instanceId, characterId)) {
      return empty("already_claimed", true);
    }
    List<WorldBossService.DamageEntry> board = WorldBossService.leaderboard(conn, instanceId, 10000);
    WorldBossService.DamageEntry mine =
        board.stream().filter(e -> e.characterId() == characterId).findFirst().orElse(null);
    if (mine == null || mine.totalDamage() <= 0L) {
      return empty("no_contribution", false);
    }
    boolean isFinisher = inst.finishCharacterId() == characterId;
    int finishBonus = isFinisher ? DEFAULT_FINISH_POINTS : 0;
    int totalPoints = DEFAULT_BASE_POINTS + Math.max(50, 400 - (mine.rank() - 1) * 50) + finishBonus;
    List<WorldBossCatalog.Item> items =
        resolveItems(catalog, inst.bossLevel(), mine.rank(), isFinisher);
    if (!insertClaim(
            conn, instanceId, characterId, mine.rank(), finishBonus, totalPoints, items, now)) {
      return empty("already_claimed", true);
    }
    return new WorldBossService.RewardClaimResult(
        true, false, "claimed", mine.rank(), finishBonus, totalPoints, items);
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

  private static List<WorldBossCatalog.Item> resolveItems(
      WorldBossCatalog catalog, int bossLevel, int rank, boolean isFinisher) {
    List<WorldBossCatalog.Item> out = new ArrayList<>();
    if (catalog != null && catalog.tiers().containsKey(bossLevel)) {
      WorldBossCatalog.Rewards tier = catalog.tiers().get(bossLevel);
      if (isFinisher && tier.finish() != null && catalog.items().containsKey(tier.finish())) {
        out.add(catalog.items().get(tier.finish()));
      }
      for (WorldBossCatalog.RankBand band : tier.rank()) {
        if (rank >= band.range().first() && rank <= band.range().last()) {
          WorldBossCatalog.Item item = catalog.items().get(band.reward());
          if (item != null) {
            out.add(item);
          }
        }
      }
    }
    if (out.isEmpty()) {
      out.add(new WorldBossCatalog.Item(
          "WB_Reward_Token", Math.max(1, 10 - Math.min(rank, 9)) + (isFinisher ? 5 : 0)));
    }
    return List.copyOf(out);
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
}
