/* 【模块职责】香农熵连招评价导演（D~SSS 级反复读评分）与 3D 程序化 SDF 地面红圈预警求值器。
 * 【上游入口与下游输出】接收技能序列与完美闪避/破霸事件，输出熵值与评定等级；求值点到预警区精确有向距离。
 * 【线程模型与不变量】无状态纯数学引擎，线程安全；单一技能复读熵恒为 0，多样连招单调抬升分数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】SDF 负值表示身处危险区内部，零值位于边界，正值为安全逃生距。
 */

package org.jfzr.feature.zenith;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class StyleDirectorEngine {
  public static final double MIN_SCORE = 0.0;
  public static final double MAX_SCORE = 100.0;
  public static final long DECAY_GRACE_MS = 1500L;
  public static final double DECAY_POINTS_PER_SEC = 12.0;

  public enum StyleRank { D, C, B, A, S, SS, SSS }

  public enum SdfShape { CIRCLE, RING, CONE, LINE }

  public record
      StyleReport(double shannonEntropyBits, double score, StyleRank rank, int distinctSkills) {}

  public record TelegraphHazard(SdfShape shape, double originX, double originZ, double dirX,
      double dirZ, double outerRadius, double innerRadius, double halfAngleRad) {}

  public StyleReport evaluateStyle(
      List<Integer> recentSkillIds, int perfectParries, int perfectEvades, int superArmorBreaks) {
    if (recentSkillIds == null || recentSkillIds.isEmpty()) {
      return new StyleReport(0.0, MIN_SCORE, StyleRank.D, 0);
    }
    Map<Integer, Integer> counts = new HashMap<>();
    int validCount = 0;
    for (Integer id : recentSkillIds) {
      if (id != null) {
        counts.merge(id, 1, Integer::sum);
        validCount++;
      }
    }
    if (validCount == 0) {
      return new StyleReport(0.0, MIN_SCORE, StyleRank.D, 0);
    }
    double n = validCount;
    double entropy = 0.0;
    for (int c : counts.values()) {
      double p = c / n;
      entropy -= p * (Math.log(p) / Math.log(2.0));
    }
    double diversityScore = entropy * 30.0 + Math.min(20.0, validCount * 1.5);
    double bonus = Math.clamp(perfectParries, 0, 100) * 14.0
        + Math.clamp(perfectEvades, 0, 100) * 10.0
        + Math.clamp(superArmorBreaks, 0, 100) * 12.0;
    double spamPenalty = counts.size() == 1 && validCount >= 3 ? 0.35 : 1.0;
    double score = Math.clamp((diversityScore + bonus) * spamPenalty, MIN_SCORE, MAX_SCORE);
    return new StyleReport(entropy, score, rankForScore(score), counts.size());
  }

  public StyleReport evaluateStyle(
      List<Integer> recentSkillIds,
      int perfectParries,
      int perfectEvades,
      int superArmorBreaks,
      long elapsedIdleMs) {
    return applyDecay(
        evaluateStyle(recentSkillIds, perfectParries, perfectEvades, superArmorBreaks),
        elapsedIdleMs);
  }

  public StyleReport applyDecay(StyleReport current, long elapsedIdleMs) {
    if (current == null) {
      return new StyleReport(0.0, MIN_SCORE, StyleRank.D, 0);
    }
    double clamped = Double.isFinite(current.score())
        ? Math.clamp(current.score(), MIN_SCORE, MAX_SCORE)
        : MIN_SCORE;
    if (elapsedIdleMs <= DECAY_GRACE_MS) {
      return new StyleReport(
          current.shannonEntropyBits(), clamped, rankForScore(clamped), current.distinctSkills());
    }
    double decaySec = (elapsedIdleMs - DECAY_GRACE_MS) / 1000.0;
    double nextScore = Math.clamp(clamped - decaySec * DECAY_POINTS_PER_SEC, MIN_SCORE, MAX_SCORE);
    return new StyleReport(
        current.shannonEntropyBits(), nextScore, rankForScore(nextScore), current.distinctSkills());
  }

  public StyleReport applyDamagePenalty(StyleReport current, double penaltyPoints) {
    if (current == null) {
      return new StyleReport(0.0, MIN_SCORE, StyleRank.D, 0);
    }
    double base = Double.isFinite(current.score())
        ? Math.clamp(current.score(), MIN_SCORE, MAX_SCORE)
        : MIN_SCORE;
    double deduction = Double.isFinite(penaltyPoints) ? Math.max(0.0, penaltyPoints) : 0.0;
    double nextScore = Math.clamp(base - deduction, MIN_SCORE, MAX_SCORE);
    return new StyleReport(
        current.shannonEntropyBits(), nextScore, rankForScore(nextScore), current.distinctSkills());
  }

  public double evaluateSdfDistance(TelegraphHazard h, double px, double pz) {
    validateHazard(h, px, pz);
    double dx = px - h.originX();
    double dz = pz - h.originZ();
    double dist = Math.hypot(dx, dz);
    return switch (h.shape()) {
      case CIRCLE -> dist - h.outerRadius();
      case RING -> Math.max(dist - h.outerRadius(), h.innerRadius() - dist);
      case CONE -> {
        double dirLen = Math.max(1e-9, Math.hypot(h.dirX(), h.dirZ()));
        double ux = h.dirX() / dirLen;
        double uz = h.dirZ() / dirLen;
        double along = dx * ux + dz * uz;
        double perp = Math.abs(-dx * uz + dz * ux);
        double angle = Math.atan2(perp, along);
        double angDist = dist * Math.sin(Math.max(0.0, angle - h.halfAngleRad()));
        yield Math.max(dist - h.outerRadius(),
            angle > h.halfAngleRad() ? angDist : -Math.min(dist, h.outerRadius() - dist));
      }
      case LINE -> {
        double dirLen = Math.max(1e-9, Math.hypot(h.dirX(), h.dirZ()));
        double ux = h.dirX() / dirLen;
        double uz = h.dirZ() / dirLen;
        double t = Math.max(0.0, Math.min(h.outerRadius(), dx * ux + dz * uz));
        yield Math.hypot(dx - ux * t, dz - uz * t) - h.innerRadius();
      }
    };
  }

  private static void validateHazard(TelegraphHazard h, double px, double pz) {
    if (h == null || h.shape() == null) {
      throw new IllegalArgumentException("TelegraphHazard and shape must not be null");
    }
    if (!Double.isFinite(px)
        || !Double.isFinite(pz)
        || !Double.isFinite(h.originX())
        || !Double.isFinite(h.originZ())
        || !Double.isFinite(h.dirX())
        || !Double.isFinite(h.dirZ())
        || !Double.isFinite(h.outerRadius())
        || !Double.isFinite(h.innerRadius())
        || !Double.isFinite(h.halfAngleRad())) {
      throw new IllegalArgumentException("TelegraphHazard parameters and point must be finite");
    }
    if (h.outerRadius() < 0.0 || h.innerRadius() < 0.0) {
      throw new IllegalArgumentException("TelegraphHazard radii must be non-negative");
    }
  }

  private static StyleRank rankForScore(double s) {
    if (s >= 92.0) {
      return StyleRank.SSS;
    }
    if (s >= 80.0) {
      return StyleRank.SS;
    }
    if (s >= 68.0) {
      return StyleRank.S;
    }
    if (s >= 54.0) {
      return StyleRank.A;
    }
    if (s >= 38.0) {
      return StyleRank.B;
    }
    if (s >= 20.0) {
      return StyleRank.C;
    }
    return StyleRank.D;
  }
}
