/* 【模块职责】提供 L017 世界 Boss 排行快照、有效贡献过滤、未领场次定位与 0x9ED3 奖励态只读查询辅助，严格空库零建表。
 * 【上游入口与下游输出】仅由 L017WorldBossProtocolRouter 调用；只读查询 l017_wb_rank_snapshots、wb_damage_log、l017_wb_reward_ledger 与 game_guild。
 * 【线程模型与不变量】无状态纯只读查询；终态优先读冻结快照、活跃或未冻结态平滑回退有效贡献过滤，绝不触发 CREATE TABLE 或写入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】勿在读路径建表或写库；改动后运行 L017ProtocolRoutingTest 校验空库安全与快照一致性。
 */

package org.jfzr.expansion.l017;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017EffectiveContributionFilter.EffectiveContributor;
import org.jfzr.expansion.l017.L017EffectiveContributionFilter.EffectiveGuildRank;
import org.jfzr.expansion.l017.L017EffectiveContributionFilter.EffectiveSnapshot;
import org.jfzr.expansion.l017.L017IdempotentRewardLedger.RewardChannel;
import org.jfzr.expansion.l017.L017RankSnapshotStore.SnapshotEntry;
import org.jfzr.expansion.l017.L017RankSnapshotStore.SnapshotMeta;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.GuildRankEntry;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.GuildRankPage;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.IndividualRankEntry;
import org.jfzr.expansion.l017.L017WorldBossRankCodec.IndividualRankPage;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;

final class L017WorldBossRankStore {
  private static final int DEFAULT_BASE_POINTS = 100;
  private static final String SELECT_INST =
      "SELECT instance_id,boss_index,boss_level,stage_id,npc_id,max_hp,current_hp,status,"
          + "window_start,window_end,finish_character_id,finish_player_name,finish_guild_id,"
          + "finish_class_type,killed_at FROM wb_instances ";

  private record GuildMeta(String name, int level) {
    static final GuildMeta EMPTY = new GuildMeta("", 0);
  }

  private L017WorldBossRankStore() {}

  static Optional<WorldBossService.BossInstance> findLatestReadOnly(Database db, Instant now)
      throws SQLException {
    try (Connection conn = db.open()) {
      return WorldBossService.latestInstance(conn, now);
    }
  }

