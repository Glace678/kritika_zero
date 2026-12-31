/* 【模块职责】在世界领主击杀或超时瞬间一次性冻结个人与公会排位快照并提供只读查询。
 * 【上游入口与下游输出】读取 wb_instances/wb_damage_log 并复用 L017EffectiveContributionFilter + L017AntiLeechEligibilityGate 写入 l017_wb_rank_snapshots。
 * 【线程模型与不变量】WriteTxn.withFiveSecondWait + meta 主键保证单次不可变冻结；空库只读查询零建表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】冻结后禁止覆盖快照行；修改后运行 L017ConcurrencyAndIdempotencyTest。
 */

package org.jfzr.expansion.l017;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.expansion.l017.L017EffectiveContributionFilter.EffectiveContributor;
import org.jfzr.expansion.l017.L017EffectiveContributionFilter.EffectiveGuildRank;
import org.jfzr.expansion.l017.L017EffectiveContributionFilter.EffectiveSnapshot;
import org.jfzr.feature.WriteTxn;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017RankSnapshotStore {
  public static final String SCOPE_INDIVIDUAL = "INDIVIDUAL";
  public static final String SCOPE_GUILD = "GUILD";

  public record SnapshotMeta(
      long instanceId,
      String settledStatus,
      int totalIndividual,
      int totalGuild,
      long totalEffectiveDamage,
      long frozenAtEpoch) {}

  public record SnapshotEntry(
      long instanceId,
      String scope,
      int rank,
      long entityId,
      String displayName,
      long guildId,
      int classType,
      long totalDamage,
      int memberCount,
      int totalParticipants,
      int shareBps,
      long frozenAtEpoch) {}

  public record FreezeResult(
      boolean frozenNow,
      boolean alreadyFrozen,
      String reason,
      Optional<SnapshotMeta> meta) {}

  private L017RankSnapshotStore() {}

  public static FreezeResult freezeSnapshot(Database db, long instanceId, Instant now)
      throws SQLException {
    return freezeSnapshot(db, instanceId, L017AntiLeechEligibilityGate.DEFAULT, now);
  }

  public static FreezeResult freezeSnapshot(
      Database db, long instanceId, L017AntiLeechEligibilityGate gate, Instant now)
      throws SQLException {
    Instant clock = now == null ? Instant.now() : now;
    L017AntiLeechEligibilityGate activeGate =
        gate == null ? L017AntiLeechEligibilityGate.DEFAULT : gate;
    try (Connection conn = db.open(); WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      FreezeResult result = freezeSnapshotTx(conn, instanceId, activeGate, clock);
      tx.commit();
      return result;
    }
  }

  static FreezeResult freezeSnapshotTx(
      Connection conn,
      long instanceId,
      L017AntiLeechEligibilityGate gate,
      Instant now)
      throws SQLException {
    Optional<WorldBossService.BossInstance> opt = WorldBossService.findById(conn, instanceId);
    if (opt.isEmpty()) {
      return new FreezeResult(false, false, "not_found", Optional.empty());
    }
    WorldBossService.BossInstance inst = opt.get();
    String settledStatus = resolveSettledStatus(conn, inst, now);
    if (settledStatus == null) {
      return new FreezeResult(false, false, "not_finished", Optional.empty());
    }
    L017Schema.ensureRankSnapshotTables(conn);
    long frozenAt = now.getEpochSecond();
    if (!insertSealMeta(conn, instanceId, settledStatus, frozenAt)) {
      return new FreezeResult(
          false, true, "already_frozen", snapshotSummary(conn, instanceId));
    }
    L017AntiLeechEligibilityGate activeGate =
        gate == null ? L017AntiLeechEligibilityGate.DEFAULT : gate;
    Optional<EffectiveSnapshot> cleanedOpt =
        L017EffectiveContributionFilter.snapshot(conn, instanceId, activeGate);
    List<EffectiveContributor> players =
        cleanedOpt.map(EffectiveSnapshot::contributors).orElse(List.of());
    List<EffectiveGuildRank> guilds =
        cleanedOpt.map(EffectiveSnapshot::guilds).orElse(List.of());
    long totalDamage = cleanedOpt.map(EffectiveSnapshot::effectiveTotalDamage).orElse(0L);
    insertIndividualSnapshots(conn, instanceId, players, totalDamage, frozenAt);
    long totalGuildDamage = sumGuildDamage(guilds);
    insertGuildSnapshots(conn, instanceId, guilds, totalGuildDamage, frozenAt);
    updateSealCounts(conn, instanceId, players.size(), guilds.size(), totalDamage);
    SnapshotMeta meta = new SnapshotMeta(
        instanceId, settledStatus, players.size(), guilds.size(), totalDamage, frozenAt);
    return new FreezeResult(true, false, "frozen", Optional.of(meta));
  }

  public static boolean isFrozen(Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open()) {
      return isFrozen(conn, instanceId);
    }
  }

  public static boolean isFrozen(Connection conn, long instanceId) throws SQLException {
    return snapshotSummary(conn, instanceId).isPresent();
  }

  public static Optional<SnapshotMeta> snapshotSummary(Connection conn, long instanceId)
      throws SQLException {
    if (instanceId <= 0L
        || !L017Schema.tableExists(conn, L017Schema.TABLE_RANK_SNAPSHOT_META)) {
      return Optional.empty();
    }
    String sql =
        "SELECT instance_id, settled_status, total_individual, total_guild,"
            + " total_effective_damage, frozen_at FROM " + L017Schema.TABLE_RANK_SNAPSHOT_META
            + " WHERE instance_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        return Optional.of(new SnapshotMeta(
            rs.getLong(1), rs.getString(2), rs.getInt(3),
            rs.getInt(4), rs.getLong(5), rs.getLong(6)));
      }
    }
  }

  public static Optional<SnapshotEntry> individualRank(
      Database db, long instanceId, long characterId) throws SQLException {
    try (Connection conn = db.open()) {
      return findEntry(conn, instanceId, SCOPE_INDIVIDUAL, characterId);
    }
  }

  public static Optional<SnapshotEntry> individualRank(
      Connection conn, long instanceId, long characterId) throws SQLException {
    return findEntry(conn, instanceId, SCOPE_INDIVIDUAL, characterId);
  }

  public static Optional<SnapshotEntry> guildRank(
      Database db, long instanceId, long guildId) throws SQLException {
    try (Connection conn = db.open()) {
      return findEntry(conn, instanceId, SCOPE_GUILD, guildId);
    }
  }

  public static Optional<SnapshotEntry> guildRank(
      Connection conn, long instanceId, long guildId) throws SQLException {
    return findEntry(conn, instanceId, SCOPE_GUILD, guildId);
  }

  public static List<SnapshotEntry> individualLeaderboard(
      Database db, long instanceId, int limit) throws SQLException {
    try (Connection conn = db.open()) {
      return listScope(conn, instanceId, SCOPE_INDIVIDUAL, limit);
    }
  }

  public static List<SnapshotEntry> guildLeaderboard(
      Database db, long instanceId, int limit) throws SQLException {
    try (Connection conn = db.open()) {
      return listScope(conn, instanceId, SCOPE_GUILD, limit);
    }
  }

  private static String resolveSettledStatus(
      Connection conn, WorldBossService.BossInstance inst, Instant now) throws SQLException {
    if ("KILLED".equals(inst.status()) || "EXPIRED".equals(inst.status())) {
      return inst.status();
    }
    if ("ACTIVE".equals(inst.status()) && now.getEpochSecond() >= inst.windowEndEpoch()) {
      String sql =
          "UPDATE wb_instances SET status='EXPIRED'"
              + " WHERE instance_id=? AND status='ACTIVE' AND window_end<=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, inst.instanceId());
        ps.setLong(2, now.getEpochSecond());
        ps.executeUpdate();
      }
      return "EXPIRED";
    }
    return null;
  }

  private static boolean insertSealMeta(
      Connection conn, long instanceId, String status, long frozenAt) throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO " + L017Schema.TABLE_RANK_SNAPSHOT_META
            + "(instance_id, settled_status, total_individual, total_guild,"
            + " total_effective_damage, frozen_at) VALUES(?,?,0,0,0,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setString(2, status);
      ps.setLong(3, frozenAt);
      return ps.executeUpdate() == 1;
    }
  }

  private static void updateSealCounts(
      Connection conn, long instanceId, int indivCount, int guildCount, long totalDamage)
      throws SQLException {
    String sql =
        "UPDATE " + L017Schema.TABLE_RANK_SNAPSHOT_META
            + " SET total_individual=?, total_guild=?, total_effective_damage=?"
            + " WHERE instance_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, indivCount);
      ps.setInt(2, guildCount);
      ps.setLong(3, totalDamage);
      ps.setLong(4, instanceId);
      ps.executeUpdate();
    }
  }

  private static void insertIndividualSnapshots(
      Connection conn,
      long instanceId,
      List<EffectiveContributor> players,
      long totalDamage,
      long frozenAt)
      throws SQLException {
    String sql =
        "INSERT INTO " + L017Schema.TABLE_RANK_SNAPSHOTS
            + "(instance_id, scope, rank_pos, entity_id, display_name, guild_id, class_type,"
            + " total_damage, member_count, total_participants, share_bps, frozen_at)"
            + " VALUES(?,?,?,?,?,?,?,?,1,?,?,?)";
    int total = players.size();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (EffectiveContributor p : players) {
        ps.setLong(1, instanceId);
        ps.setString(2, SCOPE_INDIVIDUAL);
        ps.setInt(3, p.rank());
        ps.setLong(4, p.characterId());
        ps.setString(5, p.playerName() == null ? "" : p.playerName());
        ps.setLong(6, p.guildId());
        ps.setInt(7, p.classType());
        ps.setLong(8, p.totalDamage());
        ps.setInt(9, total);
        ps.setInt(10, computeShareBps(p.totalDamage(), totalDamage));
        ps.setLong(11, frozenAt);
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static void insertGuildSnapshots(
      Connection conn,
      long instanceId,
      List<EffectiveGuildRank> guilds,
      long totalGuildDamage,
      long frozenAt)
      throws SQLException {
    String sql =
        "INSERT INTO " + L017Schema.TABLE_RANK_SNAPSHOTS
            + "(instance_id, scope, rank_pos, entity_id, display_name, guild_id, class_type,"
            + " total_damage, member_count, total_participants, share_bps, frozen_at)"
            + " VALUES(?,?,?,?,'',?,0,?,?,?,?,?)";
    int total = guilds.size();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (EffectiveGuildRank g : guilds) {
        ps.setLong(1, instanceId);
        ps.setString(2, SCOPE_GUILD);
        ps.setInt(3, g.rank());
        ps.setLong(4, g.guildId());
        ps.setLong(5, g.guildId());
        ps.setLong(6, g.totalDamage());
        ps.setInt(7, g.effectiveMemberCount());
        ps.setInt(8, total);
        ps.setInt(9, computeShareBps(g.totalDamage(), totalGuildDamage));
        ps.setLong(10, frozenAt);
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static Optional<SnapshotEntry> findEntry(
      Connection conn, long instanceId, String scope, long entityId) throws SQLException {
    if (instanceId <= 0L
        || entityId <= 0L
        || !L017Schema.tableExists(conn, L017Schema.TABLE_RANK_SNAPSHOTS)) {
      return Optional.empty();
    }
    String sql =
        "SELECT instance_id, scope, rank_pos, entity_id, display_name, guild_id, class_type,"
            + " total_damage, member_count, total_participants, share_bps, frozen_at"
            + " FROM " + L017Schema.TABLE_RANK_SNAPSHOTS
            + " WHERE instance_id=? AND scope=? AND entity_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setString(2, scope);
      ps.setLong(3, entityId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Optional.of(mapEntry(rs)) : Optional.empty();
      }
    }
  }

  private static List<SnapshotEntry> listScope(
      Connection conn, long instanceId, String scope, int limit) throws SQLException {
    if (instanceId <= 0L
        || limit <= 0
        || !L017Schema.tableExists(conn, L017Schema.TABLE_RANK_SNAPSHOTS)) {
      return List.of();
    }
    String sql =
        "SELECT instance_id, scope, rank_pos, entity_id, display_name, guild_id, class_type,"
            + " total_damage, member_count, total_participants, share_bps, frozen_at"
            + " FROM " + L017Schema.TABLE_RANK_SNAPSHOTS
            + " WHERE instance_id=? AND scope=? ORDER BY rank_pos ASC LIMIT ?";
    List<SnapshotEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setString(2, scope);
      ps.setInt(3, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(mapEntry(rs));
        }
      }
    }
    return List.copyOf(out);
  }

  private static SnapshotEntry mapEntry(ResultSet rs) throws SQLException {
    return new SnapshotEntry(
        rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getLong(4),
        rs.getString(5), rs.getLong(6), rs.getInt(7), rs.getLong(8),
        rs.getInt(9), rs.getInt(10), rs.getInt(11), rs.getLong(12));
  }

  private static long sumGuildDamage(List<EffectiveGuildRank> guilds) {
    long total = 0L;
    for (EffectiveGuildRank g : guilds) {
      total += g.totalDamage();
    }
    return total;
  }

  private static int computeShareBps(long part, long total) {
    if (part <= 0L || total <= 0L) {
      return 0;
    }
    return (int) Math.min(10_000L, (part * 10_000L) / total);
  }
}
