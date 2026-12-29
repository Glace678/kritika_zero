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
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jfzr.util.InventoryTabIndex;

final class WorldBossRewards {
  private static final int DEFAULT_FINISH_POINTS = 500;
  private static final int DEFAULT_BASE_POINTS = 100;
  private static final int INVENTORY_TAB = InventoryTabIndex.of("CONSUME_TAB");

  private WorldBossRewards() {}

  static WorldBossService.RewardClaimResult claimTx(Connection conn, long instanceId,
      long characterId, WorldBossCatalog catalog, Instant now) throws SQLException {
    Optional<WorldBossService.BossInstance> opt = WorldBossService.findById(conn, instanceId);
    if (opt.isEmpty()) {
      return empty("not_found", false);
    }
    WorldBossService.BossInstance inst = opt.get();
    if ("ACTIVE".equals(inst.status()) && now.getEpochSecond() >= inst.windowEndEpoch()) {
      WorldBossService.expireInstanceTx(conn, instanceId, now.getEpochSecond());
    } else if (!inst.claimable()) {
      return empty("not_finished", false);
    }
    if (WorldBossService.hasClaimed(conn, instanceId, characterId)) {
      return empty("already_claimed", true);
    }
    int rank = contributionRank(conn, instanceId, characterId);
    if (rank == 0) {
      return empty("no_contribution", false);
    }
    boolean isFinisher = inst.finishCharacterId() == characterId;
    int finishBonus = isFinisher ? DEFAULT_FINISH_POINTS : 0;
    int totalPoints = computePoints(rank, isFinisher);
    long dealt = WorldBossService.playerDamage(conn, instanceId, characterId);
    long totalContributors = contributorCount(conn, instanceId);
    List<WorldBossCatalog.Item> items = resolveItems(
        catalog, inst.bossLevel(), rank, isFinisher, dealt, inst.maxHp(), totalContributors);
    if (!insertClaim(
            conn, instanceId, characterId, rank, finishBonus, totalPoints, items, now)) {
      if (WorldBossService.hasClaimed(conn, instanceId, characterId)) {
        return empty("already_claimed", true);
      }
      throw new SQLException("World boss reward receipt was not written");
    }
    grantInventoryItems(conn, characterId, items);
    return new WorldBossService.RewardClaimResult(
        true, false, "claimed", rank, finishBonus, totalPoints, items);
  }

  static int computePoints(int rank, boolean isFinisher) {
    if (rank <= 0) {
      return 0;
    }
    long rankBonus = Math.max(50L, 400L - (rank - 1L) * 50L);
    int finishBonus = isFinisher ? DEFAULT_FINISH_POINTS : 0;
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

  private static List<WorldBossCatalog.Item> resolveItems(
      WorldBossCatalog catalog,
      int bossLevel,
      int rank,
      boolean isFinisher,
      long playerDamage,
      long maxHp,
      long totalContributors) {
    List<WorldBossCatalog.Item> out = new ArrayList<>();
    WorldBossCatalog.Rewards tier = catalog == null ? null : catalog.tiers().get(bossLevel);
    if (tier != null) {
      addTierItems(out, catalog, tier, rank, isFinisher, playerDamage, maxHp, totalContributors);
    }
    if (out.isEmpty()) {
      out.add(new WorldBossCatalog.Item(
          "WB_Reward_Token", Math.max(1, 10 - Math.min(rank, 9)) + (isFinisher ? 5 : 0)));
    }
    return List.copyOf(out);
  }

  private static void addTierItems(
      List<WorldBossCatalog.Item> out,
      WorldBossCatalog catalog,
      WorldBossCatalog.Rewards tier,
      int rank,
      boolean isFinisher,
      long playerDamage,
      long maxHp,
      long totalContributors) {
    if (isFinisher && tier.finish() != null) {
      addRewardItem(out, catalog, tier.finish());
    }
    for (WorldBossCatalog.RankBand band : tier.rank()) {
      if (rank >= band.range().first() && rank <= band.range().last()) {
        addRewardItem(out, catalog, band.reward());
      }
    }
    addDamageTierItem(out, catalog, tier, playerDamage, maxHp);
    if (rank >= 1 && totalContributors > 0L) {
      int percentile = (int) Math.min(100L, ((rank - 1L) * 100L) / totalContributors + 1L);
      for (WorldBossCatalog.RankBand band : tier.percentile()) {
        if (percentile >= band.range().first() && percentile <= band.range().last()) {
          addRewardItem(out, catalog, band.reward());
        }
      }
    }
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

  private static void addRewardItem(
      List<WorldBossCatalog.Item> out, WorldBossCatalog catalog, String rewardId) {
    WorldBossCatalog.Item item = catalog.items().get(rewardId);
    if (item != null) {
      out.add(item);
    }
  }

  private static void grantInventoryItems(
      Connection conn, long characterId, List<WorldBossCatalog.Item> items) throws SQLException {
    Set<String> cols = inventoryColumns(conn);
    if (cols.isEmpty()
        || !cols.contains("character_id")
        || !cols.contains("item_id")
        || !cols.contains("stack_count")) {
      return;
    }
    boolean full =
        cols.contains("slot_key")
            && cols.contains("slot_index")
            && cols.contains("item_serial")
            && cols.contains("tab");
    for (WorldBossCatalog.Item item : items) {
      if (item.id() == null || item.id().isBlank() || item.quantity() <= 0) {
        continue;
      }
      grantInventoryItem(conn, characterId, item.id(), item.quantity(), full);
    }
  }

  private static void grantInventoryItem(
      Connection conn, long characterId, String itemId, int count, boolean full)
      throws SQLException {
    if (!full) {
      String sql = "INSERT INTO character_inventory(character_id,item_id,stack_count) VALUES(?,?,?)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setString(2, itemId);
        ps.setInt(3, count);
        ps.executeUpdate();
      }
      return;
    }
    String stackSql =
        "UPDATE character_inventory SET stack_count=stack_count+? "
            + "WHERE rowid=(SELECT rowid FROM character_inventory "
            + "WHERE character_id=? AND item_id=? AND tab=? AND equipped=0 "
            + "ORDER BY slot_index ASC LIMIT 1)";
    try (PreparedStatement ps = conn.prepareStatement(stackSql)) {
      ps.setInt(1, count);
      ps.setLong(2, characterId);
      ps.setString(3, itemId);
      ps.setInt(4, INVENTORY_TAB);
      if (ps.executeUpdate() > 0) {
        return;
      }
    }
    int nextSlot = (int) scalarLong(
        conn,
        "SELECT coalesce(max(slot_index),-1)+1 FROM character_inventory WHERE character_id=? AND tab=?",
        characterId,
        INVENTORY_TAB);
    long serial = Math.max(
        1L, scalarLong(conn, "SELECT coalesce(max(item_serial),0)+1 FROM character_inventory"));
    int slotKey = 0x5362 + (INVENTORY_TAB * 64) + nextSlot;
    String insertSql =
        "INSERT INTO character_inventory"
            + "(character_id,slot_key,slot_index,item_serial,item_id,grade,stack_count,equipped,tab)"
            + " VALUES(?,?,?,?,?,?,?,0,?)";
    try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotKey);
      ps.setInt(3, nextSlot);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setString(6, "HIGH");
      ps.setInt(7, count);
      ps.setInt(8, INVENTORY_TAB);
      ps.executeUpdate();
    }
  }

  private static Set<String> inventoryColumns(Connection conn) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info('character_inventory')")) {
      while (rs.next()) {
        cols.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
    return cols;
  }

  private static long scalarLong(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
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
}
