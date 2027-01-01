// 【模块职责】装配世界 Boss 玩家、公会与贡献分页。
// 【上游入口与下游输出】查询层供应排行行，协议层写入既有容器。
// 【线程模型与不变量】结算和领奖由世界 Boss 业务自身处理。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对分页边界与编码大小。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004WorldBossRankQuery.WbGuildRankRow;
import org.jfzr.expansion.l004.L004WorldBossRankQuery.WbIndivRankRow;
import org.jfzr.expansion.l004.L004WorldBossRankQuery;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.pvp.BossRankStore.WbInstanceRow;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.jfzr.world.zenithboss.WorldBossService;

final class BossRankResponses {
  private BossRankResponses() {}

  private static final int DEFAULT_WB_PAGE_SIZE = 10;
  static final int MAX_WB_PAGE_SIZE = 100;

  static void fillWorldBossIndividualRank(
      P12WaveStateDao dao, int characterId, boolean selfPage, byte[] body,
      Map<String, Object> overrides) {
    putEmptyWbPage(overrides);
    int requestedPage = Math.max(1, DpsRankResponses.readOptionalU32(body, 0, 1));
    int pageSize = clampWbPageSize(DpsRankResponses.readOptionalU32(body, 4, DEFAULT_WB_PAGE_SIZE));
    try (Connection conn = dao.database().open()) {
      WbInstanceRow inst = BossRankStore.queryLatestWbInstance(conn, Instant.now());
      if (inst == null) {
        return;
      }
      long total = L004WorldBossRankQuery.countContributors(conn, inst.instanceId());
      if (total <= 0L) {
        return;
      }
      long pageCount = (total + pageSize - 1L) / pageSize;
      long pageIndex = Math.min((long) requestedPage, pageCount);
      if (selfPage) {
        int myRank = L004WorldBossRankQuery.queryIndividualRank(conn, inst.instanceId(), characterId);
        if (myRank <= 0) {
          overrides.put("PageCount", pageCount);
          overrides.put("TotalCount", total);
          return;
        }
        pageIndex = Math.min(((myRank - 1L) / pageSize) + 1L, pageCount);
      }
      long offset = (pageIndex - 1L) * pageSize;
      List<WbIndivRankRow> rows = BossRankStore.queryWbIndividualPage(conn, inst.instanceId(), pageSize, offset);
      overrides.put("PageIndex", pageIndex);
      overrides.put("PageCount", pageCount);
      overrides.put("TotalCount", total);
      overrides.put("Ranks", L004WorldBossRankQuery.encodeIndividualRanks(rows));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query world boss individual rank", failure);
    }
  }

  static void fillWorldBossGuildRank(
      P12WaveStateDao dao, byte[] body, Map<String, Object> overrides) {
    putEmptyWbPage(overrides);
    int requestedPage = Math.max(1, DpsRankResponses.readOptionalU32(body, 0, 1));
    int pageSize = clampWbPageSize(DpsRankResponses.readOptionalU32(body, 4, DEFAULT_WB_PAGE_SIZE));
    try (Connection conn = dao.database().open()) {
      WbInstanceRow inst = BossRankStore.queryLatestWbInstance(conn, Instant.now());
      if (inst == null || !PvpMatchService.hasTable(conn, "game_guild")) {
        return;
      }
      List<WbGuildRankRow> all = BossRankStore.queryWbGuildRanks(conn, inst.instanceId());
      if (all.isEmpty()) {
        return;
      }
      long total = all.size();
      long pageCount = (total + pageSize - 1L) / pageSize;
      int pageIndex = (int) Math.min((long) requestedPage, pageCount);
      int start = (int) Math.min((long) all.size(), (long) (pageIndex - 1) * pageSize);
      int end = Math.min(all.size(), start + pageSize);
      List<WbGuildRankRow> slice = start < end ? all.subList(start, end) : List.of();
      overrides.put("PageIndex", (long) pageIndex);
      overrides.put("PageCount", pageCount);
      overrides.put("TotalCount", total);
      overrides.put("Ranks", L004WorldBossRankQuery.encodeGuildRanks(slice));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query world boss guild rank", failure);
    }
  }

  static void fillWorldBossContribution(
      P12WaveStateDao dao, byte[] body, Map<String, Object> overrides) {
    int type = DpsRankResponses.readOptionalU32(body, 0, 0);
    overrides.put("Type", type);
    overrides.put("PlayerRank", ContainerPayload.arrayOf(List.of(), 0));
    overrides.put("GuildRank", ContainerPayload.arrayOf(List.of(), 0));
    try (Connection conn = dao.database().open()) {
      WbInstanceRow inst = BossRankStore.queryLatestWbInstance(conn, Instant.now());
      if (inst == null) {
        return;
      }
      if (type != 2) {
        List<WorldBossService.DamageEntry> entries =
            WorldBossQueries.leaderboard(dao.database(), inst.instanceId(), MAX_WB_PAGE_SIZE);
        overrides.put("PlayerRank", encodeWbDamageEntries(entries));
      }
      if (type != 1 && PvpMatchService.hasTable(conn, "game_guild")) {
        List<WbGuildRankRow> guilds = BossRankStore.queryWbGuildRanks(conn, inst.instanceId());
        int limit = Math.min(MAX_WB_PAGE_SIZE, guilds.size());
        overrides.put("GuildRank", L004WorldBossRankQuery.encodeGuildRanks(guilds.subList(0, limit)));
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query world boss contribution", failure);
    }
  }

  private static ContainerPayload encodeWbDamageEntries(List<WorldBossService.DamageEntry> rows) {
    List<WbIndivRankRow> mapped = new ArrayList<>(rows.size());
    for (WorldBossService.DamageEntry row : rows) {
      if (row.totalDamage() > 0L) {
        String name = row.playerName() == null ? "" : row.playerName();
        mapped.add(new WbIndivRankRow(
            row.rank(), row.characterId(), name, row.guildId(), row.classType(), row.totalDamage()));
      }
    }
    return L004WorldBossRankQuery.encodeIndividualRanks(mapped);
  }

  private static void putEmptyWbPage(Map<String, Object> overrides) {
    overrides.put("Result", 0);
    overrides.put("PageIndex", 0L);
    overrides.put("PageCount", 0L);
    overrides.put("TotalCount", 0L);
    overrides.put("Ranks", ContainerPayload.arrayOf(List.of(), 0));
  }

  private static int clampWbPageSize(int requested) {
    if (requested <= 0) {
      return DEFAULT_WB_PAGE_SIZE;
    }
    return Math.min(MAX_WB_PAGE_SIZE, requested);
  }
}
