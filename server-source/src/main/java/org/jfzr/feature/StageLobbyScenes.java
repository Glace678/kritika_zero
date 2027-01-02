// 【模块职责】识别城镇、副本与原战斗会话，计算稳定的场次键。
// 【上游入口与下游输出】由 StageLobbyStateStore 与现役玩法调用，保留原有协议字段。
// 【线程模型与不变量】只在原场景和事件循环允许时读取变动中的战斗状态。
// 【安全修改指南】用原舞台玩法回归与真实 SQLite 的回滚、重开结果验证。

package org.jfzr.feature;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

final class StageLobbyScenes {
  private StageLobbyScenes() {}

  static String resolveStageContext(
      P12WaveStateDao dao, int characterId, Session clientSession) {
    if (isInCombatDungeon(clientSession)) {
      return clientSession.currentStage().trim();
    }
    if (dao == null || characterId <= 0) {
      return "";
    }
    String selected = dao.loadProgressionValue(characterId, "role_combat_stage", "").trim();
    return isValidStageId(selected) ? selected : "";
  }

  static boolean hasSelectedCombatStage(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return false;
    }
    return isValidStageId(dao.loadProgressionValue(characterId, "role_combat_stage", "").trim());
  }
  static boolean isOnlineSession(Session session) {
    return session != null && session.channel() != null;
  }

  static boolean isValidStageDifficulty(int difficulty) {
    if (difficulty >= 1 && difficulty <= 9) {
      return true;
    }
    if (difficulty >= 100 && difficulty <= 110) {
      return true;
    }
    return difficulty >= 1000 && difficulty <= 1010;
  }
  static boolean canShowTeleportGuidePopup(Session session) {
    if (session == null || session.isRevoked()) {
      return false;
    }
    if (session.channel() != null) {
      return session.channel().isActive() && isInTownScene(session);
    }
    return !isInCombatDungeon(session);
  }

  static String resolveTeleportGuideContext(Session session) {
    if (session != null && session.currentStage() != null && !session.currentStage().isBlank()) {
      return session.currentStage().trim();
    }
    return "TOWN_GUIDE";
  }
  static boolean isCombatReadable(Session session) {
    if (session == null || session.stageRoom() == null || session.stageRoom().combat() == null) {
      return false;
    }
    var channel = session.channel();
    return channel == null || (channel.isRegistered() && channel.eventLoop().inEventLoop());
  }

  static List<Integer> collectAliveCombatSerials(Session session) {
    if (!isCombatReadable(session)) {
      return List.of();
    }
    StageCombatState combat = session.stageRoom().combat();
    int playerSerial = session.playerSerial();
    LinkedHashSet<Integer> result = new LinkedHashSet<>();
    for (int serial : combat.aliveSerials()) {
      if (serial > 0 && serial != playerSerial) {
        result.add(serial);
      }
    }
    for (Integer serial : combat.monsterSerials().keySet()) {
      if (serial != null && serial > 0 && serial != playerSerial && combat.monsterHp(serial) > 0.0) {
        result.add(serial);
      }
    }
    return List.copyOf(result);
  }
  static String resolveStageRunKey(Session session) {
    String runId = session == null ? null : session.dungeonRunId();
    if (runId != null && !runId.isBlank()) {
      return runId.trim();
    }
    String stage = session == null || session.currentStage() == null ? "" : session.currentStage().trim();
    long generation = isCombatReadable(session) ? session.stageRoom().combat().sectorEntryGeneration() : 0L;
    return stage + "#" + generation;
  }
  static boolean isInTownScene(Session session) {
    return session != null && isTownStageName(session.currentStage());
  }

  private static boolean isTownStageName(String stage) {
    if (stage == null || stage.isBlank()) {
      return false;
    }
    String trimmed = stage.trim();
    if (!isValidStageId(trimmed)) {
      return false;
    }
    String lower = trimmed.toLowerCase(Locale.ROOT);
    if (hasNonTownStageKeyword(lower)) {
      return false;
    }
    return lower.contains("village") || lower.contains("town") || lower.contains("lobby");
  }

  private static boolean hasNonTownStageKeyword(String lowerStage) {
    return lowerStage.contains("stage")
        || lowerStage.contains("dungeon")
        || lowerStage.contains("arena")
        || lowerStage.contains("raid")
        || lowerStage.contains("wave")
        || lowerStage.contains("boss")
        || lowerStage.contains("pvp")
        || lowerStage.contains("tower")
        || lowerStage.contains("chaos")
        || lowerStage.contains("event")
        || lowerStage.contains("sector");
  }

  static boolean isInCombatDungeon(Session session) {
    if (session == null) {
      return false;
    }
    String stage = session.currentStage();
    if (stage == null || stage.isBlank()) {
      return false;
    }
    return !isTownStageName(stage);
  }

  static boolean isValidStageId(String stageId) {
    if (stageId == null || stageId.isEmpty() || stageId.length() > 64) {
      return false;
    }
    for (int i = 0; i < stageId.length(); i++) {
      char ch = stageId.charAt(i);
      boolean ok = Character.isLetterOrDigit(ch) || ch == '_' || ch == '-' || ch == '.';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  static long parseNonNegativeLong(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0L;
    }
    try {
      long value = Long.parseLong(raw.trim());
      return Math.max(0L, value);
    } catch (NumberFormatException ignored) {
      return 0L;
    }
  }
}
