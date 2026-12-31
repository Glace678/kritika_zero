// 【模块职责】提供过场派发场景判定、单人副本回退 runKey 构造与剧本台词时长估算。
// 【上游入口与下游输出】L018CutsceneLockManager_PR869 调用；只读读取 Session、DispatchCue 与已核验剧本台词。
// 【线程模型与不变量】无状态纯函数；回退键固定格式 solo:<stageId>:<sectorId>，估算时长严格不超过上限。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 L018CutsceneLockTest 与 server-source/build.py。

package org.jfzr.expansion.l018;

import java.util.List;
import org.jfzr.session.Session;
import org.jfzr.world.quest.QuestCinematicDispatcher;
import org.jfzr.world.quest.QuestCinematics;

final class L018CutsceneDispatchSupport {
  private L018CutsceneDispatchSupport() {}

  static boolean isCombatScene(Session session, QuestCinematicDispatcher.DispatchCue cue) {
    if (session == null || cue == null) {
      return false;
    }
    return !session.villageEntry() || L018CueQueueManager.isCombatPhase(cue.phase());
  }

  static String resolveRunKey(Session session) {
    if (session == null) {
      return "";
    }
    String runId = session.dungeonRunId();
    if (runId != null && !runId.isBlank()) {
      return runId;
    }
    String stageId = firstNonBlank(session.currentStage(), "unknown");
    String roomSector =
        session.stageRoom() != null && session.stageRoom().combat() != null
            ? session.stageRoom().combat().currentSector()
            : null;
    String sectorId =
        firstNonBlank(session.combatSector(), roomSector, session.entrySector(), "default");
    return "solo:" + stageId + ":" + sectorId;
  }

  static long estimateAuthoredDurationMs(
      List<QuestCinematics.Line> lines, long maxHardTimeoutMs) {
    if (lines == null || lines.isEmpty()) {
      return 0L;
    }
    long totalMs = 0L;
    for (QuestCinematics.Line line : lines) {
      if (line == null) {
        continue;
      }
      long lineMs = Math.max(0L, Math.round(line.seconds() * 1000.0));
      if (lineMs >= maxHardTimeoutMs - totalMs) {
        return maxHardTimeoutMs;
      }
      totalMs += lineMs;
    }
    return totalMs;
  }

  static List<QuestCinematics.Line> defaultScriptLines(String scriptId) {
    return L018CinematicVariantDispatcher.shared()
        .flatMap(dispatcher -> dispatcher.verifiedLines(scriptId))
        .orElse(List.of());
  }

  private static String firstNonBlank(String... candidates) {
    for (String value : candidates) {
      if (value != null && !value.isBlank()) {
        return value;
      }
    }
    return "";
  }
}
