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
import java.util.Optional;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l017.L017AtomicFinisherArbiter.FinisherClaim;
import org.jfzr.expansion.l017.L017RankSnapshotStore.SnapshotEntry;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossRewards;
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
        L017EffectiveContributionFilter_PR901.defaultFilter(), now);
  }

  public static ClaimResult claimReward(
      Database db,
      long instanceId,
      long characterId,
      RewardChannel channel,
      WorldBossCatalog catalog,
      L017EffectiveContributionFilter_PR901 filter,
      Instant now)
      throws SQLException {
    if (characterId <= 0L || channel == null) {
      return rejected(channel, "invalid_request", false);
    }
    if (catalog == null || !catalog.enabled()) {
      return rejected(channel, "catalog_unavailable", false);
    }
    Instant clock = now == null ? Instant.now() : now;
    L017EffectiveContributionFilter_PR901 effectiveFilter =
        filter == null ? L017EffectiveContributionFilter_PR901.defaultFilter() : filter;
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      ClaimResult result = claimInTxn(
          conn, instanceId, characterId, channel, catalog, effectiveFilter, clock);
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
      L017EffectiveContributionFilter_PR901 filter,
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
      L017RankSnapshotStore.freezeSnapshotTx(conn, instanceId, filter, now);
    }
    ResolvedGrant grant = resolveGrant(conn, inst, characterId, channel, catalog);
    if (grant.rejectReason() != null) {
      return rejected(channel, grant.rejectReason(), false);
    }
    if (!insertLedgerReceipt(conn, instanceId, characterId, channel, grant, now)) {
      return rejected(channel, "already_claimed", true);
    }
    WorldBossRewards.grantInventoryItems(conn, characterId, grant.items(), "L017");
    return new ClaimResult(
        true, false, channel, "claimed",
        grant.rank(), grant.guildRank(), grant.rewardPoints(), grant.items());
  }

  private static ResolvedGrant resolveGrant(
      Connection conn,
      WorldBossService.BossInstance inst,
      long characterId,
      RewardChannel channel,
      WorldBossCatalog catalog)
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
      return new ResolvedGrant(0, 0, 0, List.of(), "no_contribution");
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
    int points = WorldBossRewards.computePoints(snap.rank(), false);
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
    WorldBossRewards.addRewardItem(items, catalog, tier.finish());
    return new ResolvedGrant(0, 0, WorldBossRewards.FINISH_POINTS, List.copyOf(items), null);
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
    List<WorldBossCatalog.Item> out = new ArrayList<>();
    WorldBossRewards.addDamageTierItem(out, catalog, tier, playerDamage, maxHp);
    return List.copyOf(out);
  }

  private static List<WorldBossCatalog.Item> resolveRankSettlementItems(
      WorldBossCatalog catalog,
      WorldBossCatalog.Rewards tier,
      int rank,
      int guildRank,
      int totalParticipants) {
    List<WorldBossCatalog.Item> out = new ArrayList<>();
    WorldBossRewards.addRankingItems(out, catalog, tier, rank, guildRank);
    WorldBossRewards.addPercentileItems(out, catalog, tier, rank, totalParticipants);
    return List.copyOf(out);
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
      ps.setString(7, WorldBossRewards.encodeItems(grant.items()));
      ps.setLong(8, now.getEpochSecond());
      return ps.executeUpdate() == 1;
    }
  }

  private static ClaimResult rejected(
      RewardChannel channel, String reason, boolean alreadyClaimed) {
    return new ClaimResult(false, alreadyClaimed, channel, reason, 0, 0, 0, List.of());
  }
}
