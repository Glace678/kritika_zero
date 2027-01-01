// 【模块职责】在一致快照中装配争霸和公会 Boss 榜。
// 【上游入口与下游输出】公会排行榜路由读取成员与团队分数。
// 【线程模型与不变量】快照事务、队内排名和无公会返回保持不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】分别验证新旧排名来源。
package org.jfzr.pvp;

import static org.jfzr.pvp.RankingPersistenceService.DEFAULT_SEASON_KEY;
import static org.jfzr.pvp.RankingPersistenceService.GUILD_BOSS_GUILD_RANK_ELEM_TYPE16;
import static org.jfzr.pvp.RankingPersistenceService.GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16;
import static org.jfzr.pvp.RankingPersistenceService.GUILD_COMP_RANK_ELEM_TYPE16;
import static org.jfzr.pvp.RankingPersistenceService.MODE_GUILD_BOSS;
import static org.jfzr.pvp.RankingPersistenceService.MODE_GUILD_COMPETITION;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.TransactionRollback;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildCompetitionRankQueries.GuildCompRankRow;
import org.jfzr.pvp.RankingPersistenceService.GuildBossMemberEntry;
import org.jfzr.pvp.RankingPersistenceService.GuildRankEntry;

final class GuildRankResponses {
  private GuildRankResponses() {}

  private record GuildCompSnapshot(
      long totalCount, List<GuildCompRankRow> topGuilds, GuildCompRankRow selfGuild) {}
  private record GuildBossSnapshot(
      long totalCount, List<GuildRankEntry> topGuilds, GuildRankEntry selfGuild,
      List<GuildBossMemberEntry> memberRanks) {}

  @FunctionalInterface
  private interface SqlReadWork<T> {
    T execute(Connection conn) throws SQLException;
  }

  private static <T> T withReadSnapshot(
      P12WaveStateDao dao, String errorMessage, SqlReadWork<T> work) {
    try (Connection conn = dao.database().open()) {
      boolean txStarted = false;
      if (!dao.database().isReadOnlySnapshot()) {
        conn.setAutoCommit(false);
        txStarted = true;
      }
      try {
        T result = work.execute(conn);
        if (txStarted) {
          conn.commit();
        }
        return result;
      } catch (SQLException | RuntimeException failure) {
        if (txStarted) {
          TransactionRollback.connection(conn, failure);
        }
        throw failure;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException(errorMessage, failure);
    }
  }

  private static GuildCompSnapshot queryGuildCompetitionSnapshot(
      Connection conn, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_guild")) {
      return new GuildCompSnapshot(0L, List.of(), null);
    }
    long totalCount = GuildCompetitionRankQueries.queryGuildTotal(conn);
    if (totalCount <= 0L) {
      return new GuildCompSnapshot(0L, List.of(), null);
    }
    String activeSeason = GuildCompetitionRankQueries.resolveActiveGuildCompSeason(conn);
    if (activeSeason != null) {
      List<GuildCompRankRow> topGuilds = GuildCompetitionRankQueries.queryProdGuildCompLeaderboard(conn, activeSeason, 100);
      GuildCompRankRow selfGuild = GuildCompetitionRankQueries.queryProdSelfGuildCompRank(conn, characterId, activeSeason);
      return new GuildCompSnapshot(totalCount, topGuilds, selfGuild);
    }
    List<GuildRankEntry> legacyTop =
        GuildCompetitionRankQueries.queryLegacyGuildLeaderboard(conn, MODE_GUILD_COMPETITION, DEFAULT_SEASON_KEY, 100);
    GuildRankEntry legacySelf =
        GuildCompetitionRankQueries.querySelfGuildRank(conn, characterId, MODE_GUILD_COMPETITION, DEFAULT_SEASON_KEY);
    Map<Integer, Long> warPoints = GuildCompetitionRankQueries.queryGuildWarPoints(conn, DEFAULT_SEASON_KEY);
    List<GuildCompRankRow> topRows = new ArrayList<>(legacyTop.size());
    for (GuildRankEntry entry : legacyTop) {
      topRows.add(new GuildCompRankRow(entry, warPoints.getOrDefault(entry.guildId(), 0L)));
    }
    GuildCompRankRow selfRow = legacySelf == null
        ? null
        : new GuildCompRankRow(legacySelf, warPoints.getOrDefault(legacySelf.guildId(), 0L));
    return new GuildCompSnapshot(totalCount, topRows, selfRow);
  }

