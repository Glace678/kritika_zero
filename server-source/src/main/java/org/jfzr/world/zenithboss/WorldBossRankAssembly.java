// 【职责】把正常世界领主领奖事务的结果写入 0x7C2B 响应。
// 【上下游】排行路由传入当前角色、活动时刻和授权奖励目录；库存仍由领域事务写入。
// 【不变量】血量按 0..10000 基点发送，未参与新场且旧场未领应返回跨期原因。
// 【复核】同测结束场、下一活动开窗、满包重试、真实目录档位及领取后的回执。
package org.jfzr.world.zenithboss;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class WorldBossRankAssembly {
  private static final Logger log = LoggerFactory.getLogger(WorldBossRankRoutes.class);
  private WorldBossRankAssembly() {}

  static void fillDamageRewardClaim(
      Database db, int characterId, Map<String, Object> overrides,
      WorldBossCatalog catalog, Instant now, boolean requireCatalog) {
    if (characterId <= 0) {
      putClaimResult(overrides, WorldBossQueries.ERR_INVALID_CHARACTER, 0L);
      return;
    }
    if (requireCatalog && (catalog == null || !catalog.enabled())) {
      putClaimResult(overrides, WorldBossQueries.ERR_CATALOG_UNAVAILABLE, 0L);
      return;
    }
    if (catalog != null && !catalog.enabled()) {
      putClaimResult(overrides, WorldBossQueries.ERR_CATALOG_UNAVAILABLE, 0L);
      return;
    }
    try {
      executeDamageRewardClaim(db, characterId, overrides, catalog, now);
    } catch (SQLException | IllegalArgumentException failure) {
      log.warn("WorldBoss reward claim failed char={}", characterId, failure);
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
    long wireHp = WorldBossQueries.encodeBossHpU32(inst.currentHp(), inst.maxHp());
    overrides.put("Hp", wireHp);
    WorldBossCatalog activeCatalog = catalog != null ? catalog : WorldBossRankRoutes.loadConfiguredCatalog().orElse(null);
    if (activeCatalog == null || !activeCatalog.enabled()) {
      overrides.put("Result", WorldBossQueries.ERR_CATALOG_UNAVAILABLE);
      return;
    }
    if (!inst.claimableAt(now) && !hasLatestDamage && superseded) {
      putClaimResult(overrides, WorldBossQueries.ERR_WINDOW_SUPERSEDED, wireHp);
      return;
    }
    try {
      WorldBossService.RewardClaimResult res =
          WorldBossService.claimReward(db, inst.instanceId(), characterId, activeCatalog, now);
      if (res.claimed()) {
        putClaimResult(overrides, WorldBossQueries.RESULT_OK, wireHp);
      } else if ("no_contribution".equals(res.reason()) && superseded) {
        putClaimResult(overrides, WorldBossQueries.ERR_WINDOW_SUPERSEDED, wireHp);
      } else {
        putClaimResult(overrides, mapClaimResultCode(res), wireHp);
      }
    } catch (SQLException | IllegalArgumentException failure) {
      log.warn("WorldBoss reward claim failed char={} inst={}", characterId, inst.instanceId(), failure);
      putClaimResult(overrides, WorldBossQueries.ERR_INTERNAL, wireHp);
    }
  }

  private static int mapClaimResultCode(WorldBossService.RewardClaimResult res) {
    if (res.claimed()) {
      return WorldBossQueries.RESULT_OK;
    }
    return mapClaimErrorCode(res.reason());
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

  private static void putClaimResult(Map<String, Object> overrides, int result, long hp) {
    overrides.put("Result", result);
    overrides.put("Hp", hp);
  }
}
