/* 【模块职责】定义世界领主最低有效贡献门槛策略并执行不可篡改的反划水资格判定。
 * 【上游入口与下游输出】供 L017EffectiveContributionFilter 与 L017GatedRewardClaimService 调用，输出 EligibilityDecision。
 * 【线程模型与不变量】不可变值对象，纯函数无副作用；默认门槛 10 bps、1000 绝对伤害底线与 3 次有效命中，不写库不发奖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改门槛或错误码后运行 L017AntiLeechingTest 校验边界值与 50 小号红队用例。
 */

package org.jfzr.expansion.l017;

import org.jfzr.world.zenithboss.WorldBossQueries;

public final class L017AntiLeechEligibilityGate {
  public static final int DEFAULT_MIN_SHARE_BPS = 10;
  public static final long DEFAULT_MIN_ABSOLUTE_DAMAGE = 1_000L;
  public static final int DEFAULT_MIN_VALID_HITS = 3;
  public static final int BPS_DENOMINATOR = 10_000;

  public static final int ERR_INSUFFICIENT_CONTRIBUTION = 10;
  public static final String REASON_ELIGIBLE = "eligible";
  public static final String REASON_NO_CONTRIBUTION = "no_contribution";
  public static final String REASON_INSUFFICIENT_CONTRIBUTION = "insufficient_contribution";

  public static final L017AntiLeechEligibilityGate DEFAULT =
      new L017AntiLeechEligibilityGate(
          DEFAULT_MIN_SHARE_BPS, DEFAULT_MIN_ABSOLUTE_DAMAGE, DEFAULT_MIN_VALID_HITS);

  public record EligibilityDecision(
      boolean eligible,
      String reason,
      int errorCode,
      long requiredDamage,
      long actualDamage,
      int requiredHits,
      int actualHits,
      boolean soloFinishExempt) {}

  private final int minShareBps;
  private final long minAbsoluteDamage;
  private final int minValidHits;

  private L017AntiLeechEligibilityGate(
      int minShareBps, long minAbsoluteDamage, int minValidHits) {
    if (minShareBps < 0 || minShareBps > BPS_DENOMINATOR) {
      throw new IllegalArgumentException("minShareBps must be within [0, 10000]");
    }
    if (minAbsoluteDamage < 1L) {
      throw new IllegalArgumentException("minAbsoluteDamage must be positive");
    }
    if (minValidHits < 1) {
      throw new IllegalArgumentException("minValidHits must be positive");
    }
    this.minShareBps = minShareBps;
    this.minAbsoluteDamage = minAbsoluteDamage;
    this.minValidHits = minValidHits;
  }

  public static L017AntiLeechEligibilityGate of(
      int minShareBps, long minAbsoluteDamage, int minValidHits) {
    return new L017AntiLeechEligibilityGate(minShareBps, minAbsoluteDamage, minValidHits);
  }

  public int minShareBps() {
    return minShareBps;
  }

  public long minAbsoluteDamage() {
    return minAbsoluteDamage;
  }

  public int minValidHits() {
    return minValidHits;
  }

  public long effectiveMinAbsoluteDamage(long maxHp) {
    if (maxHp <= 0L) {
      throw new IllegalArgumentException("maxHp must be positive");
    }
    long smallBossCap = Math.max(2L, maxHp / 100L);
    return Math.min(minAbsoluteDamage, smallBossCap);
  }

  public long shareDamageFloor(long maxHp) {
    if (maxHp <= 0L) {
      throw new IllegalArgumentException("maxHp must be positive");
    }
    long fullUnits = (maxHp / BPS_DENOMINATOR) * minShareBps;
    long remainder = ((maxHp % BPS_DENOMINATOR) * minShareBps) / BPS_DENOMINATOR;
    return fullUnits + remainder;
  }

  public long requiredDamage(long maxHp) {
    long absFloor = effectiveMinAbsoluteDamage(maxHp);
    long shareFloor = shareDamageFloor(maxHp);
    return Math.max(absFloor, shareFloor);
  }

  public EligibilityDecision evaluate(
      long maxHp, long totalDamage, int hitCount, boolean isFinisher) {
    if (maxHp <= 0L || totalDamage <= 0L || hitCount <= 0) {
      long reqDmg = maxHp > 0L ? requiredDamage(maxHp) : minAbsoluteDamage;
      return new EligibilityDecision(
          false, REASON_NO_CONTRIBUTION, WorldBossQueries.ERR_NO_CONTRIBUTION,
          reqDmg, Math.max(0L, totalDamage), minValidHits, Math.max(0, hitCount), false);
    }
    long reqDmg = requiredDamage(maxHp);
    if (totalDamage < reqDmg) {
      return new EligibilityDecision(
          false, REASON_INSUFFICIENT_CONTRIBUTION, ERR_INSUFFICIENT_CONTRIBUTION,
          reqDmg, totalDamage, minValidHits, hitCount, false);
    }
    boolean soloFinishExempt = isFinisher || totalDamage >= maxHp;
    if (hitCount < minValidHits && !soloFinishExempt) {
      return new EligibilityDecision(
          false, REASON_INSUFFICIENT_CONTRIBUTION, ERR_INSUFFICIENT_CONTRIBUTION,
          reqDmg, totalDamage, minValidHits, hitCount, false);
    }
    return new EligibilityDecision(
        true, REASON_ELIGIBLE, WorldBossQueries.RESULT_OK,
        reqDmg, totalDamage, minValidHits, hitCount, hitCount < minValidHits);
  }

  public static int mapClaimErrorCode(String reason) {
    if (reason == null) {
      return WorldBossQueries.ERR_INTERNAL;
    }
    return switch (reason) {
      case "claimed", REASON_ELIGIBLE -> WorldBossQueries.RESULT_OK;
      case "invalid_character" -> WorldBossQueries.ERR_INVALID_CHARACTER;
      case "not_found" -> WorldBossQueries.ERR_NOT_FOUND;
      case "not_finished" -> WorldBossQueries.ERR_NOT_FINISHED;
      case REASON_NO_CONTRIBUTION -> WorldBossQueries.ERR_NO_CONTRIBUTION;
      case "already_claimed" -> WorldBossQueries.ERR_ALREADY_CLAIMED;
      case "inventory_full" -> WorldBossQueries.ERR_INVENTORY_FULL;
      case "window_superseded" -> WorldBossQueries.ERR_WINDOW_SUPERSEDED;
      case "catalog_unavailable" -> WorldBossQueries.ERR_CATALOG_UNAVAILABLE;
      case REASON_INSUFFICIENT_CONTRIBUTION -> ERR_INSUFFICIENT_CONTRIBUTION;
      default -> WorldBossQueries.ERR_INTERNAL;
    };
  }
}