  static void fillGuildCompetitionOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    GuildCompSnapshot snapshot = withReadSnapshot(
        dao,
        "Failed to query guild competition overrides",
        conn -> queryGuildCompetitionSnapshot(conn, characterId));
    List<byte[]> infoItems = new ArrayList<>(snapshot.topGuilds().size());
    for (GuildCompRankRow row : snapshot.topGuilds()) {
      infoItems.add(encodeGuildCompetitionEntry(row.entry(), row.warPoint()));
    }
    GuildCompRankRow selfRow = snapshot.selfGuild();
    GuildRankEntry selfGuild = selfRow == null ? null : selfRow.entry();
    long selfWarPoint = selfRow == null ? 0L : selfRow.warPoint();
    overrides.put("Result", 0);
    overrides.put("Infos", ContainerPayload.arrayOf(infoItems, GUILD_COMP_RANK_ELEM_TYPE16));
    overrides.put("RankListCount", (long) infoItems.size());
    overrides.put("TotalCount", snapshot.totalCount());
    overrides.put("Rank", selfGuild == null ? 0L : (long) selfGuild.rank());
    overrides.put("GuildLevel", selfGuild == null ? 0L : (long) selfGuild.guildLevel());
    overrides.put("GuildName", selfGuild == null ? "" : selfGuild.guildName());
    overrides.put("GuildMasterName", selfGuild == null ? "" : selfGuild.masterName());
    overrides.put("RatingPoint", selfGuild == null ? 0L : selfGuild.totalScore());
    overrides.put("WarPoint", selfWarPoint);
  }

  private static GuildBossSnapshot queryGuildBossSnapshot(
      Connection conn, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "game_guild")) {
      return new GuildBossSnapshot(0L, List.of(), null, List.of());
    }
    long totalCount = GuildCompetitionRankQueries.queryGuildTotal(conn);
    if (totalCount <= 0L) {
      return new GuildBossSnapshot(0L, List.of(), null, List.of());
    }
    boolean useProdBoss = GuildCompetitionRankQueries.hasGuildBossProgressRows(conn);
    List<GuildRankEntry> topGuilds = useProdBoss
        ? GuildCompetitionRankQueries.queryProdGuildBossLeaderboard(conn, 100)
        : GuildCompetitionRankQueries.queryLegacyGuildLeaderboard(conn, MODE_GUILD_BOSS, DEFAULT_SEASON_KEY, 100);
    GuildRankEntry selfGuild = useProdBoss
        ? GuildCompetitionRankQueries.queryProdSelfGuildBossRank(conn, characterId)
        : GuildCompetitionRankQueries.querySelfGuildRank(conn, characterId, MODE_GUILD_BOSS, DEFAULT_SEASON_KEY);
    List<GuildBossMemberEntry> memberRanks = List.of();
    if (selfGuild != null) {
      memberRanks = useProdBoss
          ? GuildCompetitionRankQueries.queryProdGuildBossMemberRanks(conn, selfGuild.guildId(), 100)
          : GuildCompetitionRankQueries.queryGuildBossMemberRanks(conn, selfGuild.guildId(), DEFAULT_SEASON_KEY, 100);
    }
    return new GuildBossSnapshot(totalCount, topGuilds, selfGuild, memberRanks);
  }

  static void fillGuildBossOverrides(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    GuildBossSnapshot snapshot = withReadSnapshot(
        dao,
        "Failed to query guild boss overrides",
        conn -> queryGuildBossSnapshot(conn, characterId));
    List<byte[]> guildItems = new ArrayList<>(snapshot.topGuilds().size());
    for (GuildRankEntry entry : snapshot.topGuilds()) {
      guildItems.add(encodeGuildBossGuildEntry(entry));
    }
    List<byte[]> memberItems = new ArrayList<>(snapshot.memberRanks().size());
    for (GuildBossMemberEntry entry : snapshot.memberRanks()) {
      memberItems.add(encodeGuildBossMemberEntry(entry));
    }
    GuildRankEntry selfGuild = snapshot.selfGuild();
    overrides.put("Result", 0);
    overrides.put("GuildRanks", ContainerPayload.arrayOf(guildItems, GUILD_BOSS_GUILD_RANK_ELEM_TYPE16));
    overrides.put("MemberRanks", ContainerPayload.arrayOf(memberItems, GUILD_BOSS_MEMBER_RANK_ELEM_TYPE16));
    overrides.put("TotalCount", snapshot.totalCount());
    overrides.put("Rank", selfGuild == null ? 0L : (long) selfGuild.rank());
    overrides.put("RatingPoint", selfGuild == null ? 0L : selfGuild.totalScore());
  }

  private static byte[] encodeGuildCompetitionEntry(GuildRankEntry entry, long warPoint) {
    return new PacketWriter()
        .u32(entry.rank())
        .u32(entry.guildLevel())
        .bytes(RoleListBuilder.wstr(entry.guildName()))
        .bytes(RoleListBuilder.wstr(entry.masterName()))
        .u32(entry.totalScore())
        .u32(warPoint)
        .toByteArray();
  }

  private static byte[] encodeGuildBossGuildEntry(GuildRankEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .u32(entry.guildLevel())
        .bytes(RoleListBuilder.wstr(entry.guildName()))
        .bytes(RoleListBuilder.wstr(entry.masterName()))
        .u64(entry.totalScore())
        .u32(entry.memberCount())
        .toByteArray();
  }

  private static byte[] encodeGuildBossMemberEntry(GuildBossMemberEntry entry) {
    return new PacketWriter()
        .u32(entry.rank())
        .u64(entry.characterId())
        .bytes(RoleListBuilder.wstr(entry.playerName()))
        .u64(entry.score())
        .u32(entry.stageCleared())
        .toByteArray();
  }
}