  static Optional<WorldBossService.BossInstance> findTargetInstanceForClaimReadOnly(
      Database db, long characterId, RewardChannel channel, Instant now) throws SQLException {
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> unclaimed =
          findLatestUnclaimedTerminalReadOnly(conn, characterId, channel, now);
      if (unclaimed.isPresent()) {
        return unclaimed;
      }
      return WorldBossService.latestInstance(conn, now);
    }
  }

  static Optional<WorldBossService.BossInstance> findLatestUnclaimedTerminalReadOnly(
      Connection conn, long characterId, RewardChannel channel, Instant now) throws SQLException {
    if (characterId <= 0L
        || channel == null
        || !L017Schema.tableExists(conn, "wb_instances")
        || !L017Schema.tableExists(conn, "wb_damage_log")) {
      return Optional.empty();
    }
    boolean hasLedger = L017Schema.tableExists(conn, L017Schema.TABLE_REWARD_LEDGER);
    String sql = buildUnclaimedTerminalSql(hasLedger);
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, now.getEpochSecond());
      ps.setLong(2, characterId);
      if (hasLedger) {
        ps.setLong(3, characterId);
        ps.setString(4, channel.name());
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(mapInstance(rs)) : Optional.empty();
      }
    }
  }

  static boolean hasOverdueActiveReadOnly(Database db, long epochSec) throws SQLException {
    try (Connection conn = db.open()) {
      if (!L017Schema.tableExists(conn, "wb_instances")) {
        return false;
      }
      String sql = "SELECT 1 FROM wb_instances WHERE status='ACTIVE' AND window_end<=? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, epochSec);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next();
        }
      }
    }
  }

  static boolean isSupersededReadOnly(
      Database db, WorldBossService.BossInstance inst, Instant now) throws SQLException {
    try (Connection conn = db.open()) {
      return isSupersededReadOnly(conn, inst, now);
    }
  }

  static boolean isSupersededReadOnly(
      Connection conn, WorldBossService.BossInstance inst, Instant now) throws SQLException {
    if (inst == null || !L017Schema.tableExists(conn, "wb_instances")) {
      return false;
    }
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

  static L017EffectiveContributionFilter_PR901 buildAntiLeechFilter(
      WorldBossService.BossInstance inst, L017AntiLeechEligibilityGate gate) {
    L017AntiLeechEligibilityGate activeGate =
        gate == null ? L017AntiLeechEligibilityGate.DEFAULT : gate;
    long maxHp = inst.maxHp();
    long finishCharId = inst.finishCharacterId();
    long minDamage = activeGate.requiredDamage(maxHp);
    return L017EffectiveContributionFilter_PR901.of(
        minDamage,
        1L,
        candidate -> activeGate.evaluate(
            maxHp, candidate.totalDamage(), candidate.hitCount(),
            finishCharId == candidate.characterId()).eligible(),
        guild -> true);
  }

  static L017AntiLeechEligibilityGate.EligibilityDecision evaluateCharacterReadOnly(
      Database db, long instanceId, long characterId, L017AntiLeechEligibilityGate gate)
      throws SQLException {
    try (Connection conn = db.open()) {
      return L017EffectiveContributionFilter.evaluateCharacter(conn, instanceId, characterId, gate);
    }
  }

  static IndividualRankPage queryIndividualPageReadOnly(
      Database db, WorldBossService.BossInstance inst, int requestedPage, int pageSize, Instant now)
      throws SQLException {
    try (Connection conn = db.open()) {
      if (inst.claimableAt(now)) {
        Optional<SnapshotMeta> meta = L017RankSnapshotStore.snapshotSummary(conn, inst.instanceId());
        if (meta.isPresent()) {
          return queryFrozenIndividualPage(conn, inst.instanceId(), meta.get(), requestedPage, pageSize);
        }
      }
      Optional<EffectiveSnapshot> live =
          L017EffectiveContributionFilter.snapshot(conn, inst.instanceId(), L017AntiLeechEligibilityGate.DEFAULT);
      return live.map(snap -> sliceIndividualPage(snap.contributors(), requestedPage, pageSize))
          .orElseGet(() -> emptyIndividualPage(WorldBossQueries.RESULT_OK));
    }
  }

  static GuildRankPage queryGuildPageReadOnly(
      Database db, WorldBossService.BossInstance inst, int requestedPage, int pageSize, Instant now)
      throws SQLException {
    try (Connection conn = db.open()) {
      if (inst.claimableAt(now)) {
        Optional<SnapshotMeta> meta = L017RankSnapshotStore.snapshotSummary(conn, inst.instanceId());
        if (meta.isPresent()) {
          return queryFrozenGuildPage(conn, inst.instanceId(), meta.get(), requestedPage, pageSize);
        }
      }
      Optional<EffectiveSnapshot> live =
          L017EffectiveContributionFilter.snapshot(conn, inst.instanceId(), L017AntiLeechEligibilityGate.DEFAULT);
      if (live.isEmpty()) {
        return emptyGuildPage(WorldBossQueries.RESULT_OK);
      }
      return sliceGuildPage(conn, live.get().guilds(), requestedPage, pageSize);
    }
  }

  static IndividualRankPage queryIndividualMyRankReadOnly(
      Database db, WorldBossService.BossInstance inst, long characterId, int pageSize, Instant now)
      throws SQLException {
    try (Connection conn = db.open()) {
      if (inst.claimableAt(now)) {
        Optional<SnapshotMeta> meta = L017RankSnapshotStore.snapshotSummary(conn, inst.instanceId());
        if (meta.isPresent()) {
          return queryFrozenMyRankPage(conn, inst.instanceId(), meta.get(), characterId, pageSize);
        }
      }
      Optional<EffectiveSnapshot> live =
          L017EffectiveContributionFilter.snapshot(conn, inst.instanceId(), L017AntiLeechEligibilityGate.DEFAULT);
      if (live.isEmpty()) {
        return emptyIndividualPage(WorldBossQueries.RESULT_OK);
      }
      return sliceMyRankPage(live.get(), characterId, pageSize);
    }
  }

  static Packet buildRewardStatusPacket(Database db, long characterId, Instant now)
      throws SQLException {
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt =
          findLatestUnclaimedTerminalReadOnly(conn, characterId, RewardChannel.RANK_SETTLEMENT, now);
      if (opt.isEmpty()) {
        opt = WorldBossService.latestInstance(conn, now);
      }
      if (opt.isEmpty()) {
        return Phase8EconomyCodec.worldBossRewardEmpty();
      }
      WorldBossService.BossInstance inst = opt.get();
      int rank = resolveEffectiveRankReadOnly(conn, inst, characterId, now);
      boolean claimed = L017IdempotentRewardLedger.hasClaimed(
          conn, inst.instanceId(), characterId, RewardChannel.RANK_SETTLEMENT);
      boolean superseded = isSupersededReadOnly(conn, inst, now);
      boolean receivable = inst.claimableAt(now) && !superseded && rank > 0 && !claimed;
      int points = computeRankPoints(rank);
      long hpEncoded = encodeBossHpU32(inst.currentHp(), inst.maxHp());
      return encodeRewardPacket(
          WorldBossQueries.RESULT_OK, hpEncoded, inst.bossLevel(), points, receivable, claimed);
    }
  }

  static Packet encodeRewardPacket(
      int result, long bossHpEncoded, int bossLevel, int points, boolean receivable, boolean claimed) {
    return new Packet(
        L017WorldBossProtocolRouter.S2C_GET_REWARD,
        new PacketWriter()
            .u32(result)
            .u32(bossHpEncoded)
            .u32(bossLevel)
            .u32(points)
            .u8(receivable ? 1 : 0)
            .u8(claimed ? 1 : 0)
            .toByteArray());
  }

  static long encodeBossHpU32(long currentHp, long maxHp) {
    if (currentHp <= 0L || maxHp <= 0L) {
      return 0L;
    }
    if (currentHp >= maxHp) {
      return 10_000L;
    }
    long scaled = (long) (((double) currentHp * 10_000.0) / maxHp);
    return Math.max(1L, Math.min(9_999L, scaled));
  }

  private static int resolveEffectiveRankReadOnly(
      Connection conn, WorldBossService.BossInstance inst, long characterId, Instant now)
      throws SQLException {
    if (characterId <= 0L) {
      return 0;
    }
    if (inst.claimableAt(now) && L017RankSnapshotStore.isFrozen(conn, inst.instanceId())) {
      return L017RankSnapshotStore.individualRank(conn, inst.instanceId(), characterId)
          .map(SnapshotEntry::rank)
          .orElse(0);
    }
    return L017EffectiveContributionFilter.snapshot(
            conn, inst.instanceId(), L017AntiLeechEligibilityGate.DEFAULT)
        .map(snap -> snap.effectiveRankOf(characterId))
        .orElse(0);
  }

  private static IndividualRankPage queryFrozenIndividualPage(
      Connection conn, long instanceId, SnapshotMeta meta, int requestedPage, int pageSize)
      throws SQLException {
    int total = meta.totalIndividual();
    if (total <= 0) {
      return emptyIndividualPage(WorldBossQueries.RESULT_OK);
    }
    int pageCount = computePageCount(total, pageSize);
    int page = Math.min(requestedPage, pageCount);
    List<SnapshotEntry> rows =
        querySnapshotPage(conn, instanceId, L017RankSnapshotStore.SCOPE_INDIVIDUAL, page, pageSize);
    return new IndividualRankPage(
        WorldBossQueries.RESULT_OK, page, pageCount, total, toIndividualFromSnapshots(rows));
  }

  private static GuildRankPage queryFrozenGuildPage(
      Connection conn, long instanceId, SnapshotMeta meta, int requestedPage, int pageSize)
      throws SQLException {
    int total = meta.totalGuild();
    if (total <= 0) {
      return emptyGuildPage(WorldBossQueries.RESULT_OK);
    }
    int pageCount = computePageCount(total, pageSize);
    int page = Math.min(requestedPage, pageCount);
    List<SnapshotEntry> rows =
        querySnapshotPage(conn, instanceId, L017RankSnapshotStore.SCOPE_GUILD, page, pageSize);
    Map<Long, GuildMeta> metas = loadGuildMetasReadOnly(
        conn, rows.stream().map(SnapshotEntry::entityId).toList());
    List<GuildRankEntry> entries = rows.stream().map(r -> {
      GuildMeta gm = metas.getOrDefault(r.entityId(), GuildMeta.EMPTY);
      return new GuildRankEntry(
          r.rank(), r.entityId(), gm.name(), gm.level(), r.totalDamage(), r.memberCount());
    }).toList();
    return new GuildRankPage(WorldBossQueries.RESULT_OK, page, pageCount, total, entries);
  }

  private static IndividualRankPage queryFrozenMyRankPage(
      Connection conn, long instanceId, SnapshotMeta meta, long characterId, int pageSize)
      throws SQLException {
    int total = meta.totalIndividual();
    if (total <= 0) {
      return emptyIndividualPage(WorldBossQueries.RESULT_OK);
    }
    int pageCount = computePageCount(total, pageSize);
    Optional<SnapshotEntry> mine =
        L017RankSnapshotStore.individualRank(conn, instanceId, characterId);
    if (mine.isEmpty()) {
      return new IndividualRankPage(WorldBossQueries.RESULT_OK, 0L, pageCount, total, List.of());
    }
    int myPage = ((mine.get().rank() - 1) / pageSize) + 1;
    List<SnapshotEntry> rows =
        querySnapshotPage(conn, instanceId, L017RankSnapshotStore.SCOPE_INDIVIDUAL, myPage, pageSize);
    return new IndividualRankPage(
        WorldBossQueries.RESULT_OK, myPage, pageCount, total, toIndividualFromSnapshots(rows));
  }

  private static IndividualRankPage sliceIndividualPage(
      List<EffectiveContributor> all, int requestedPage, int pageSize) {
    int total = all.size();
    if (total == 0) {
      return emptyIndividualPage(WorldBossQueries.RESULT_OK);
    }
    int pageCount = computePageCount(total, pageSize);
    int page = Math.min(requestedPage, pageCount);
    int from = (page - 1) * pageSize;
    int to = Math.min(total, from + pageSize);
    List<IndividualRankEntry> entries = all.subList(from, to).stream()
        .map(r -> new IndividualRankEntry(
            r.rank(), r.characterId(), r.playerName(), r.classType(), r.totalDamage(), r.guildId()))
        .toList();
    return new IndividualRankPage(WorldBossQueries.RESULT_OK, page, pageCount, total, entries);
  }

  private static GuildRankPage sliceGuildPage(
      Connection conn, List<EffectiveGuildRank> all, int requestedPage, int pageSize)
      throws SQLException {
    int total = all.size();
    if (total == 0) {
      return emptyGuildPage(WorldBossQueries.RESULT_OK);
    }
    int pageCount = computePageCount(total, pageSize);
    int page = Math.min(requestedPage, pageCount);
    int from = (page - 1) * pageSize;
    List<EffectiveGuildRank> slice = all.subList(from, Math.min(total, from + pageSize));
    Map<Long, GuildMeta> metas = loadGuildMetasReadOnly(
        conn, slice.stream().map(EffectiveGuildRank::guildId).toList());
    List<GuildRankEntry> entries = slice.stream().map(r -> {
      GuildMeta gm = metas.getOrDefault(r.guildId(), GuildMeta.EMPTY);
      return new GuildRankEntry(
          r.rank(), r.guildId(), gm.name(), gm.level(), r.totalDamage(), r.effectiveMemberCount());
    }).toList();
    return new GuildRankPage(WorldBossQueries.RESULT_OK, page, pageCount, total, entries);
  }

  private static IndividualRankPage sliceMyRankPage(
      EffectiveSnapshot snap, long characterId, int pageSize) {
    int total = snap.contributors().size();
    if (total == 0) {
      return emptyIndividualPage(WorldBossQueries.RESULT_OK);
    }
    int myRank = snap.effectiveRankOf(characterId);
    if (myRank <= 0) {
      return new IndividualRankPage(
          WorldBossQueries.RESULT_OK, 0L, computePageCount(total, pageSize), total, List.of());
    }
    return sliceIndividualPage(snap.contributors(), ((myRank - 1) / pageSize) + 1, pageSize);
  }

  private static List<SnapshotEntry> querySnapshotPage(
      Connection conn, long instanceId, String scope, int page, int pageSize) throws SQLException {
    if (!L017Schema.tableExists(conn, L017Schema.TABLE_RANK_SNAPSHOTS)) {
      return List.of();
    }
    String sql =
        "SELECT instance_id, scope, rank_pos, entity_id, display_name, guild_id, class_type,"
            + " total_damage, member_count, total_participants, share_bps, frozen_at"
            + " FROM " + L017Schema.TABLE_RANK_SNAPSHOTS
            + " WHERE instance_id=? AND scope=? ORDER BY rank_pos ASC LIMIT ? OFFSET ?";
    List<SnapshotEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setString(2, scope);
      ps.setInt(3, pageSize);
      ps.setInt(4, Math.max(0, (page - 1) * pageSize));
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new SnapshotEntry(
              rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getLong(4),
              rs.getString(5), rs.getLong(6), rs.getInt(7), rs.getLong(8),
              rs.getInt(9), rs.getInt(10), rs.getInt(11), rs.getLong(12)));
        }
      }
    }
    return out;
  }

  private static List<IndividualRankEntry> toIndividualFromSnapshots(List<SnapshotEntry> rows) {
    return rows.stream()
        .map(r -> new IndividualRankEntry(
            r.rank(), r.entityId(), r.displayName(), r.classType(), r.totalDamage(), r.guildId()))
        .toList();
  }

  private static Map<Long, GuildMeta> loadGuildMetasReadOnly(
      Connection conn, List<Long> guildIds) throws SQLException {
    Map<Long, GuildMeta> metas = new HashMap<>();
    if (guildIds.isEmpty() || !L017Schema.tableExists(conn, "game_guild")) {
      return metas;
    }
    String sql = "SELECT COALESCE(guild_id, ''), COALESCE(level, 0) FROM game_guild WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (long guildId : guildIds) {
        ps.setLong(1, guildId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            metas.put(guildId, new GuildMeta(rs.getString(1), rs.getInt(2)));
          }
        }
      }
    }
    return metas;
  }

  private static String buildUnclaimedTerminalSql(boolean hasLedger) {
    String base =
        SELECT_INST
            + "i WHERE (i.status IN ('KILLED','EXPIRED')"
            + " OR (i.status='ACTIVE' AND i.window_end <= ?))"
            + " AND EXISTS (SELECT 1 FROM wb_damage_log d"
            + " WHERE d.instance_id=i.instance_id AND d.character_id=? AND d.total_damage > 0)";
    if (hasLedger) {
      base += " AND NOT EXISTS (SELECT 1 FROM " + L017Schema.TABLE_REWARD_LEDGER + " c"
          + " WHERE c.instance_id=i.instance_id AND c.character_id=? AND c.channel=?)";
    }
    return base + " ORDER BY i.instance_id DESC LIMIT 1";
  }

  private static WorldBossService.BossInstance mapInstance(ResultSet rs) throws SQLException {
    return new WorldBossService.BossInstance(
        rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getString(4), rs.getString(5),
        rs.getLong(6), rs.getLong(7), rs.getString(8), rs.getLong(9), rs.getLong(10),
        rs.getLong(11), rs.getString(12), rs.getLong(13), rs.getInt(14), rs.getLong(15));
  }

  private static int computePageCount(int total, int pageSize) {
    return Math.max(1, (total + pageSize - 1) / pageSize);
  }

  private static int computeRankPoints(int rank) {
    if (rank <= 0) {
      return 0;
    }
    long rankBonus = Math.max(50L, 400L - (rank - 1L) * 50L);
    return (int) (DEFAULT_BASE_POINTS + rankBonus);
  }

  private static IndividualRankPage emptyIndividualPage(int result) {
    return new IndividualRankPage(result, 0L, 0L, 0L, List.of());
  }

  private static GuildRankPage emptyGuildPage(int result) {
    return new GuildRankPage(result, 0L, 0L, 0L, List.of());
  }
}
