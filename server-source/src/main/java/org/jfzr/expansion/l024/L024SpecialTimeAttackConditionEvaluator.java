/* 【模块职责】只读消费 SpecialTimeAttackCatalog 规则与条件，执行 7 类特殊竞速任务匹配、等级区间校验与累计疲劳判定。
 * 【上游入口与下游输出】由 L024SpecialTimeAttackService 在事务内调用；输出不可变 EvaluationResult 供状态推进。
 * 【线程模型与不变量】无状态纯函数，线程安全；绝不信任客户端自报任务状态、时限或 StageTab，严格执行半开窗口。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更任一任务判定后运行 L024SpecialTimeAttackTest 校验全部 7 类条件与边界。
 */

package org.jfzr.expansion.l024;

import java.util.concurrent.TimeUnit;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Condition;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Mission;
import org.jfzr.world.stage.SpecialTimeAttackCatalog.Rule;
import org.jfzr.world.stage.StageGraph;

/**
 * Pure, read-only runtime evaluator for all 7 {@link Mission} types defined in
 * {@link org.jfzr.world.stage.SpecialTimeAttackCatalog}.
 */
public final class L024SpecialTimeAttackConditionEvaluator {

  /** Authoritative server-side gameplay event fed into the condition evaluator. */
  public record MissionEvent(
      Mission mission,
      int roleLevel,
      String stageId,
      String confirmedTab,
      int fatigueDelta,
      int actionCount,
      long eventTimeMs) {

    public MissionEvent {
      if (mission == null) {
        throw new IllegalArgumentException("mission is required");
      }
      if (roleLevel < 1) {
        throw new IllegalArgumentException("roleLevel must be >= 1");
      }
      if (fatigueDelta < 0) {
        throw new IllegalArgumentException("fatigueDelta must be >= 0");
      }
      if (actionCount < 0) {
        throw new IllegalArgumentException("actionCount must be >= 0");
      }
      stageId = stageId == null ? "" : stageId.strip();
      confirmedTab = confirmedTab == null ? "" : confirmedTab.strip();
    }

    public static MissionEvent startStage(
        int roleLevel, String stageId, String confirmedTab, long eventTimeMs) {
      return new MissionEvent(Mission.START_STAGE, roleLevel, stageId, confirmedTab, 0, 1, eventTimeMs);
    }

    public static MissionEvent startStage(
        int roleLevel, StageGraph stage, String confirmedTab, long eventTimeMs) {
      String id = stage == null ? "" : stage.id();
      return startStage(roleLevel, id, confirmedTab, eventTimeMs);
    }

    public static MissionEvent clearStage(
        int roleLevel, String stageId, String confirmedTab, int fatigueDelta, long eventTimeMs) {
      return new MissionEvent(
          Mission.CLEAR_STAGE, roleLevel, stageId, confirmedTab, fatigueDelta, 1, eventTimeMs);
    }

    public static MissionEvent clearStage(
        int roleLevel, StageGraph stage, String confirmedTab, int fatigueDelta, long eventTimeMs) {
      String id = stage == null ? "" : stage.id();
      return clearStage(roleLevel, id, confirmedTab, fatigueDelta, eventTimeMs);
    }

    public static MissionEvent fatigue(int roleLevel, int fatigueDelta, long eventTimeMs) {
      return new MissionEvent(Mission.FATIGUE, roleLevel, "", "", fatigueDelta, 1, eventTimeMs);
    }

    public static MissionEvent enhance(int roleLevel, long eventTimeMs) {
      return new MissionEvent(Mission.ENHANCE, roleLevel, "", "", 0, 1, eventTimeMs);
    }

    public static MissionEvent market(int roleLevel, long eventTimeMs) {
      return new MissionEvent(Mission.MARKET, roleLevel, "", "", 0, 1, eventTimeMs);
    }

    public static MissionEvent fishing(int roleLevel, long eventTimeMs) {
      return new MissionEvent(Mission.FISHING, roleLevel, "", "", 0, 1, eventTimeMs);
    }

    public static MissionEvent autoHunting(int roleLevel, long eventTimeMs) {
      return new MissionEvent(Mission.AUTOHUNTING, roleLevel, "", "", 0, 1, eventTimeMs);
    }
  }

  /** Deterministic evaluation outcome for one runtime gameplay event against a rule. */
  public record EvaluationResult(
      boolean matched, int nextSpentFatigue, boolean completed, String rejectReason) {

    public static EvaluationResult rejected(int currentSpentFatigue, String reason) {
      return new EvaluationResult(false, currentSpentFatigue, false, reason);
    }

    public static EvaluationResult accepted(int nextSpentFatigue, boolean completed) {
      return new EvaluationResult(true, nextSpentFatigue, completed, "");
    }
  }

