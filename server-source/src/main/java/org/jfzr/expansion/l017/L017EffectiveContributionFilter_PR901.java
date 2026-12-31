/* 【模块职责】定义世界领主结算快照冻结时的个人与公会有效贡献过滤策略。
 * 【上游入口与下游输出】供 L017RankSnapshotStore 在冻结排位快照前过滤无效或未达阈值伤害记录。
 * 【线程模型与不变量】不可变值对象，线程安全；最小伤害阈值严格为正整数，确保零伤不入榜。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整过滤规则后运行 L017ConcurrencyAndIdempotencyTest 验证快照口径。
 */

package org.jfzr.expansion.l017;

import java.util.Objects;
import java.util.function.Predicate;

public final class L017EffectiveContributionFilter_PR901 {
  public record PlayerContribution(
      long characterId,
      String playerName,
      long guildId,
      int classType,
      long totalDamage,
      int hitCount,
      long updatedAt) {}

  public record GuildContribution(
      long guildId,
      long totalDamage,
      int memberCount,
      long lastUpdatedAt) {}

  private static final L017EffectiveContributionFilter_PR901 DEFAULT =
      new L017EffectiveContributionFilter_PR901(1L, 1L, candidate -> true, candidate -> true);

  private final long minPlayerDamage;
  private final long minGuildDamage;
  private final Predicate<PlayerContribution> playerRule;
  private final Predicate<GuildContribution> guildRule;

  private L017EffectiveContributionFilter_PR901(
      long minPlayerDamage,
      long minGuildDamage,
      Predicate<PlayerContribution> playerRule,
      Predicate<GuildContribution> guildRule) {
    if (minPlayerDamage < 1L || minGuildDamage < 1L) {
      throw new IllegalArgumentException("Minimum effective damage must be >= 1");
    }
    this.minPlayerDamage = minPlayerDamage;
    this.minGuildDamage = minGuildDamage;
    this.playerRule = Objects.requireNonNull(playerRule, "playerRule");
    this.guildRule = Objects.requireNonNull(guildRule, "guildRule");
  }

  public static L017EffectiveContributionFilter_PR901 defaultFilter() {
    return DEFAULT;
  }

  public static L017EffectiveContributionFilter_PR901 withMinDamage(
      long minPlayerDamage, long minGuildDamage) {
    return new L017EffectiveContributionFilter_PR901(
        minPlayerDamage, minGuildDamage, candidate -> true, candidate -> true);
  }

  public static L017EffectiveContributionFilter_PR901 of(
      long minPlayerDamage,
      long minGuildDamage,
      Predicate<PlayerContribution> playerRule,
      Predicate<GuildContribution> guildRule) {
    return new L017EffectiveContributionFilter_PR901(
        minPlayerDamage, minGuildDamage, playerRule, guildRule);
  }

  public long minPlayerDamage() {
    return minPlayerDamage;
  }

  public long minGuildDamage() {
    return minGuildDamage;
  }

  public boolean isEffectivePlayer(PlayerContribution candidate) {
    if (candidate == null || candidate.characterId() <= 0L) {
      return false;
    }
    if (candidate.totalDamage() < minPlayerDamage) {
      return false;
    }
    return playerRule.test(candidate);
  }

  public boolean isEffectiveGuild(GuildContribution candidate) {
    if (candidate == null || candidate.guildId() <= 0L) {
      return false;
    }
    if (candidate.totalDamage() < minGuildDamage || candidate.memberCount() <= 0) {
      return false;
    }
    return guildRule.test(candidate);
  }
}
