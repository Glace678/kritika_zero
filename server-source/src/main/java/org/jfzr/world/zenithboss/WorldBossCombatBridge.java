/* 【模块职责】封装世界领主战斗伤害适配门面，校验活动窗口与目标关卡后按目录系数换算并原子落库。
 * 【上游入口与下游输出】供 P12CombatReports 的 OP_DAMAGE 分支单行接入；下游复用 WorldBossService 伤害换算与单事务扣血。
 * 【线程模型与不变量】无状态线程安全；目录缺失、非目标关卡或窗口外快速旁路；空库零建表且所有异常本地隔离不外抛。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改关卡匹配或伤害桥接逻辑后运行 WorldBossProductionFacadeRegression，严禁绕过 WorldBossService.recordScaledDamage。
 */

package org.jfzr.world.zenithboss;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Combat damage adapter bridging stage combat uplinks to {@link WorldBossService}.
 *
 * <p>Single-line upstream integration contract (cross-boundary PR):
 * <ul>
 *   <li>In {@code P12CombatReports} inside the valid {@code OP_DAMAGE} hit branch:
 *       {@code WorldBossCombatBridge.onStageDamage(db, catalog, stageId, characterId, playerName,
 *       guildId, classType, rawDamage, isElemental, Instant.now());}</li>
 * </ul>
 */
public final class WorldBossCombatBridge {
  private static final Logger log = LoggerFactory.getLogger(WorldBossCombatBridge.class);

  private final Database db;
  private final Supplier<Optional<WorldBossCatalog>> catalogSupplier;

  public WorldBossCombatBridge(Database db, Path resourceRoot) {
    this(db, WorldBossRuntimeScheduler.catalogSupplierFor(resourceRoot));
  }

  public WorldBossCombatBridge(
      Database db, Supplier<Optional<WorldBossCatalog>> catalogSupplier) {
    this.db = db;
    this.catalogSupplier = catalogSupplier == null ? Optional::empty : catalogSupplier;
  }

  /**
   * Instance facade entrypoint for stage damage reporting using the configured catalog supplier.
   */
  public WorldBossService.DamageResult onStageDamage(
      String stageId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      boolean isElemental,
      Instant now) {
    return onStageDamage(
        stageId, null, characterId, playerName, guildId, classType, rawDamage, isElemental, now);
  }

  /**
   * Instance facade entrypoint with optional {@code npcId} validation.
   */
  public WorldBossService.DamageResult onStageDamage(
      String stageId,
      String npcId,
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long rawDamage,
      boolean isElemental,
      Instant now) {
    WorldBossCatalog catalog = loadCatalogSafely(catalogSupplier).orElse(null);
    return onStageDamage(
        db, catalog, stageId, npcId, characterId, playerName, guildId, classType,
        rawDamage, isElemental, now);
  }

  /**
   * Single-line static entrypoint loading {@link WorldBossCatalog} from {@code resourceRoot}.
   */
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
    WorldBossCatalog catalog =
        loadCatalogSafely(WorldBossRuntimeScheduler.catalogSupplierFor(resourceRoot)).orElse(null);
    return onStageDamage(
        db, catalog, stageId, null, characterId, playerName, guildId, classType,
        rawDamage, isElemental, now);
  }

  /**
   * Single-line static entrypoint for combat damage reporting (standard 10-parameter contract).
   */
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

  /**
   * Validates active instance, stage/NPC identity, and window bounds before delegating scaling
   * and atomic persistence to {@link WorldBossService#recordScaledDamage}.
   */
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
    WorldBossService.DamageResult guardFailure =
        validateInputs(db, catalog, stageId, characterId, rawDamage, isElemental);
    if (guardFailure != null) {
      return guardFailure;
    }
    Instant clock = now == null ? Instant.now() : now;
    String normalizedStage = stageId.trim();
    String normalizedNpc = npcId == null ? "" : npcId.trim();
    return applyValidatedDamage(
        db, catalog, normalizedStage, normalizedNpc, characterId, playerName, guildId,
        classType, rawDamage, isElemental, clock);
  }

  private static WorldBossService.DamageResult validateInputs(
      Database db,
      WorldBossCatalog catalog,
      String stageId,
      long characterId,
      long rawDamage,
      boolean isElemental) {
    if (db == null) {
      return rejected("missing_database");
    }
    if (catalog == null || !catalog.enabled()) {
      return rejected("catalog_unavailable");
    }
    if (stageId == null || stageId.isBlank()) {
      return rejected("stage_mismatch");
    }
    if (characterId <= 0L || rawDamage <= 0L) {
      return rejected("invalid_damage");
    }
    if (WorldBossService.computeScaledDamage(catalog, rawDamage, isElemental) <= 0L) {
      return rejected("invalid_damage");
    }
    return null;
  }

  private static WorldBossService.DamageResult applyValidatedDamage(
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
      Instant clock) {
    try {
      Optional<WorldBossService.BossInstance> opt;
      try (Connection conn = db.open()) {
        opt = WorldBossService.latestInstance(conn, clock);
      }
      if (opt.isEmpty()) {
        return new WorldBossService.DamageResult(false, "no_active_instance", 0L, 0L, false, "MISSING");
      }
      WorldBossService.BossInstance inst = opt.get();
      WorldBossService.DamageResult matchFailure = validateTargetInstance(inst, stageId, npcId, clock);
      if (matchFailure != null) {
        return matchFailure;
      }
      return WorldBossService.recordScaledDamage(
          db, catalog, inst.instanceId(), characterId, playerName, guildId, classType,
          rawDamage, isElemental, clock);
    } catch (SQLException | RuntimeException ex) {
      log.warn("[world-boss] combat damage bridge failed for char={} stage={}: {}",
          characterId, stageId, ex.toString());
      return new WorldBossService.DamageResult(false, "internal_error", 0L, 0L, false, "ERROR");
    }
  }

  private static WorldBossService.DamageResult validateTargetInstance(
      WorldBossService.BossInstance inst, String stageId, String npcId, Instant clock) {
    if (!"ACTIVE".equals(inst.status())) {
      return new WorldBossService.DamageResult(false, "not_active", 0L, inst.currentHp(), false, inst.status());
    }
    if (!stageId.equals(inst.stageId())) {
      return new WorldBossService.DamageResult(false, "stage_mismatch", 0L, inst.currentHp(), false, inst.status());
    }
    if (!npcId.isEmpty() && !npcId.equals(inst.npcId())) {
      return new WorldBossService.DamageResult(false, "npc_mismatch", 0L, inst.currentHp(), false, inst.status());
    }
    if (!inst.activeAt(clock)) {
      return new WorldBossService.DamageResult(
          false, "outside_window", 0L, inst.currentHp(), false, inst.effectiveStatus(clock));
    }
    return null;
  }

  private static Optional<WorldBossCatalog> loadCatalogSafely(
      Supplier<Optional<WorldBossCatalog>> supplier) {
    if (supplier == null) {
      return Optional.empty();
    }
    try {
      Optional<WorldBossCatalog> loaded = supplier.get();
      return loaded == null ? Optional.empty() : loaded;
    } catch (RuntimeException ex) {
      log.warn("[world-boss] combat bridge catalog load failed: {}", ex.getMessage());
      return Optional.empty();
    }
  }

  private static WorldBossService.DamageResult rejected(String reason) {
    return new WorldBossService.DamageResult(false, reason, 0L, 0L, false, "REJECTED");
  }
}