  private L024SpecialTimeAttackConditionEvaluator() {}

  /** Evaluates a server-verified event against the rule's condition, level range, and time window. */
  public static EvaluationResult evaluate(
      Rule rule,
      int currentSpentFatigue,
      long startedAtMs,
      long endTimeMs,
      MissionEvent event) {
    if (rule == null || rule.condition() == null || event == null) {
      return EvaluationResult.rejected(currentSpentFatigue, "missing rule or event");
    }
    if (currentSpentFatigue < 0) {
      return EvaluationResult.rejected(0, "invalid negative spent fatigue");
    }
    Condition condition = rule.condition();
    String baseRejection = validateBaseGate(condition, startedAtMs, endTimeMs, event);
    if (baseRejection != null) {
      return EvaluationResult.rejected(currentSpentFatigue, baseRejection);
    }
    return switch (condition.mission()) {
      case START_STAGE, CLEAR_STAGE -> evaluateStageMission(condition, currentSpentFatigue, event);
      case FATIGUE -> evaluateFatigueMission(condition, currentSpentFatigue, event);
      case ENHANCE, MARKET, FISHING, AUTOHUNTING ->
          evaluateActivityMission(condition, currentSpentFatigue, event);
    };
  }

  private static String validateBaseGate(
      Condition condition, long startedAtMs, long endTimeMs, MissionEvent event) {
    if (event.mission() != condition.mission()) {
      return "mission type mismatch";
    }
    if (!condition.eligible(event.roleLevel())) {
      return "role level out of range";
    }
    if (event.eventTimeMs() < startedAtMs || event.eventTimeMs() >= endTimeMs) {
      return "outside active time window";
    }
    long elapsedMs = event.eventTimeMs() - startedAtMs;
    if (!condition.inWindow(TimeUnit.MILLISECONDS.toNanos(elapsedMs))) {
      return "exceeded rule limit hours";
    }
    return null;
  }

  private static EvaluationResult evaluateStageMission(
      Condition condition, int currentSpentFatigue, MissionEvent event) {
    if (condition.stages().isEmpty() && condition.tabs().isEmpty()) {
      return EvaluationResult.rejected(
          currentSpentFatigue, "stage and tab filters cannot both be empty");
    }
    if (event.stageId().isEmpty()) {
      return EvaluationResult.rejected(currentSpentFatigue, "missing stage id");
    }
    if (!condition.stages().isEmpty() && !condition.stages().contains(event.stageId())) {
      return EvaluationResult.rejected(currentSpentFatigue, "stage id not matched");
    }
    if (!condition.tabs().isEmpty() && !condition.tabs().contains(event.confirmedTab())) {
      return EvaluationResult.rejected(currentSpentFatigue, "confirmed stage tab not matched");
    }
    int nextFatigue = saturatingAdd(currentSpentFatigue, event.fatigueDelta());
    boolean completed = condition.spentFatigue() <= 0 || nextFatigue >= condition.spentFatigue();
    return EvaluationResult.accepted(nextFatigue, completed);
  }

  private static EvaluationResult evaluateFatigueMission(
      Condition condition, int currentSpentFatigue, MissionEvent event) {
    if (condition.spentFatigue() <= 0) {
      return EvaluationResult.rejected(
          currentSpentFatigue, "fatigue condition threshold must be positive");
    }
    if (event.fatigueDelta() <= 0) {
      return EvaluationResult.rejected(currentSpentFatigue, "fatigue delta must be positive");
    }
    int nextFatigue = saturatingAdd(currentSpentFatigue, event.fatigueDelta());
    return EvaluationResult.accepted(nextFatigue, nextFatigue >= condition.spentFatigue());
  }

  private static EvaluationResult evaluateActivityMission(
      Condition condition, int currentSpentFatigue, MissionEvent event) {
    if (event.actionCount() < 1) {
      return EvaluationResult.rejected(currentSpentFatigue, "activity action count must be >= 1");
    }
    int nextFatigue = saturatingAdd(currentSpentFatigue, event.fatigueDelta());
    boolean completed = condition.spentFatigue() <= 0 || nextFatigue >= condition.spentFatigue();
    return EvaluationResult.accepted(nextFatigue, completed);
  }

  private static int saturatingAdd(int current, int delta) {
    long sum = (long) current + (long) delta;
    return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
  }
}
