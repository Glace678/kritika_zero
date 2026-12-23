// 【模块职责】处理普通副本的大厅、排位查询、角色准备与地图进度请求。
// 【上游入口与下游输出】P12CombatStageService 在原分派位置调用，返回现有字段并保存已有进度。
// 【线程模型与不变量】沿用当前角色的 DAO 与会话，不创建新路由或变更权限。
// 【安全修改指南（供人类与轻量 AI 阅读）】回归正常准备状态和地图计数的落盘；后台权限、封禁与调试入口不在本模块。

package org.jfzr.feature;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import static org.jfzr.feature.P12CombatStageService.OP_ADD_ACTION_COMMAND;
import static org.jfzr.feature.P12CombatStageService.OP_AVAILABLE_START_STAGE;
import static org.jfzr.feature.P12CombatStageService.OP_INTRUSION_NPC_POP;
import static org.jfzr.feature.P12CombatStageService.OP_JOIN_TEST_STAGE;
import static org.jfzr.feature.P12CombatStageService.OP_JOIN_TEST_VILLAGE;
import static org.jfzr.feature.P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT;
import static org.jfzr.feature.P12CombatStageService.OP_NPC_HUNTING_END;
import static org.jfzr.feature.P12CombatStageService.OP_RENEW_NPC_SUMMON;
import static org.jfzr.feature.P12CombatStageService.OP_RENEW_PRACTICE;
import static org.jfzr.feature.P12CombatStageService.OP_REQUEST_ARENA_CLEAR_COUNT;
import static org.jfzr.feature.P12CombatStageService.OP_REQUEST_ARENA_INFO;
import static org.jfzr.feature.P12CombatStageService.OP_REQUEST_GRADED_REWARD;
import static org.jfzr.feature.P12CombatStageService.OP_REQUEST_RECHALLENGE;
import static org.jfzr.feature.P12CombatStageService.OP_REQUEST_ROLE_SELECT;
import static org.jfzr.feature.P12CombatStageService.OP_ROLE_CHANGE_READY;
import static org.jfzr.feature.P12CombatStageService.OP_ROLE_COMBAT_CANCEL;
import static org.jfzr.feature.P12CombatStageService.OP_ROLE_COMBAT_SELECT;
import static org.jfzr.feature.P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY;
import static org.jfzr.feature.P12CombatStageService.OP_STAGE_RESTART_READY;
import static org.jfzr.feature.P12CombatStageService.OP_START_EVENT_STAGE;
import static org.jfzr.feature.P12CombatStageService.OP_TELEPORT_GUIDE_POPUP;
import static org.jfzr.feature.P12CombatStageService.OP_TRANSFORM_MONSTER;
import static org.jfzr.feature.P12CombatStageService.OP_WATCH_STAGE;
import static org.jfzr.feature.P12CombatStageService.S2C_SECTOR_EVENT_START;
import static org.jfzr.feature.P12CombatStageService.nextWideStringOffset;
import static org.jfzr.feature.P12CombatStageService.readInt;
import static org.jfzr.feature.P12CombatStageService.safeAccount;
import static org.jfzr.feature.P12CombatStageService.tryReadWideString;
import static org.jfzr.feature.P12CombatStageService.tryReadWideStringAt;

final class StageVisitRequests {
  private StageVisitRequests() {}

  static boolean handleStageArenaAndRank(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Map<String, Object> overrides) {
    String playerName = safeAccount(clientSession);
    if (opcode == OP_REQUEST_ARENA_INFO) {
      int cleared = stateDao.loadProgressionLevel(characterId, "arena_clear_floor", 1);
      overrides.put("LastSectorClearTime", 45L);
      overrides.put("ClearFloorNumber", (long) cleared);
      overrides.put("StartedFloorNumber", 1L);
      overrides.put("OneTimeRewardSectorWhenStarted", 1L);
      overrides.put("OneTimeRewardSector", (long) cleared);
      overrides.put("NeedNewArenaInfo", false);
      return true;
    }
    if (opcode == OP_REQUEST_ARENA_CLEAR_COUNT) {
      int clears = stateDao.loadProgressionLevel(characterId, "arena_clear_count", 1);
      overrides.put("ClearCount", (long) clears);
      return true;
    }
    if (org.jfzr.pvp.RankingPersistenceService.supportsStageRank(opcode)) {
      org.jfzr.pvp.RankingPersistenceService.handleStageRank(
          stateDao, characterId, clientSession, opcode, overrides);
      return true;
    }
    return false;
  }

