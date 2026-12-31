/* 【模块职责】在世界 Boss 领奖与档位结算前强制校验 WorldBossCatalog 完整性，杜绝空目录假成功。
 * 【上游入口与下游输出】由 L017WorldBossProtocolRouter 在调用 WorldBossService.claimReward 前执行；输出校验结果与错误码。
 * 【线程模型与不变量】无状态纯只读校验；catalog 缺失、未启用或缺少 bossLevel 档位时固定返回 ERR_CATALOG_UNAVAILABLE(8) 且零写库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅做前置只读守卫，严禁修改奖励数值或放行空目录；改动后运行 L017ProtocolRoutingTest。
 */

package org.jfzr.expansion.l017;

import java.nio.file.Path;
import java.util.Optional;
import org.jfzr.world.zenithboss.WorldBossCatalog;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L017CatalogGuard {
  public static final int RESULT_OK = WorldBossQueries.RESULT_OK;
  public static final int ERR_CATALOG_UNAVAILABLE = WorldBossQueries.ERR_CATALOG_UNAVAILABLE;

  private static final Logger log = LoggerFactory.getLogger(L017CatalogGuard.class);

  public record ValidationResult(
      boolean allowed, int errorCode, String reason, WorldBossCatalog.Rewards tier) {
    public static ValidationResult ok(WorldBossCatalog.Rewards tier) {
      return new ValidationResult(true, RESULT_OK, "ok", tier);
    }

    public static ValidationResult reject(String reason) {
      return new ValidationResult(false, ERR_CATALOG_UNAVAILABLE, reason, null);
    }
  }

  private L017CatalogGuard() {}

  /** 校验目录对象本身可用且处于启用状态。 */
  public static ValidationResult validateCatalog(WorldBossCatalog catalog) {
    if (catalog == null) {
      return ValidationResult.reject("catalog_null");
    }
    if (!catalog.enabled()) {
      return ValidationResult.reject("catalog_disabled");
    }
    if (catalog.tiers().isEmpty() || catalog.items().isEmpty()) {
      return ValidationResult.reject("catalog_empty_rewards");
    }
    return ValidationResult.ok(null);
  }

  /** 在领奖或档位结算前校验目录非空、启用且包含 bossLevel 对应的有效奖励档位。 */
  public static ValidationResult validateForBossLevel(WorldBossCatalog catalog, int bossLevel) {
    ValidationResult base = validateCatalog(catalog);
    if (!base.allowed()) {
      return base;
    }
    if (bossLevel < 1) {
      return ValidationResult.reject("invalid_boss_level");
    }
    WorldBossCatalog.Rewards tier = catalog.tiers().get(bossLevel);
    if (tier == null) {
      return ValidationResult.reject("missing_boss_level_tier");
    }
    if (!hasResolvableRewardItem(catalog, tier)) {
      return ValidationResult.reject("missing_tier_reward_items");
    }
    return ValidationResult.ok(tier);
  }

  /** 从已配置系统属性（优先 jfzr.resource.root，其次 jfzr.resourceRoot）只读加载目录。 */
  public static Optional<WorldBossCatalog> loadConfiguredCatalog() {
    String rootProp = System.getProperty("jfzr.resource.root");
    if (rootProp == null || rootProp.isBlank()) {
      rootProp = System.getProperty("jfzr.resourceRoot");
    }
    if (rootProp == null || rootProp.isBlank()) {
      return Optional.empty();
    }
    return loadCatalog(Path.of(rootProp));
  }

  /** 从指定资源根目录只读加载 WorldBossInfo_CN.xml；目录缺失或非法时返回 empty。 */
  public static Optional<WorldBossCatalog> loadCatalog(Path resourceRoot) {
    if (resourceRoot == null) {
      return Optional.empty();
    }
    Path normalized = resourceRoot.toAbsolutePath().normalize();
    try {
      return WorldBossCatalog.load(normalized);
    } catch (IllegalArgumentException invalid) {
      log.warn("L017 catalog unavailable at {}: {}", normalized, invalid.getMessage());
      return Optional.empty();
    }
  }

  private static boolean hasResolvableRewardItem(
      WorldBossCatalog catalog, WorldBossCatalog.Rewards tier) {
    if (isValidRewardId(catalog, tier.finish())) {
      return true;
    }
    for (String rewardId : tier.damage().values()) {
      if (isValidRewardId(catalog, rewardId)) {
        return true;
      }
    }
    for (String rewardId : tier.guild().values()) {
      if (isValidRewardId(catalog, rewardId)) {
        return true;
      }
    }
    for (WorldBossCatalog.RankBand band : tier.rank()) {
      if (isValidRewardId(catalog, band.reward())) {
        return true;
      }
    }
    for (WorldBossCatalog.RankBand band : tier.percentile()) {
      if (isValidRewardId(catalog, band.reward())) {
        return true;
      }
    }
    return false;
  }

  private static boolean isValidRewardId(WorldBossCatalog catalog, String rewardId) {
    if (rewardId == null || rewardId.isBlank()) {
      return false;
    }
    WorldBossCatalog.Item item = catalog.items().get(rewardId);
    return item != null && item.id() != null && !item.id().isBlank() && item.quantity() > 0;
  }
}
