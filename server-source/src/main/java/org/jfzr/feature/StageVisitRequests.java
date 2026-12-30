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
import static org.jfzr.feature.P12CombatStageService.safeAccount;
import static org.jfzr.feature.P12WireDecoders.nextWideStringOffset;
import static org.jfzr.feature.P12WireDecoders.readIntAt;
import static org.jfzr.feature.P12WireDecoders.tryReadWideString;
import static org.jfzr.feature.P12WireDecoders.tryReadWideStringAt;

final class StageVisitRequests {
  static final String ALLOW_TEST_STAGE_COMMANDS_PROP = "jfzr.stage.allowTestCommands";
  private static final int MAX_ACTION_COMMAND_LEN = 64;

  private StageVisitRequests() {}

  static boolean handleStageArenaAndRank(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_REQUEST_ARENA_INFO) {
      StageG12LifecycleBridge.syncPendingClearsForCharacter(stateDao, characterId, clientSession);
      StageRankingStore.handleArenaInfo(stateDao, characterId, overrides);
      return true;
    }
    if (opcode == OP_REQUEST_ARENA_CLEAR_COUNT) {
      StageG12LifecycleBridge.syncPendingClearsForCharacter(stateDao, characterId, clientSession);
      StageRankingStore.handleArenaClearCount(stateDao, characterId, overrides);
      return true;
    }
    if (StageRankingStore.supportsStageRank(opcode)) {
      StageG12LifecycleBridge.syncPendingClears(stateDao, clientSession);
      StageRankingStore.handleStageRank(
          stateDao, characterId, clientSession, opcode, packet, overrides);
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
      handleAvailableStartStage(stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_ROLE_CHANGE_READY) {
      handleRoleChangeReady(stateDao, characterId, clientSession, serial, packet, overrides);
      return true;
    }
    if (opcode == OP_STAGE_RESTART_READY) {
      handleStageRestartReady(stateDao, characterId, clientSession, serial, packet, overrides);
      if (Integer.valueOf(0).equals(overrides.get("Result"))) {
        StageG12LifecycleBridge.closeWatchableRoom(stateDao, clientSession, characterId);
      }
      return true;
    }
    if (opcode == OP_ROLE_COMBAT_SELECT) {
      StageLobbyStateStore.handleRoleCombatSelect(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_ROLE_COMBAT_CANCEL) {
      StageLobbyStateStore.handleRoleCombatCancel(
          stateDao, characterId, clientSession, packet, overrides);
      return true;
    }
    if (opcode == OP_REQUEST_ROLE_SELECT) {
      handleRequestRoleSelect(stateDao, characterId, clientSession, serial, packet, overrides);
      return true;
    }
    return false;
  }

  private static void handleAvailableStartStage(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    overrides.put("PlayerId", safeAccount(clientSession));
    if (StageLobbyStateStore.unwrapBusinessPacket(clientSession, characterId, packet) == null) {
      overrides.put("Result", 1);
      return;
    }
    String stageContext = StageLobbyStateStore.resolveStageContext(stateDao, characterId, clientSession);
    overrides.put("Result", stageContext.isEmpty() ? 1 : 0);
  }

  private static void handleRoleChangeReady(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int serial,
      Packet packet,
      Map<String, Object> overrides) {
    overrides.put("ActorSerial", serial);
    Packet decoded = StageLobbyStateStore.unwrapBusinessPacket(clientSession, characterId, packet);
    if (stateDao == null || characterId <= 0 || decoded == null) {
      overrides.put("Result", 1);
      overrides.put("IsReady", false);
      return;
    }
    byte[] body = decoded.body() == null ? new byte[0] : decoded.body();
    boolean ready = body.length < 1 || (body[0] & 0xFF) != 0;
    Boolean outcome = stateDao.runAtomic(true, conn -> {
      long now = System.currentTimeMillis();
      if (!ready) {
        StageLobbyStateStore.upsertProgressionState(
            conn, characterId, "role_change_ready", "false", 0, now);
        return Boolean.FALSE;
      }
      if (!StageLobbyStateStore.hasSelectedCombatStage(conn, characterId)) {
        return null;
      }
      StageLobbyStateStore.upsertProgressionState(
          conn, characterId, "role_change_ready", "true", 1, now);
      return Boolean.TRUE;
    });
    if (outcome == null) {
      overrides.put("Result", 1);
      overrides.put("IsReady", false);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("IsReady", outcome);
  }

  private static void handleStageRestartReady(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int serial,
      Packet packet,
      Map<String, Object> overrides) {
    overrides.put("ReadyPlayerSerial", serial);
    Packet decoded = StageLobbyStateStore.unwrapBusinessPacket(clientSession, characterId, packet);
    if (stateDao == null || characterId <= 0 || decoded == null) {
      overrides.put("Result", 1);
      overrides.put("ReadyState", 0);
      return;
    }
    byte[] body = decoded.body() == null ? new byte[0] : decoded.body();
    if (body.length < 4) {
      overrides.put("Result", 1);
      overrides.put("ReadyState", 0);
      return;
    }
    int state = readIntAt(body, 0);
    if (state < 0 || state > 2) {
      overrides.put("Result", 1);
      overrides.put("ReadyState", 0);
      return;
    }
    boolean accepted = stateDao.runAtomic(true, conn -> {
      String stageContext = StageLobbyStateStore.resolveStageContext(conn, characterId, clientSession);
      if (stageContext.isEmpty()) {
        return false;
      }
      String label = state == 0 ? "CANCEL" : "READY";
      StageLobbyStateStore.upsertProgressionState(
          conn, characterId, "stage_restart_ready", label, state, System.currentTimeMillis());
      return true;
    });
    if (!accepted) {
      overrides.put("Result", 1);
      overrides.put("ReadyState", 0);
      return;
    }
    overrides.put("Result", 0);
    overrides.put("ReadyState", state);
  }

  private static void handleRequestRoleSelect(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int serial,
      Packet packet,
      Map<String, Object> overrides) {
    overrides.put("ActorSerial", serial);
    Packet decoded = StageLobbyStateStore.unwrapBusinessPacket(clientSession, characterId, packet);
    if (stateDao == null || characterId <= 0 || decoded == null) {
      overrides.put("Result", 1);
      overrides.put("RoleType", 0);
      return;
    }
    byte[] body = decoded.body() == null ? new byte[0] : decoded.body();
    int roleType = body.length >= 4 ? readIntAt(body, 0) : 0;
    int[] outcome = stateDao.runAtomic(true, conn -> {
      boolean readyLocked =
          StageLobbyStateStore.loadProgressionLevel(conn, characterId, "role_change_ready", 0) != 0;
      if (roleType <= 0 || readyLocked) {
        int currentRole =
            StageLobbyStateStore.loadProgressionLevel(conn, characterId, "selected_role_type", 0);
        return new int[] {1, currentRole};
      }
      StageLobbyStateStore.upsertProgressionState(
          conn, characterId, "selected_role_type", "SELECTED", roleType, System.currentTimeMillis());
      return new int[] {0, roleType};
    });
    overrides.put("Result", outcome[0]);
    overrides.put("RoleType", outcome[1]);
  }

  static void handleStageMisc(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_SELECT_CHAOS_DIFFICULTY) {
      StageLobbyStateStore.handleSelectChaosDifficulty(stateDao, characterId, clientSession, packet);
      return;
    }
    if (opcode == OP_START_EVENT_STAGE) {
      StageG12LifecycleBridge.ensureDefaultEventRules(stateDao);
      StageEventLimitStore.handleStartEventStage(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_REQUEST_GRADED_REWARD) {
      StageG12LifecycleBridge.syncPendingClearsForCharacter(stateDao, characterId, clientSession);
      StageGradedRewardStore.handleGradedReward(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_ADD_ACTION_COMMAND) {
      handleAddActionCommand(characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_WATCH_STAGE) {
      StageLobbyStateStore.handleWatchStage(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_TRANSFORM_MONSTER) {
      StageLobbyStateStore.handleTransformMonster(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    handleStageNavigationAndCounters(
        stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  private static void handleAddActionCommand(
      int characterId, Session clientSession, Packet packet, Map<String, Object> overrides) {
    overrides.put("ActorSerial", clientSession.playerSerial());
    Packet decoded = StageLobbyStateStore.unwrapBusinessPacket(clientSession, characterId, packet);
    if (decoded == null) {
      rejectActionCommand(overrides);
      return;
    }
    byte[] body = decoded.body() == null ? new byte[0] : decoded.body();
    String command = tryReadWideString(body);
    if (command.isEmpty()) {
      overrides.put("CommandId", "DEFAULT_CMD");
      return;
    }
    if (!isSafeActionCommand(command)) {
      rejectActionCommand(overrides);
      return;
    }
    overrides.put("CommandId", command);
  }

  private static void rejectActionCommand(Map<String, Object> overrides) {
    overrides.put("CommandId", "");
    overrides.put("Result", 1);
    overrides.put("zenith.suppressUnresolvedReply", true);
  }

  private static boolean isSafeActionCommand(String command) {
    if (command.length() > MAX_ACTION_COMMAND_LEN || command.isBlank()) {
      return false;
    }
    for (int i = 0; i < command.length(); i++) {
      char ch = command.charAt(i);
      if (Character.isISOControl(ch) || ch == '\r' || ch == '\n') {
        return false;
      }
    }
    return true;
  }

  static void handleStageNavigationAndCounters(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_JOIN_TEST_VILLAGE) {
      handleJoinTestVillage(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_JOIN_TEST_STAGE) {
      handleJoinTestStage(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_TELEPORT_GUIDE_POPUP) {
      handleTeleportGuidePopup(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_REQUEST_RECHALLENGE) {
      StageLobbyStateStore.handleRequestRechallenge(
          stateDao, characterId, clientSession, packet, overrides);
      if (Integer.valueOf(0).equals(overrides.get("Result"))) {
        StageG12LifecycleBridge.closeWatchableRoom(stateDao, clientSession, characterId);
      }
      return;
    }
    if (opcode == OP_LIST_ACCOUNT_STAGE_LIMIT) {
      StageG12LifecycleBridge.ensureDefaultEventRules(stateDao);
      StageEventLimitStore.handleListAccountStageLimit(
          stateDao, characterId, clientSession, overrides);
      return;
    }
    if (opcode == OP_NPC_HUNTING_END) {
      StageEventLimitStore.handleNpcHuntingEnd(stateDao, characterId, packet, overrides);
      StageG12LifecycleBridge.closeWatchableRoom(stateDao, clientSession, characterId);
      return;
    }
    if (opcode == OP_INTRUSION_NPC_POP
        || opcode == OP_RENEW_NPC_SUMMON
        || opcode == OP_RENEW_PRACTICE) {
      handleRateLimitedStageEventCounter(
          stateDao, characterId, clientSession, opcode, packet, overrides);
    }
  }

  private static boolean hasTestCommandPrivilege(P12WaveStateDao stateDao, Session clientSession) {
    if (clientSession == null) {
      return false;
    }
    return Boolean.getBoolean(ALLOW_TEST_STAGE_COMMANDS_PROP)
        || P12CombatStageService.hasGmPrivilege(stateDao, clientSession);
  }

  private static void handleJoinTestVillage(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = StageLobbyStateStore.unwrapBusinessPacket(clientSession, characterId, packet);
    if (stateDao == null
        || characterId <= 0
        || decoded == null
        || !hasTestCommandPrivilege(stateDao, clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    byte[] body = decoded.body() == null ? new byte[0] : decoded.body();
    String target = tryReadWideStringAt(body, 0).trim();
    if (!StageLobbyStateStore.isValidStageId(target)) {
      overrides.put("Result", 1);
      return;
    }
    stateDao.upsertProgressionState(characterId, "last_test_village", target, 1);
    StageG12LifecycleBridge.closeWatchableRoom(stateDao, clientSession, characterId);
  }

  private static void handleJoinTestStage(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    Packet decoded = StageLobbyStateStore.unwrapBusinessPacket(clientSession, characterId, packet);
    if (stateDao == null
        || characterId <= 0
        || decoded == null
        || !hasTestCommandPrivilege(stateDao, clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    byte[] body = decoded.body() == null ? new byte[0] : decoded.body();
    if (body.length < 4) {
      overrides.put("Result", 1);
      return;
    }
    String sectorId = tryReadWideStringAt(body, 4).trim();
    int diffOff = nextWideStringOffset(body, 4);
    int difficulty = diffOff > 0 && diffOff + 4 <= body.length ? readIntAt(body, diffOff) : 1;
    if (!StageLobbyStateStore.isValidStageId(sectorId)
        || !StageLobbyStateStore.isValidStageDifficulty(difficulty)) {
      overrides.put("Result", 1);
      return;
    }
    stateDao.upsertProgressionState(characterId, "last_test_stage", sectorId, difficulty);
  }

  private static void handleTeleportGuidePopup(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (stateDao == null
        || characterId <= 0
        || StageLobbyStateStore.unwrapBusinessPacket(clientSession, characterId, packet) == null
        || !StageLobbyStateStore.allowRateLimited(
            characterId,
            OP_TELEPORT_GUIDE_POPUP,
            StageLobbyStateStore.MAX_COUNTER_PER_WINDOW,
            StageLobbyStateStore.RATE_LIMIT_WINDOW_MS)) {
      overrides.put("Result", 1);
      return;
    }
    stateDao.incrementProgressionLevel(characterId, "teleport_guide_popups", "OK", 1);
    overrides.put("Result", 0);
  }

  private static void handleRateLimitedStageEventCounter(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (stateDao == null
        || characterId <= 0
        || StageLobbyStateStore.unwrapBusinessPacket(clientSession, characterId, packet) == null
        || !StageLobbyStateStore.allowRateLimited(
            characterId,
            opcode,
            StageLobbyStateStore.MAX_COUNTER_PER_WINDOW,
            StageLobbyStateStore.RATE_LIMIT_WINDOW_MS)) {
      overrides.put("Result", 1);
      if (opcode != OP_INTRUSION_NPC_POP) {
        overrides.put("zenith.suppressUnresolvedReply", true);
      }
      return;
    }
    stateDao.incrementProgressionLevel(
        characterId, "stage_event_" + Integer.toHexString(opcode), "OK", 1);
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
