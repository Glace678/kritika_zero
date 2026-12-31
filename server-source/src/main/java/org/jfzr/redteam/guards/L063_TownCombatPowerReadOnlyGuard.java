/* 【模块职责】纯只读城镇战力计算守卫，防止战力查询静默覆写会话已发布属性快照与修订游标。
 * 【上游入口与下游输出】供 TownCombatPowerSync.computeAuthoritativeCombatPower 委托调用；读取 PlayerStatusCalculator 与 StageCombatPowerCalculator，输出校验后的 OptionalLong。
 * 【线程模型与不变量】无状态纯只读；仅读取 session 既有快照用于 freshStatus 复用加速，严格不写 session.actorStatusValues 或 session.actorStatusPublishedRevision；异常值失败关闭返回 empty。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后编译 server-source 并运行 org.jfzr.redteam.fuzz.L063_EquipmentSwapStatFuzzTest 验证零副作用与 0.0 归零下发。
 */

package org.jfzr.redteam.guards;

import java.util.Map;
import java.util.OptionalLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.session.Session;

public final class L063_TownCombatPowerReadOnlyGuard {
  private L063_TownCombatPowerReadOnlyGuard() {}

  public static OptionalLong computePureCombatPower(
      Database db,
      PlayerStatusCalculator calc,
      Session session,
      String classCode,
      int level,
      EquipmentSnapshot snapshot) {
    if (db == null || calc == null || snapshot == null || level < 1) {
      return OptionalLong.empty();
    }
    String publishedRevision = null;
    Map<String, Double> sessionValues = Map.of();
    if (session != null) {
      publishedRevision = session.actorStatusPublishedRevision();
      Map<String, Double> currentValues = session.actorStatusValues();
      if (currentValues != null) {
        sessionValues = currentValues;
      }
    }
    PlayerStatusCalculator.Result fresh =
        calc.freshStatus(classCode, level, snapshot, publishedRevision, sessionValues);
    return calculateValidatedPower(db, classCode, level, fresh.values());
  }

  public static OptionalLong calculateValidatedPower(
      Database db, String classCode, int level, Map<String, Double> stats) {
    if (db == null || level < 1 || stats == null) {
      return OptionalLong.empty();
    }
    float amount =
        new StageCombatPowerCalculator(db).calculateAuthoritative(classCode, level, stats);
    return validateCombatPower(amount);
  }

  public static OptionalLong validateCombatPower(float amount) {
    if (!Float.isFinite(amount) || amount < 0.0F) {
      return OptionalLong.empty();
    }
    return OptionalLong.of((long) amount);
  }
}
