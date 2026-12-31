/* 【模块职责】装配 6 条 RankSystem 世界领主协议的字段覆盖与权威领奖映射。
 * 【上游入口与下游输出】由 WorldBossQueries 委派调用；读取 WorldBossService/WorldBossRewards 并填充 overrides。
 * 【线程模型与不变量】无状态只读聚合（除 0x7C2B 走权威 claimReward 事务外）；空库零建表，0x7C2B 严禁假成功。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改字段或错误码后跑 WorldBossRefreshAndRankRegression 校验双向编解码。
 */

package org.jfzr.world.zenithboss;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.slf4j.LoggerFactory;

final class WorldBossRankAssembly {
  private static final int RANK_PAGE_SIZE = 10;

  private WorldBossRankAssembly() {}

  static void fillIndividualRankPage(
      Database db, Packet packet, Map<String, Object> overrides, Instant now) {
    long reqPage = parsePageIndex(packet);
    long total = 0L;
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isPresent()) {
        total = WorldBossService.contributorCount(conn, opt.get().instanceId());
      }
    } catch (SQLException failure) {
      LoggerFactory.getLogger(WorldBossRankAssembly.class)
          .warn("WorldBoss individual rank failed", failure);
    }
    putRankPageOverrides(overrides, total, reqPage);
  }

  static void fillGuildRankPage(
      Database db, Packet packet, Map<String, Object> overrides, Instant now) {
    long reqPage = parsePageIndex(packet);
    long total = 0L;
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isPresent()) {
        total = WorldBossService.guildCount(conn, opt.get().instanceId());
      }
    } catch (SQLException failure) {
      LoggerFactory.getLogger(WorldBossRankAssembly.class)
          .warn("WorldBoss guild rank failed", failure);
    }
    putRankPageOverrides(overrides, total, reqPage);
  }

  static void fillIndividualMyRank(
      Database db, int characterId, Map<String, Object> overrides, Instant now) {
    long total = 0L;
    int myRank = 0;
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isPresent()) {
        long instanceId = opt.get().instanceId();
        total = WorldBossService.contributorCount(conn, instanceId);
        myRank = WorldBossRewards.contributionRank(conn, instanceId, characterId);
      }
    } catch (SQLException failure) {
      LoggerFactory.getLogger(WorldBossRankAssembly.class)
          .warn("WorldBoss my rank failed", failure);
    }
    long pageCount = pageCountFor(total);
    long pageIndex = (myRank <= 0 || pageCount == 0L) ? 0L : ((myRank - 1L) / RANK_PAGE_SIZE) + 1L;
    overrides.put("Result", WorldBossQueries.RESULT_OK);
    overrides.put("PageIndex", pageIndex);
    overrides.put("PageCount", pageCount);
    overrides.put("TotalCount", total);
    overrides.put("Ranks", ContainerPayload.arrayOf(List.of(), 0));
  }

  static void fillDamageRewardClaim(
      Database db, int characterId, Map<String, Object> overrides,
      WorldBossCatalog catalog, Instant now) {
    if (characterId <= 0) {
      putClaimResult(overrides, WorldBossQueries.ERR_INVALID_CHARACTER, 0L);
      return;
    }
    if (catalog == null || !catalog.enabled()) {
      putClaimResult(overrides, WorldBossQueries.ERR_CATALOG_UNAVAILABLE, 0L);
      return;
    }
    try {
      executeDamageRewardClaim(db, characterId, overrides, catalog, now);
    } catch (SQLException | IllegalArgumentException failure) {
      LoggerFactory.getLogger(WorldBossRankAssembly.class)
          .warn("WorldBoss reward claim failed", failure);
      putClaimResult(overrides, WorldBossQueries.ERR_INTERNAL, 0L);
    }
  }

  private static void executeDamageRewardClaim(
      Database db, int characterId, Map<String, Object> overrides,
      WorldBossCatalog catalog, Instant now) throws SQLException {
    Optional<WorldBossService.BossInstance> opt;
    boolean superseded = false;
    boolean hasLatestDamage = false;
    try (Connection conn = db.open()) {
      opt = WorldBossService.latestInstance(conn, now);
      if (opt.isPresent()) {
        long id = opt.get().instanceId();
        hasLatestDamage = WorldBossService.playerDamage(conn, id, characterId) > 0L;
        superseded = WorldBossService.hasSupersededUnclaimedContribution(
            conn, id, characterId, now);
      }
    }
    if (opt.isEmpty()) {
      putClaimResult(overrides, WorldBossQueries.ERR_NOT_FOUND, 0L);
      return;
    }
    WorldBossService.BossInstance inst = opt.get();
    if (!inst.claimableAt(now) && !hasLatestDamage && superseded) {
      putClaimResult(overrides, WorldBossQueries.ERR_WINDOW_SUPERSEDED, 0L);
      return;
    }
    WorldBossService.RewardClaimResult res =
        WorldBossService.claimReward(db, inst.instanceId(), characterId, catalog, now);
    if (res.claimed()) {
      long encodedHp = WorldBossQueries.encodeBossHpU32(inst.currentHp(), inst.maxHp());
      putClaimResult(overrides, WorldBossQueries.RESULT_OK, encodedHp);
      return;
    }
    if ("no_contribution".equals(res.reason()) && superseded) {
      putClaimResult(overrides, WorldBossQueries.ERR_WINDOW_SUPERSEDED, 0L);
      return;
    }
    putClaimResult(overrides, mapClaimErrorCode(res.reason()), 0L);
  }

  static void fillContributionList(Packet packet, Map<String, Object> overrides) {
    int type = 0;
    if (packet.body() != null && packet.body().length >= 4) {
      type = (int) new PacketReader(packet.body()).u32();
    }
    overrides.put("Type", type);
    overrides.put("PlayerRank", ContainerPayload.arrayOf(List.of(), 0));
    overrides.put("GuildRank", ContainerPayload.arrayOf(List.of(), 0));
  }

  static void fillWorldBossResult(
      Database db, int characterId, Map<String, Object> overrides, Instant now) {
    putEmptyResultOverrides(overrides);
    try (Connection conn = db.open()) {
      Optional<WorldBossService.BossInstance> opt = WorldBossService.latestInstance(conn, now);
      if (opt.isEmpty()) {
        return;
      }
      WorldBossService.BossInstance inst = opt.get();
      long instanceId = inst.instanceId();
      long hpPercent = inst.maxHp() > 0L
          ? Math.min(100L, (inst.currentHp() * 100L) / inst.maxHp())
          : 0L;
      long updateEpoch = inst.killedAtEpoch() > 0L ? inst.killedAtEpoch() : inst.windowEndEpoch();
      overrides.put("Index", (long) inst.bossIndex());
      overrides.put("Level", (long) inst.bossLevel());
      overrides.put("HpPercent", hpPercent);
      overrides.put("PlayerName", inst.finishPlayerName());
      overrides.put("ClassType", inst.finishClassType());
      overrides.put("IsOvercome", "KILLED".equals(inst.status()));
      overrides.put("UpdateTime", WorldBossQueries.toDotNetTicks(updateEpoch));
      overrides.put("Rank_10", (long) WorldBossRewards.contributionRank(conn, instanceId, characterId));
      overrides.put("TotalRank_11", WorldBossService.contributorCount(conn, instanceId));
      overrides.put("Contribute_12", WorldBossService.playerDamage(conn, instanceId, characterId));
      long guildId = WorldBossService.playerGuildId(conn, instanceId, characterId);
      WorldBossService.GuildDamageEntry guildRank =
          WorldBossService.guildRankFor(conn, instanceId, guildId);
      overrides.put("Rank_14", guildRank == null ? 0L : (long) guildRank.rank());
      overrides.put("TotalRank_15", WorldBossService.guildCount(conn, instanceId));
      overrides.put("Contribute_16", guildRank == null ? 0L : guildRank.totalDamage());
    } catch (SQLException failure) {
      LoggerFactory.getLogger(WorldBossRankAssembly.class)
          .warn("WorldBoss result query failed", failure);
    }
  }

  private static void putEmptyResultOverrides(Map<String, Object> overrides) {
    overrides.put("Index", 0L);
    overrides.put("Level", 0L);
    overrides.put("HpPercent", 0L);
    overrides.put("PlayerName", "");
    overrides.put("ClassType", 0);
    overrides.put("IsOvercome", false);
    overrides.put("UpdateTime", 0L);
    overrides.put("Rank_10", 0L);
    overrides.put("TotalRank_11", 0L);
    overrides.put("Contribute_12", 0L);
    overrides.put("Rank_14", 0L);
    overrides.put("TotalRank_15", 0L);
    overrides.put("Contribute_16", 0L);
  }

  private static void putRankPageOverrides(
      Map<String, Object> overrides, long total, long requestedPage) {
    long pageCount = pageCountFor(total);
    long pageIndex = pageCount == 0L ? 0L : Math.min(requestedPage, pageCount);
    overrides.put("Result", WorldBossQueries.RESULT_OK);
    overrides.put("PageIndex", pageIndex);
    overrides.put("PageCount", pageCount);
    overrides.put("TotalCount", total);
    overrides.put("Ranks", ContainerPayload.arrayOf(List.of(), 0));
  }

  private static void putClaimResult(Map<String, Object> overrides, int result, long hp) {
    overrides.put("Result", result);
    overrides.put("Hp", hp);
  }

  private static long parsePageIndex(Packet packet) {
    if (packet.body() != null && packet.body().length >= 4) {
      long raw = new PacketReader(packet.body()).u32();
      return raw <= 0L ? 1L : raw;
    }
    return 1L;
  }

  private static long pageCountFor(long total) {
    return total <= 0L ? 0L : (total + RANK_PAGE_SIZE - 1L) / RANK_PAGE_SIZE;
  }

  static int mapClaimErrorCode(String reason) {
    if (reason == null) {
      return WorldBossQueries.ERR_INTERNAL;
    }
    return switch (reason) {
      case "invalid_character" -> WorldBossQueries.ERR_INVALID_CHARACTER;
      case "not_found" -> WorldBossQueries.ERR_NOT_FOUND;
      case "not_finished" -> WorldBossQueries.ERR_NOT_FINISHED;
      case "no_contribution" -> WorldBossQueries.ERR_NO_CONTRIBUTION;
      case "already_claimed" -> WorldBossQueries.ERR_ALREADY_CLAIMED;
      case "inventory_full" -> WorldBossQueries.ERR_INVENTORY_FULL;
      case "window_superseded" -> WorldBossQueries.ERR_WINDOW_SUPERSEDED;
      case "catalog_unavailable" -> WorldBossQueries.ERR_CATALOG_UNAVAILABLE;
      default -> WorldBossQueries.ERR_INTERNAL;
    };
  }
}
