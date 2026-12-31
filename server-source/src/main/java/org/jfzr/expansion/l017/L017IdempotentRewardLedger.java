/* 【模块职责】基于冻结排位快照与三通道幂等账本隔离发放世界领主伤害奖、排位奖与尾刀彩蛋。
 * 【上游入口与下游输出】供 0xB3CB/0xE45A 与尾刀结算调用；在 WriteTxn.withFiveSecondWait 内写回执并调 RewardInventory.give。
 * 【线程模型与不变量】主键 (instance_id, character_id, channel) 跨线程与跨重启严格防重；满包自动回滚不留脏回执。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁触碰 MailService；修改发奖逻辑后运行 L017ConcurrencyAndIdempotencyTest。
 */

package org.jfzr.expansion.l017;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l017.L017AtomicFinisherArbiter.FinisherClaim;
import org.jfzr.expansion.l017.L017RankSnapshotStore.SnapshotEntry;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017IdempotentRewardLedger {
  public enum RewardChannel {
    DAMAGE_TIER,
    RANK_SETTLEMENT,
    FINISHER_EASTER_EGG
  }

  public record ClaimResult(
      boolean claimed,
      boolean alreadyClaimed,
      RewardChannel channel,
      String reason,
      int rank,
      int guildRank,
      int rewardPoints,
      List<WorldBossCatalog.Item> items) {
    public ClaimResult {
      items = List.copyOf(items);
    }
  }

  private record ResolvedGrant(
      int rank,
      int guildRank,
      int rewardPoints,
      List<WorldBossCatalog.Item> items,
      String rejectReason) {}

  private static final int DEFAULT_BASE_POINTS = 100;
  static final int DEFAULT_FINISH_POINTS = 500;

  private L017IdempotentRewardLedger() {}

  public static ClaimResult claimReward(
      Database db,
      long instanceId,
      long characterId,
      RewardChannel channel,
      WorldBossCatalog catalog,
      Instant now)
      throws SQLException {
    return claimReward(
        db, instanceId, characterId, channel, catalog,
        L017AntiLeechEligibilityGate.DEFAULT, now);
  }

  public static ClaimResult claimReward(
      Database db,
      long instanceId,
      long characterId,
      RewardChannel channel,
      WorldBossCatalog catalog,
      L017AntiLeechEligibilityGate gate,
      Instant now)
      throws SQLException {
    if (characterId <= 0L || channel == null) {
      return rejected(channel, "invalid_request", false);
    }
    if (catalog == null || !catalog.enabled()) {
      return rejected(channel, "catalog_unavailable", false);
    }
    Instant clock = now == null ? Instant.now() : now;
    L017AntiLeechEligibilityGate activeGate =
        gate == null ? L017AntiLeechEligibilityGate.DEFAULT : gate;
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ClaimResult result = claimInTxn(
          conn, instanceId, characterId, channel, catalog, activeGate, clock);
      tx.commit();
      return result;
    } catch (RewardInventory.Full full) {
      return rejected(channel, "inventory_full", false);
    }
  }

  public static boolean hasClaimed(
      Database db, long instanceId, long characterId, RewardChannel channel) throws SQLException {
    try (Connection conn = db.open()) {
      return hasClaimed(conn, instanceId, characterId, channel);
    }
  }

  public static boolean hasClaimed(
      Connection conn, long instanceId, long characterId, RewardChannel channel)
      throws SQLException {
    if (instanceId <= 0L
        || characterId <= 0L
        || channel == null
        || !L017Schema.tableExists(conn, L017Schema.TABLE_REWARD_LEDGER)) {
      return false;
    }
    String sql =
        "SELECT 1 FROM " + L017Schema.TABLE_REWARD_LEDGER
            + " WHERE instance_id=? AND character_id=? AND channel=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      ps.setString(3, channel.name());
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static Set<RewardChannel> claimedChannels(
      Database db, long instanceId, long characterId) throws SQLException {
    try (Connection conn = db.open()) {
      if (instanceId <= 0L
          || characterId <= 0L
          || !L017Schema.tableExists(conn, L017Schema.TABLE_REWARD_LEDGER)) {
        return Set.of();
      }
      String sql =
          "SELECT channel FROM " + L017Schema.TABLE_REWARD_LEDGER
              + " WHERE instance_id=? AND character_id=?";
      EnumSet<RewardChannel> out = EnumSet.noneOf(RewardChannel.class);
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, instanceId);
        ps.setLong(2, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            out.add(RewardChannel.valueOf(rs.getString(1)));
          }
        }
      }
      return Set.copyOf(out);
    }
  }

  private static ClaimResult claimInTxn(
      Connection conn,
      long instanceId,
      long characterId,
      RewardChannel channel,
      WorldBossCatalog catalog,
      L017AntiLeechEligibilityGate gate,
      Instant now)
      throws SQLException, RewardInventory.Full {
    Optional<WorldBossService.BossInstance> opt = WorldBossService.findById(conn, instanceId);
    if (opt.isEmpty()) {
      return rejected(channel, "not_found", false);
    }
    WorldBossService.BossInstance inst = opt.get();
    if (!inst.claimableAt(now)) {
      return rejected(channel, "not_finished", false);
    }
    L017Schema.ensureRewardLedgerTable(conn);
    if (hasClaimed(conn, instanceId, characterId, channel)) {
      return rejected(channel, "already_claimed", true);
    }
    if (!L017RankSnapshotStore.isFrozen(conn, instanceId)) {
      L017RankSnapshotStore.freezeSnapshotTx(conn, instanceId, gate, now);
    }
    ResolvedGrant grant = resolveGrant(conn, inst, characterId, channel, catalog, gate);
    if (grant.rejectReason() != null) {
      return rejected(channel, grant.rejectReason(), false);
    }
    if (!insertLedgerReceipt(conn, instanceId, characterId, channel, grant, now)) {
      return rejected(channel, "already_claimed", true);
    }
    grantInventoryItems(conn, characterId, grant.items());
    return new ClaimResult(
        true, false, channel, "claimed",
        grant.rank(), grant.guildRank(), grant.rewardPoints(), grant.items());
  }

  private static ResolvedGrant resolveGrant(
      Connection conn,
      WorldBossService.BossInstance inst,
      long characterId,
      RewardChannel channel,
      WorldBossCatalog catalog,
      L017AntiLeechEligibilityGate gate)
      throws SQLException {
    WorldBossCatalog.Rewards tier = catalog.tiers().get(inst.bossLevel());
    if (tier == null) {
      return new ResolvedGrant(0, 0, 0, List.of(), "tier_not_found");
    }
    if (channel == RewardChannel.FINISHER_EASTER_EGG) {
      return resolveFinisherGrant(conn, inst.instanceId(), characterId, catalog, tier);
    }
    Optional<SnapshotEntry> playerSnap =
        L017RankSnapshotStore.individualRank(conn, inst.instanceId(), characterId);
    if (playerSnap.isEmpty()) {
      var decision = L017EffectiveContributionFilter.evaluateCharacter(
          conn, inst.instanceId(), characterId, gate);
      String reason = decision.eligible()
          ? L017AntiLeechEligibilityGate.REASON_NO_CONTRIBUTION
          : decision.reason();
      return new ResolvedGrant(0, 0, 0, List.of(), reason);
    }
    SnapshotEntry snap = playerSnap.get();
    if (channel == RewardChannel.DAMAGE_TIER) {
      List<WorldBossCatalog.Item> items =
          resolveDamageTierItems(catalog, tier, snap.totalDamage(), inst.maxHp());
      return new ResolvedGrant(snap.rank(), 0, 0, items, null);
    }
    int guildRank = resolveFrozenGuildRank(conn, inst.instanceId(), snap.guildId());
    List<WorldBossCatalog.Item> items =
        resolveRankSettlementItems(catalog, tier, snap.rank(), guildRank, snap.totalParticipants());
    int points = computeRankPoints(snap.rank());
    return new ResolvedGrant(snap.rank(), guildRank, points, items, null);
  }

  private static ResolvedGrant resolveFinisherGrant(
      Connection conn,
      long instanceId,
      long characterId,
      WorldBossCatalog catalog,
      WorldBossCatalog.Rewards tier)
      throws SQLException {
    Optional<FinisherClaim> claim = L017AtomicFinisherArbiter.findFinisher(conn, instanceId);
    if (claim.isEmpty() || claim.get().characterId() != characterId) {
      return new ResolvedGrant(0, 0, 0, List.of(), "not_finisher");
    }
    List<WorldBossCatalog.Item> items = new ArrayList<>();
    addRewardItem(items, catalog, tier.finish());
    return new ResolvedGrant(0, 0, DEFAULT_FINISH_POINTS, List.copyOf(items), null);
  }

  private static int resolveFrozenGuildRank(
      Connection conn, long instanceId, long guildId) throws SQLException {
    if (guildId <= 0L) {
      return 0;
    }
    Optional<SnapshotEntry> guildSnap =
        L017RankSnapshotStore.guildRank(conn, instanceId, guildId);
    return guildSnap.map(SnapshotEntry::rank).orElse(0);
  }

  private static List<WorldBossCatalog.Item> resolveDamageTierItems(
      WorldBossCatalog catalog,
      WorldBossCatalog.Rewards tier,
      long playerDamage,
      long maxHp) {
    if (maxHp <= 0L || tier.damage().isEmpty()) {
      return List.of();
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
    List<WorldBossCatalog.Item> out = new ArrayList<>();
    addRewardItem(out, catalog, matched);
    return List.copyOf(out);
  }

  static List<WorldBossCatalog.Item> resolveCombinedItems(
      WorldBossCatalog catalog,
      int bossLevel,
      int rank,
      int guildRank,
      boolean isFinisher,
      long playerDamage,
      long maxHp,
      long totalParticipants) {
    WorldBossCatalog.Rewards tier = catalog == null ? null : catalog.tiers().get(bossLevel);
    if (tier == null) {
      return List.of();
    }
    List<WorldBossCatalog.Item> out = new ArrayList<>();
    if (isFinisher) {
      addRewardItem(out, catalog, tier.finish());
    }
    out.addAll(resolveRankSettlementItems(catalog, tier, rank, guildRank, totalParticipants));
    out.addAll(resolveDamageTierItems(catalog, tier, playerDamage, maxHp));
    return List.copyOf(out);
  }

  private static List<WorldBossCatalog.Item> resolveRankSettlementItems(
      WorldBossCatalog catalog,
      WorldBossCatalog.Rewards tier,
      int rank,
      int guildRank,
      long totalParticipants) {
    List<WorldBossCatalog.Item> out = new ArrayList<>();
    for (WorldBossCatalog.RankBand band : tier.rank()) {
      if (rank >= band.range().first() && rank <= band.range().last()) {
        addRewardItem(out, catalog, band.reward());
      }
    }
    if (guildRank >= 1) {
      addRewardItem(out, catalog, tier.guild().get(guildRank));
    }
    int percentile = L017EffectiveContributionFilter.computePercentile(rank, totalParticipants);
    if (percentile > 0) {
      for (WorldBossCatalog.RankBand band : tier.percentile()) {
        if (percentile >= band.range().first() && percentile <= band.range().last()) {
          addRewardItem(out, catalog, band.reward());
        }
      }
    }
    return List.copyOf(out);
  }

  private static void addRewardItem(
      List<WorldBossCatalog.Item> out, WorldBossCatalog catalog, String rewardId) {
    if (rewardId == null) {
      return;
    }
    WorldBossCatalog.Item item = catalog.items().get(rewardId);
    if (item != null) {
      out.add(item);
    }
  }

  static int computeRankPoints(int rank) {
    if (rank <= 0) {
      return 0;
    }
    long rankBonus = Math.max(50L, 400L - (rank - 1L) * 50L);
    return (int) (DEFAULT_BASE_POINTS + rankBonus);
  }

  private static boolean insertLedgerReceipt(
      Connection conn,
      long instanceId,
      long characterId,
      RewardChannel channel,
      ResolvedGrant grant,
      Instant now)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO " + L017Schema.TABLE_REWARD_LEDGER
            + "(instance_id, character_id, channel, rank_pos, guild_rank_pos,"
            + " reward_points, reward_items, claimed_at) VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      ps.setString(3, channel.name());
      ps.setInt(4, grant.rank());
      ps.setInt(5, grant.guildRank());
      ps.setInt(6, grant.rewardPoints());
      ps.setString(7, encodeItems(grant.items()));
      ps.setLong(8, now.getEpochSecond());
      return ps.executeUpdate() == 1;
    }
  }

  static void grantInventoryItems(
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
        throw new SQLException("L017 reward inventory grant failed", failure);
      }
    }
  }

  static String encodeItems(List<WorldBossCatalog.Item> items) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < items.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(items.get(i).id()).append(':').append(items.get(i).quantity());
    }
    return sb.toString();
  }

  private static ClaimResult rejected(
      RewardChannel channel, String reason, boolean alreadyClaimed) {
    return new ClaimResult(false, alreadyClaimed, channel, reason, 0, 0, 0, List.of());
  }
}
