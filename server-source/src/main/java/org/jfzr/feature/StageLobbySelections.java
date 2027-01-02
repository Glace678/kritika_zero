// 【模块职责】处理战斗角色选择、混沌难度以及每轮掷骰。
// 【上游入口与下游输出】由 StageLobbyStateStore 与现役玩法调用，保留原有协议字段。
// 【线程模型与不变量】先校验原配置；同轮已经保存的骰点保持不变。
// 【安全修改指南】用原舞台玩法回归与真实 SQLite 的回滚、重开结果验证。

package org.jfzr.feature;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.NavigableSet;
import org.jfzr.combat.ChaosTowerPlanFiles;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import static org.jfzr.feature.StageLobbyScenes.isValidStageDifficulty;
import static org.jfzr.feature.StageLobbyScenes.isValidStageId;
import static org.jfzr.feature.StageLobbyStateStore.MAX_CHAOS_DIFFICULTY;
import static org.jfzr.feature.StageLobbyStateStore.log;
import static org.jfzr.feature.StageLobbyStateStore.now;
import static org.jfzr.feature.StageLobbyTables.ensureSchema;

final class StageLobbySelections {
  private StageLobbySelections() {}

  private static final SecureRandom DICE_RNG = new SecureRandom();
  private record DiceOutcome(boolean accepted, int rollValue) {}
  static void handleRoleCombatSelect(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    String stageId = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    int diffOffset = P12WireDecoders.nextWideStringOffset(body, 0);
    int difficulty =
        diffOffset > 0 && diffOffset + 4 <= body.length ? P12WireDecoders.readIntAt(body, diffOffset) : 1;
    if (dao == null || characterId <= 0 || !isValidStageId(stageId) || !isValidStageDifficulty(difficulty)) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    boolean readyLocked = dao.loadProgressionLevel(characterId, "role_change_ready", 0) != 0;
    if (readyLocked) {
      rejectRoleCombatSelect(overrides);
      return;
    }
    dao.upsertProgressionState(characterId, "role_combat_stage", stageId, difficulty);
    overrides.put("Result", 0);
    overrides.put("StageId", stageId);
    overrides.put("DifficultyType", difficulty);
  }
  static void handleRoleCombatCancel(
      P12WaveStateDao dao, int characterId, Map<String, Object> overrides) {
    if (dao == null || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    String selected = dao.loadProgressionValue(characterId, "role_combat_stage", "");
    if (selected == null || selected.isBlank()) {
      overrides.put("Result", 1);
      return;
    }
    dao.upsertProgressionState(characterId, "role_combat_stage", "", 0);
    dao.upsertProgressionState(characterId, "role_change_ready", "false", 0);
    overrides.put("Result", 0);
  }

  static void handleSelectChaosDifficulty(
      P12WaveStateDao dao, int characterId, Packet packet) {
    if (dao == null || characterId <= 0 || packet == null || packet.bodyLength() < 4) {
      return;
    }
    int difficulty = P12WireDecoders.readIntAt(packet.body(), 0);
    NavigableSet<Integer> configured = ChaosTowerPlanFiles.validDifficulties();
    int minDifficulty = configured.isEmpty() ? 1 : configured.first();
    int maxDifficulty = configured.isEmpty() ? MAX_CHAOS_DIFFICULTY : configured.last();
    if (configured.isEmpty()) {
      log.warn(
          "[chaos-tower] Using fallback difficulty range [1..{}] because ChaosTowerInfo_CN.xml is unavailable",
          MAX_CHAOS_DIFFICULTY);
      if (difficulty < 1 || difficulty > MAX_CHAOS_DIFFICULTY) {
        return;
      }
    } else if (!configured.contains(difficulty)) {
      return;
    }
    int maxUnlocked =
        dao.loadProgressionLevel(characterId, "chaos_tower_max_difficulty", minDifficulty);
    int clampedCap =
        Math.clamp(maxUnlocked <= 0 ? minDifficulty : maxUnlocked, minDifficulty, maxDifficulty);
    if (difficulty > clampedCap) {
      return;
    }
    String label = Integer.toString(difficulty);
    dao.putPreference(characterId, "chaos_tower_difficulty", label);
    dao.upsertProgressionState(characterId, "chaos_tower_difficulty", label, difficulty);
  }

  static void handleRollDice(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    if (dao == null || characterId <= 0) {
      overrides.put("Result", 1);
      overrides.put("RandomNumber", 0);
      return;
    }
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    int roundId = body.length >= 4 ? P12WireDecoders.readIntAt(body, 0) : 0;
    if (roundId <= 0) {
      overrides.put("Result", 1);
      overrides.put("RandomNumber", 0);
      return;
    }
    int candidate = 1 + DICE_RNG.nextInt(100);
    long now = System.currentTimeMillis();
    DiceOutcome outcome = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      return recordRoundDiceAtomic(conn, characterId, roundId, candidate, now);
    });
    overrides.put("Result", outcome.accepted() ? 0 : 1);
    overrides.put("RandomNumber", outcome.rollValue());
    if (outcome.accepted()) {
      dao.putPreference(characterId, "last_dice_roll", Integer.toString(outcome.rollValue()));
    }
  }
  private static DiceOutcome recordRoundDiceAtomic(
      Connection conn, int characterId, int roundId, int candidate, long now) throws SQLException {
    String insertSql =
        "INSERT OR IGNORE INTO g12_dice_roll_log (character_id, round_id, roll_value, rolled_at) "
            + "VALUES (?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(insertSql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      ps.setInt(3, candidate);
      ps.setLong(4, now);
      if (ps.executeUpdate() == 1) {
        return new DiceOutcome(true, candidate);
      }
    }
    String querySql =
        "SELECT roll_value FROM g12_dice_roll_log WHERE character_id = ? AND round_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(querySql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        int existing = rs.next() ? rs.getInt(1) : 0;
        return new DiceOutcome(false, existing);
      }
    }
  }
  private static void rejectRoleCombatSelect(Map<String, Object> overrides) {
    overrides.put("Result", 1);
    overrides.put("StageId", "");
    overrides.put("DifficultyType", 0);
  }
}