  static boolean handleStageRoleAndReady(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    int serial = clientSession.playerSerial();
    if (opcode == OP_AVAILABLE_START_STAGE) {
      overrides.put("PlayerId", safeAccount(clientSession));
      return true;
    }
    if (opcode == OP_ROLE_CHANGE_READY) {
      boolean ready = packet.bodyLength() < 1 || (packet.body()[0] & 0xFF) != 0;
      overrides.put("ActorSerial", serial);
      overrides.put("IsReady", ready);
      stateDao.upsertProgressionState(
          characterId, "role_change_ready", Boolean.toString(ready), ready ? 1 : 0);
      return true;
    }
    if (opcode == OP_STAGE_RESTART_READY) {
      int state = packet.bodyLength() >= 4 ? readInt(packet.body(), 0) : 1;
      overrides.put("ReadyPlayerSerial", serial);
      overrides.put("ReadyState", state);
      stateDao.upsertProgressionState(characterId, "stage_restart_ready", "READY", state);
      return true;
    }
    if (opcode == OP_ROLE_COMBAT_SELECT) {
      byte[] body = packet.body();
      String stageId = tryReadWideStringAt(body, 0);
      String safeStage = stageId.isEmpty() ? "Ep01Stage01" : stageId;
      int diffOffset = nextWideStringOffset(body, 0);
      int difficulty =
          diffOffset > 0 && diffOffset + 4 <= body.length ? readInt(body, diffOffset) : 1;
      overrides.put("StageId", safeStage);
      overrides.put("DifficultyType", difficulty);
      stateDao.upsertProgressionState(characterId, "role_combat_stage", safeStage, difficulty);
      return true;
    }
    if (opcode == OP_ROLE_COMBAT_CANCEL) {
      stateDao.upsertProgressionState(characterId, "role_combat_stage", "", 0);
      return true;
    }
    if (opcode == OP_REQUEST_ROLE_SELECT) {
      int roleType = packet.bodyLength() >= 4 ? readInt(packet.body(), 0) : 1;
      overrides.put("RoleType", roleType);
      overrides.put("ActorSerial", serial);
      stateDao.upsertProgressionState(characterId, "selected_role_type", "SELECTED", roleType);
      return true;
    }
    return false;
  }

  static void handleStageMisc(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_SELECT_CHAOS_DIFFICULTY && packet.bodyLength() >= 4) {
      int difficulty = readInt(packet.body(), 0);
      stateDao.putPreference(characterId, "chaos_tower_difficulty", Integer.toString(difficulty));
      stateDao.upsertProgressionState(
          characterId, "chaos_tower_difficulty", Integer.toString(difficulty), difficulty);
      return;
    }
    if (opcode == OP_START_EVENT_STAGE) {
      overrides.put("IsValidationPass", true);
      stateDao.incrementProgressionLevel(characterId, "event_stage_runs", "STARTED", 1);
      return;
    }
    if (opcode == OP_REQUEST_GRADED_REWARD) {
      int sectors = stateDao.incrementProgressionLevel(characterId, "arena_clear_floor", "CLEAR", 1);
      stateDao.incrementProgressionLevel(characterId, "arena_clear_count", "CLEAR", 1);
      overrides.put("MvpPlayerId", safeAccount(clientSession));
      overrides.put("MvpPlayerClass", 1);
      overrides.put("ClearedSectorCount", (long) sectors);
      return;
    }
    if (opcode == OP_ADD_ACTION_COMMAND) {
      String command = tryReadWideString(packet.body());
      overrides.put("ActorSerial", clientSession.playerSerial());
      overrides.put("CommandId", command.isEmpty() ? "DEFAULT_CMD" : command);
      return;
    }
    if (opcode == OP_WATCH_STAGE) {
      overrides.put("StageHash", 1);
      overrides.put("SectorId", "Sector01");
      overrides.put("Difficulty", 1);
      overrides.put("SelectedRouteIndex", 0);
      overrides.put("IsPvp", false);
      overrides.put("RoomNumber", 1L);
      return;
    }
    if (opcode == OP_TRANSFORM_MONSTER) {
      overrides.put("IsValiationPass", true);
      overrides.put("IsMovePosition", false);
      overrides.put("NpcId", "Monster_Default");
      return;
    }
    handleStageNavigationAndCounters(stateDao, characterId, opcode, packet, overrides);
  }

  static void handleStageNavigationAndCounters(
      P12WaveStateDao stateDao,
      int characterId,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_JOIN_TEST_VILLAGE) {
      String target = tryReadWideStringAt(packet.body(), 0);
      stateDao.upsertProgressionState(
          characterId, "last_test_village", target.isEmpty() ? "Village01" : target, 1);
      return;
    }
    if (opcode == OP_JOIN_TEST_STAGE) {
      byte[] body = packet.body();
      int stageHash = body.length >= 4 ? readInt(body, 0) : 0;
      String sectorId = tryReadWideStringAt(body, 4);
      int diffOff = nextWideStringOffset(body, 4);
      int difficulty = diffOff > 0 && diffOff + 4 <= body.length ? readInt(body, diffOff) : 1;
      String label = sectorId.isEmpty() ? "Stage_" + stageHash : sectorId;
      stateDao.upsertProgressionState(characterId, "last_test_stage", label, difficulty);
      return;
    }
    if (opcode == OP_REQUEST_RECHALLENGE || opcode == OP_TELEPORT_GUIDE_POPUP) {
      stateDao.incrementProgressionLevel(characterId, "stage_rechallenges", "OK", 1);
      return;
    }
    if (opcode == OP_LIST_ACCOUNT_STAGE_LIMIT) {
      overrides.put("Index", 1L);
      return;
    }
    if (opcode == OP_NPC_HUNTING_END) {
      overrides.put("EndType", 0);
      stateDao.incrementProgressionLevel(characterId, "npc_hunting_clears", "DONE", 1);
      return;
    }
    if (opcode == OP_INTRUSION_NPC_POP
        || opcode == OP_RENEW_NPC_SUMMON
        || opcode == OP_RENEW_PRACTICE) {
      stateDao.incrementProgressionLevel(
          characterId, "stage_event_" + Integer.toHexString(opcode), "OK", 1);
    }
  }

  static Packet buildSectorEventPush(int eventHash, int state) {
    if (!P12BinaryWireCodec.supportsS2c(S2C_SECTOR_EVENT_START)) {
      return null;
    }
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("EventHash", eventHash);
    values.put("State", state);
    return P12BinaryWireCodec.encodeS2c(S2C_SECTOR_EVENT_START, values);
  }
}
