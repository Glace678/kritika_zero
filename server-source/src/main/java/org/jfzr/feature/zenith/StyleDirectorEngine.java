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
  public enum StyleRank { D, C, B, A, S, SS, SSS }

  public enum SdfShape { CIRCLE, RING, CONE, LINE }

  public record StyleReport(
      double shannonEntropyBits, double score, StyleRank rank, int distinctSkills) {}

  public record TelegraphHazard(
      SdfShape shape,
      double originX,
      double originZ,
      double dirX,
      double dirZ,
      double outerRadius,
      double innerRadius,
      double halfAngleRad) {}

  public StyleReport evaluateStyle(
      List<Integer> recentSkillIds, int perfectParries, int perfectEvades, int superArmorBreaks) {
    if (recentSkillIds.isEmpty()) {
      return new StyleReport(0.0, 0.0, StyleRank.D, 0);
    }
    Map<Integer, Integer> counts = new HashMap<>();
    for (int id : recentSkillIds) {
      counts.merge(id, 1, Integer::sum);
    }
    double n = recentSkillIds.size();
    double entropy = 0.0;
    for (int c : counts.values()) {
      double p = c / n;
      entropy -= p * (Math.log(p) / Math.log(2.0));
    }
    double diversityScore = entropy * 30.0 + Math.min(20.0, recentSkillIds.size() * 1.5);
    double bonus = Math.max(0, perfectParries) * 14.0
        + Math.max(0, perfectEvades) * 10.0
        + Math.max(0, superArmorBreaks) * 12.0;
    double spamPenalty = counts.size() == 1 && recentSkillIds.size() >= 3 ? 0.35 : 1.0;
    double score = Math.min(100.0, (diversityScore + bonus) * spamPenalty);
    return new StyleReport(entropy, score, rankForScore(score), counts.size());
  }

  public double evaluateSdfDistance(TelegraphHazard h, double px, double pz) {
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
        yield Math.max(dist - h.outerRadius(), angle > h.halfAngleRad() ? angDist : -Math.min(dist, h.outerRadius() - dist));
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
