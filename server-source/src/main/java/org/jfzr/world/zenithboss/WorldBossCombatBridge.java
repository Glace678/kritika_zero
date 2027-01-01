/* 【模块职责】封装世界领主战斗伤害适配器，校验活动窗口与目标关卡并按目录系数原子扣血。
 * 【上游入口与下游输出】供 P12CombatReports OP_DAMAGE 有效命中分支单行调用；委派 WorldBossService 换算与落库。
 * 【线程模型与不变量】无状态线程安全；非目标关卡、窗口外、目录缺失或异常均快速旁路，绝不抛异常影响主战斗链路。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改关卡校验、系数换算或异常隔离逻辑后运行 WorldBossProductionFacadeRegression。
 */

package org.jfzr.world.zenithboss;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Production combat damage bridge for World Boss (ZenithBoss).
 *
 * <p>Cross-boundary 1-line integration contract for {@code P12CombatReports}:
 * inside the {@code OP_DAMAGE} valid hit branch ({@code report.targetSerial() != report.attackerSerial()}),
 * invoke {@code WorldBossCombatBridge.onStageDamage(db, catalog, stageId, characterId, playerName,
 * guildId, classType, rawDamage, isElemental, Instant.now())}.
 */
public final class WorldBossCombatBridge {
  private static final Logger log = LoggerFactory.getLogger(WorldBossCombatBridge.class);

  private WorldBossCombatBridge() {}

  public static WorldBossService.DamageResult onStageDamage(
      Database db,
      Path resourceRoot,
      String stageId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      boolean isElemental,
      Instant now) {
    WorldBossCatalog catalog = loadCatalogSafe(resourceRoot).orElse(null);
    return onStageDamage(
        db, catalog, stageId, characterId, playerName, guildId, classType,
        rawDamage, isElemental, now);
  }

  public static WorldBossService.DamageResult onStageDamage(
      Database db,
      WorldBossCatalog catalog,
      String stageId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      boolean isElemental,
      Instant now) {
    return onStageDamage(
        db, catalog, stageId, null, characterId, playerName, guildId, classType,
        rawDamage, isElemental, now);
  }

  public static WorldBossService.DamageResult onStageDamage(
      Database db,
      WorldBossCatalog catalog,
      String stageId,
      String npcId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      boolean isElemental,
      Instant now) {
    WorldBossService.DamageResult precheck =
        validateInputs(db, catalog, stageId, characterId, rawDamage);
    if (precheck != null) {
      return precheck;
    }
    Instant clock = now == null ? Instant.now() : now;
    try {
      return dispatchDamage(
          db, catalog, stageId.trim(), npcId, characterId, playerName,
          Math.max(0L, guildId), classType, rawDamage, isElemental, clock);
    } catch (SQLException | RuntimeException failure) {
      log.warn("[worldboss] combat damage bridge failed: {}", failure.toString());
      return rejected("internal_error", 0L, "ERROR");
    }
  }

  private static WorldBossService.DamageResult validateInputs(
      Database db,
      WorldBossCatalog catalog,
      String stageId,
      long characterId,
      long rawDamage) {
    if (db == null) {
      return rejected("no_database", 0L, "REJECTED");
    }
    if (catalog == null || !catalog.enabled()) {
      return rejected("catalog_unavailable", 0L, "REJECTED");
    }
    if (stageId == null || stageId.isBlank()) {
      return rejected("invalid_stage", 0L, "REJECTED");
    }
    if (characterId <= 0L || rawDamage <= 0L) {
      return rejected("invalid_damage", 0L, "REJECTED");
    }
    return null;
  }

  private static WorldBossService.DamageResult dispatchDamage(
      Database db,
      WorldBossCatalog catalog,
      String trimmedStageId,
      String npcId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      boolean isElemental,
      Instant clock)
      throws SQLException {
    Optional<WorldBossService.BossInstance> opt;
    try (Connection conn = db.open()) {
      opt = WorldBossService.latestInstance(conn, clock);
    }
    if (opt.isEmpty()) {
      return rejected("not_found", 0L, "MISSING");
    }
    WorldBossService.BossInstance inst = opt.get();
    WorldBossService.DamageResult stateCheck =
        validateInstanceAndTarget(inst, trimmedStageId, npcId, clock);
    if (stateCheck != null) {
      return stateCheck;
    }
    long scaledDamage = WorldBossService.computeScaledDamage(catalog, rawDamage, isElemental);
    if (scaledDamage <= 0L) {
      return rejected("invalid_damage", inst.currentHp(), inst.status());
    }
    return WorldBossService.recordScaledDamage(
        db, catalog, inst.instanceId(), characterId, playerName, guildId, classType,
        rawDamage, isElemental, clock);
  }

  private static WorldBossService.DamageResult validateInstanceAndTarget(
      WorldBossService.BossInstance inst, String trimmedStageId, String npcId, Instant clock) {
    if (!"ACTIVE".equals(inst.status())) {
      return rejected("not_active", inst.currentHp(), inst.status());
    }
    long sec = clock.getEpochSecond();
    if (sec < inst.windowStartEpoch()) {
      return rejected("outside_window", inst.currentHp(), inst.status());
    }
    if (sec >= inst.windowEndEpoch()) {
      return rejected("outside_window", inst.currentHp(), "EXPIRED");
    }
    if (!trimmedStageId.equals(inst.stageId())) {
      return rejected("stage_mismatch", inst.currentHp(), inst.status());
    }
    if (npcId != null && !npcId.isBlank() && !npcId.trim().equals(inst.npcId())) {
      return rejected("npc_mismatch", inst.currentHp(), inst.status());
    }
    return null;
  }

  private static Optional<WorldBossCatalog> loadCatalogSafe(Path resourceRoot) {
    if (resourceRoot == null) {
      return Optional.empty();
    }
    try {
      return WorldBossCatalog.load(resourceRoot.toAbsolutePath().normalize());
    } catch (RuntimeException failure) {
      log.warn("[worldboss] combat bridge catalog unavailable: {}", failure.getMessage());
      return Optional.empty();
    }
  }

  private static WorldBossService.DamageResult rejected(
      String reason, long remainingHp, String status) {
    return new WorldBossService.DamageResult(false, reason, 0L, remainingHp, false, status);
  }
}
