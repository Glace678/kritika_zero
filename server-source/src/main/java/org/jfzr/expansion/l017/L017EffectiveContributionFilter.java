/* 【模块职责】只读读取 wb_damage_log 并按反划水门槛过滤，产出纯净有效参战榜单、有效总人数与公会有效排位快照。
 * 【上游入口与下游输出】由 L017GatedRewardClaimService 与排位查询调用；只读 SQLite，输出不可变 EffectiveSnapshot。
 * 【线程模型与不变量】无状态纯只读查询；空库零建表零写入，严格保持伤害降序/先达优先/角色ID升序并剔除划水记录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】勿在读路径建表或写库；修改过滤或分母口径后运行 L017AntiLeechingTest 回归。
 */

package org.jfzr.expansion.l017;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L017EffectiveContributionFilter {
  public record RawContributionRow(
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long totalDamage,
      int hitCount,
      long updatedAt) {}

  public record EffectiveContributor(
      int rank,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long totalDamage,
      int hitCount,
      double sharePercent,
      int percentile,
      boolean isFinisher) {}

  public record EffectiveGuildRank(
      int rank,
      long guildId,
      long totalDamage,
      int effectiveMemberCount,
      long lastUpdatedAt) {}

  public record EffectiveSnapshot(
      long instanceId,
      long maxHp,
      long finishCharacterId,
      long requiredDamage,
      int minValidHits,
      long rawContributorCount,
      long effectiveContributorCount,
      long filteredOutCount,
      long effectiveTotalDamage,
      List<EffectiveContributor> contributors,
      List<EffectiveGuildRank> guilds) {
    public EffectiveSnapshot {
      contributors = List.copyOf(contributors);
      guilds = List.copyOf(guilds);
    }

    public Optional<EffectiveContributor> findContributor(long characterId) {
      for (EffectiveContributor entry : contributors) {
        if (entry.characterId() == characterId) {
          return Optional.of(entry);
        }
      }
      return Optional.empty();
    }

    public int effectiveRankOf(long characterId) {
      return findContributor(characterId).map(EffectiveContributor::rank).orElse(0);
    }

    public int effectivePercentileOf(long characterId) {
      return findContributor(characterId).map(EffectiveContributor::percentile).orElse(0);
    }

    public int effectiveGuildRankOf(long guildId) {
      if (guildId <= 0L) {
        return 0;
      }
      for (EffectiveGuildRank guild : guilds) {
        if (guild.guildId() == guildId) {
          return guild.rank();
        }
      }
      return 0;
    }
  }

  private L017EffectiveContributionFilter() {}

  public static Optional<EffectiveSnapshot> snapshot(Database db, long instanceId)
      throws SQLException {
    return snapshot(db, instanceId, L017AntiLeechEligibilityGate.DEFAULT);
  }

  public static Optional<EffectiveSnapshot> snapshot(
      Database db, long instanceId, L017AntiLeechEligibilityGate gate) throws SQLException {
    try (Connection conn = db.open()) {
      return snapshot(conn, instanceId, gate);
    }
  }

  public static Optional<EffectiveSnapshot> snapshot(
      Connection conn, long instanceId, L017AntiLeechEligibilityGate gate) throws SQLException {
    L017AntiLeechEligibilityGate activeGate =
        gate == null ? L017AntiLeechEligibilityGate.DEFAULT : gate;
    Optional<WorldBossService.BossInstance> opt = WorldBossService.findById(conn, instanceId);
    if (opt.isEmpty() || !hasDamageLogTable(conn)) {
      return Optional.empty();
    }
    WorldBossService.BossInstance inst = opt.get();
    List<RawContributionRow> rawRows = readPositiveDamageRows(conn, instanceId);
    List<RawContributionRow> eligibleRows = new ArrayList<>();
    long effectiveDamageSum = 0L;
    for (RawContributionRow row : rawRows) {
      boolean isFinisher = inst.finishCharacterId() == row.characterId();
      var decision = activeGate.evaluate(
          inst.maxHp(), row.totalDamage(), row.hitCount(), isFinisher);
      if (decision.eligible()) {
        eligibleRows.add(row);
        effectiveDamageSum += row.totalDamage();
      }
    }
    List<EffectiveContributor> contributors =
        buildEffectiveContributors(eligibleRows, inst.finishCharacterId(), effectiveDamageSum);
    List<EffectiveGuildRank> guilds = buildEffectiveGuilds(eligibleRows);
    long rawCount = rawRows.size();
    long effCount = contributors.size();
    return Optional.of(new EffectiveSnapshot(
        instanceId,
        inst.maxHp(),
        inst.finishCharacterId(),
        activeGate.requiredDamage(inst.maxHp()),
        activeGate.minValidHits(),
        rawCount,
        effCount,
        rawCount - effCount,
        effectiveDamageSum,
        contributors,
        guilds));
  }

  public static L017AntiLeechEligibilityGate.EligibilityDecision evaluateCharacter(
      Connection conn, long instanceId, long characterId, L017AntiLeechEligibilityGate gate)
      throws SQLException {
    L017AntiLeechEligibilityGate activeGate =
        gate == null ? L017AntiLeechEligibilityGate.DEFAULT : gate;
    Optional<WorldBossService.BossInstance> opt = WorldBossService.findById(conn, instanceId);
    if (opt.isEmpty() || characterId <= 0L || !hasDamageLogTable(conn)) {
      return activeGate.evaluate(0L, 0L, 0, false);
    }
    WorldBossService.BossInstance inst = opt.get();
    Optional<RawContributionRow> row = readCharacterRow(conn, instanceId, characterId);
    if (row.isEmpty()) {
      return activeGate.evaluate(inst.maxHp(), 0L, 0, false);
    }
    RawContributionRow r = row.get();
    boolean isFinisher = inst.finishCharacterId() == characterId;
    return activeGate.evaluate(inst.maxHp(), r.totalDamage(), r.hitCount(), isFinisher);
  }

  public static int computePercentile(int rank, long effectiveContributorCount) {
    if (rank <= 0 || effectiveContributorCount <= 0L) {
      return 0;
    }
    long raw = ((rank - 1L) * 100L) / effectiveContributorCount + 1L;
    return (int) Math.min(100L, raw);
  }

  private static List<EffectiveContributor> buildEffectiveContributors(
      List<RawContributionRow> eligibleRows, long finishCharacterId, long effectiveDamageSum) {
    int count = eligibleRows.size();
    List<EffectiveContributor> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      RawContributionRow row = eligibleRows.get(i);
      int rank = i + 1;
      double share = effectiveDamageSum > 0L
          ? (row.totalDamage() * 100.0) / effectiveDamageSum
          : 0.0;
      int percentile = computePercentile(rank, count);
      out.add(new EffectiveContributor(
          rank,
          row.characterId(),
          row.playerName(),
          row.guildId(),
          row.classType(),
          row.totalDamage(),
          row.hitCount(),
          share,
          percentile,
          finishCharacterId == row.characterId()));
    }
    return out;
  }

  private static List<EffectiveGuildRank> buildEffectiveGuilds(
      List<RawContributionRow> eligibleRows) {
    Map<Long, long[]> agg = new HashMap<>();
    for (RawContributionRow row : eligibleRows) {
      if (row.guildId() <= 0L) {
        continue;
      }
      long[] acc = agg.computeIfAbsent(row.guildId(), k -> new long[] {0L, 0L, Long.MIN_VALUE});
      acc[0] += row.totalDamage();
      acc[1] += 1L;
      acc[2] = Math.max(acc[2], row.updatedAt());
    }
    List<Map.Entry<Long, long[]>> sorted = new ArrayList<>(agg.entrySet());
    sorted.sort(
        Comparator.<Map.Entry<Long, long[]>>comparingLong(e -> e.getValue()[0]).reversed()
            .thenComparingLong(e -> e.getValue()[2])
            .thenComparingLong(Map.Entry::getKey));
    List<EffectiveGuildRank> out = new ArrayList<>(sorted.size());
    for (int i = 0; i < sorted.size(); i++) {
      var entry = sorted.get(i);
      long[] acc = entry.getValue();
      out.add(new EffectiveGuildRank(i + 1, entry.getKey(), acc[0], (int) acc[1], acc[2]));
    }
    return out;
  }

  private static List<RawContributionRow> readPositiveDamageRows(
      Connection conn, long instanceId) throws SQLException {
    String sql =
        "SELECT character_id, player_name, guild_id, class_type, total_damage, hit_count, updated_at"
            + " FROM wb_damage_log WHERE instance_id=? AND total_damage>0"
            + " ORDER BY total_damage DESC, updated_at ASC, character_id ASC";
    List<RawContributionRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new RawContributionRow(
              rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4),
              rs.getLong(5), rs.getInt(6), rs.getLong(7)));
        }
      }
    }
    return rows;
  }

  private static Optional<RawContributionRow> readCharacterRow(
      Connection conn, long instanceId, long characterId) throws SQLException {
    String sql =
        "SELECT character_id, player_name, guild_id, class_type, total_damage, hit_count, updated_at"
            + " FROM wb_damage_log WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return Optional.empty();
        }
        return Optional.of(new RawContributionRow(
            rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getInt(4),
            rs.getLong(5), rs.getInt(6), rs.getLong(7)));
      }
    }
  }

  private static boolean hasDamageLogTable(Connection conn) throws SQLException {
    String sql = "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='wb_damage_log'";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 1;
    }
  }
}
