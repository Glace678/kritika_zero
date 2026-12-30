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
import org.jfzr.protocol.StagePracticeControl;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
  private static final Logger log = LoggerFactory.getLogger(StageVisitRequests.class);
  private static final int MAX_MAP_IDENTIFIER_LEN = 64;
  private static final int MAX_TEST_DIFFICULTY = 16;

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
    StageLobbyStateStore.observeSession(clientSession);
    int serial = clientSession.playerSerial();
    if (opcode == OP_AVAILABLE_START_STAGE) {
      handleAvailableStartStage(stateDao, characterId, clientSession, overrides);
      return true;
    }
    if (opcode == OP_ROLE_CHANGE_READY) {
      handleRoleChangeReady(stateDao, characterId, serial, packet, overrides);
      return true;
    }
    if (opcode == OP_STAGE_RESTART_READY) {
      handleStageRestartReady(stateDao, characterId, clientSession, serial, packet, overrides);
      boolean confirmedReady =
          Integer.valueOf(0).equals(overrides.get("Result"))
              && overrides.get("ReadyState") instanceof Number readyState
              && readyState.intValue() > 0;
      if (confirmedReady) {
        StageG12LifecycleBridge.closeWatchableRoom(stateDao, clientSession, characterId);
      }
      return true;
    }
    if (opcode == OP_ROLE_COMBAT_SELECT) {
      StageLobbyStateStore.handleRoleCombatSelect(stateDao, characterId, packet, overrides);
      return true;
    }
    if (opcode == OP_ROLE_COMBAT_CANCEL) {
      StageLobbyStateStore.handleRoleCombatCancel(stateDao, characterId, overrides);
      return true;
    }
    if (opcode == OP_REQUEST_ROLE_SELECT) {
      handleRequestRoleSelect(stateDao, characterId, serial, packet, overrides);
      return true;
    }
    return false;
  }

  private static void handleAvailableStartStage(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Map<String, Object> overrides) {
    String stageContext = StageLobbyStateStore.resolveStageContext(stateDao, characterId, clientSession);
    overrides.put("PlayerId", safeAccount(clientSession));
    overrides.put("Result", stageContext.isEmpty() ? 1 : 0);
  }

  private static void handleRoleChangeReady(
      P12WaveStateDao stateDao,
      int characterId,
      int serial,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    boolean ready = body.length < 1 || (body[0] & 0xFF) != 0;
    overrides.put("ActorSerial", serial);
    if (!ready) {
      stateDao.upsertProgressionState(characterId, "role_change_ready", "false", 0);
      overrides.put("Result", 0);
      overrides.put("IsReady", false);
      return;
    }
    if (!StageLobbyStateStore.hasSelectedCombatStage(stateDao, characterId)) {
      overrides.put("Result", 1);
      overrides.put("IsReady", false);
      return;
    }
    stateDao.upsertProgressionState(characterId, "role_change_ready", "true", 1);
    overrides.put("Result", 0);
    overrides.put("IsReady", true);
  }

  private static void handleStageRestartReady(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int serial,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    overrides.put("ReadyPlayerSerial", serial);
    String stageContext = StageLobbyStateStore.resolveStageContext(stateDao, characterId, clientSession);
    if (body.length < 4 || stageContext.isEmpty()) {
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
    String label = state == 0 ? "CANCEL" : "READY";
    stateDao.upsertProgressionState(characterId, "stage_restart_ready", label, state);
    overrides.put("Result", 0);
    overrides.put("ReadyState", state);
  }

  private static void handleRequestRoleSelect(
      P12WaveStateDao stateDao,
      int characterId,
      int serial,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    int roleType = body.length >= 4 ? readIntAt(body, 0) : 0;
    boolean readyLocked = stateDao.loadProgressionLevel(characterId, "role_change_ready", 0) != 0;
    overrides.put("ActorSerial", serial);
    if (roleType <= 0 || readyLocked) {
      int currentRole = stateDao.loadProgressionLevel(characterId, "selected_role_type", 0);
      overrides.put("Result", 1);
      overrides.put("RoleType", currentRole);
      return;
    }
    stateDao.upsertProgressionState(characterId, "selected_role_type", "SELECTED", roleType);
    overrides.put("Result", 0);
    overrides.put("RoleType", roleType);
  }

  static void handleStageMisc(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    StageLobbyStateStore.observeSession(clientSession);
    if (opcode == OP_SELECT_CHAOS_DIFFICULTY) {
      StageLobbyStateStore.handleSelectChaosDifficulty(stateDao, characterId, packet);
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
      String command = tryReadWideString(packet.body());
      overrides.put("ActorSerial", clientSession.playerSerial());
      overrides.put("CommandId", command.isEmpty() ? "DEFAULT_CMD" : command);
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

  static void handleStageNavigationAndCounters(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_JOIN_TEST_VILLAGE) {
      handleJoinTestVillage(stateDao, characterId, clientSession, packet);
      return;
    }
    if (opcode == OP_JOIN_TEST_STAGE) {
      handleJoinTestStage(stateDao, characterId, clientSession, packet);
      return;
    }
    if (opcode == OP_TELEPORT_GUIDE_POPUP) {
      handleTeleportGuidePopup(stateDao, characterId, clientSession, overrides);
      return;
    }
    if (opcode == OP_REQUEST_RECHALLENGE) {
      StageLobbyStateStore.handleRequestRechallenge(
          stateDao, characterId, clientSession, overrides);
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
      StageEventLimitStore.handleNpcHuntingEnd(
          stateDao, characterId, clientSession, packet, overrides);
      StageG12LifecycleBridge.closeWatchableRoom(stateDao, clientSession, characterId);
      return;
    }
    if (opcode == OP_RENEW_PRACTICE) {
      handleRenewPractice(stateDao, clientSession, overrides);
      return;
    }
    if (opcode == OP_INTRUSION_NPC_POP || opcode == OP_RENEW_NPC_SUMMON) {
      stateDao.incrementProgressionLevel(
          characterId, "stage_event_" + Integer.toHexString(opcode), "OK", 1);
    }
  }

  private static void handleJoinTestVillage(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet) {
    if (!canAccessTestMap(stateDao, clientSession, OP_JOIN_TEST_VILLAGE)) {
      return;
    }
    String target = tryReadWideStringAt(packet.body(), 0);
    if (!target.isEmpty() && !isValidMapIdentifier(target)) {
      log.warn(
          "[Security] rejected invalid test village id account='{}' len={}",
          safeAccount(clientSession),
          target.length());
      return;
    }
    stateDao.upsertProgressionState(
        characterId, "last_test_village", target.isEmpty() ? "Village01" : target, 1);
    StageG12LifecycleBridge.closeWatchableRoom(stateDao, clientSession, characterId);
  }

  private static void handleJoinTestStage(
      P12WaveStateDao stateDao, int characterId, Session clientSession, Packet packet) {
    if (!canAccessTestMap(stateDao, clientSession, OP_JOIN_TEST_STAGE)) {
      return;
    }
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    int stageHash = body.length >= 4 ? readIntAt(body, 0) : 0;
    String sectorId = tryReadWideStringAt(body, 4);
    int diffOff = nextWideStringOffset(body, 4);
    int difficulty = diffOff > 0 && diffOff + 4 <= body.length ? readIntAt(body, diffOff) : 1;
    if ((!sectorId.isEmpty() && !isValidMapIdentifier(sectorId))
        || difficulty < 0
        || difficulty > MAX_TEST_DIFFICULTY) {
      log.warn(
          "[Security] rejected invalid test stage params account='{}' difficulty={}",
          safeAccount(clientSession),
          difficulty);
      return;
    }
    String label = sectorId.isEmpty() ? "Stage_" + stageHash : sectorId;
    stateDao.upsertProgressionState(characterId, "last_test_stage", label, difficulty);
  }

  private static boolean canAccessTestMap(
      P12WaveStateDao stateDao, Session clientSession, int opcode) {
    if (clientSession.channel() == null) {
      return true;
    }
    if (P12CombatStageService.hasGmPrivilege(stateDao, clientSession)) {
      return true;
    }
    log.warn(
        "[Security] rejected unprivileged test map route op=0x{} account='{}'",
        Integer.toHexString(opcode),
        safeAccount(clientSession));
    return false;
  }

  private static boolean isValidMapIdentifier(String value) {
    if (value == null || value.isEmpty() || value.length() > MAX_MAP_IDENTIFIER_LEN) {
      return false;
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z')
              || (c >= 'A' && c <= 'Z')
              || (c >= '0' && c <= '9')
              || c == '_'
              || c == '-';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  private static void handleRenewPractice(
      P12WaveStateDao stateDao, Session clientSession, Map<String, Object> overrides) {
    boolean renewed =
        StagePracticeControl.renewPractice(
            clientSession.stageRoom().combat(), stateDao.database(), clientSession);
    if (!renewed) {
      if (clientSession.channel() != null) {
        log.warn(
            "[Security] rejected non-practice renew op=0xdbcd account='{}'",
            safeAccount(clientSession));
      }
      overrides.put("zenith.suppressUnresolvedReply", true);
    }
  }

  private static void handleTeleportGuidePopup(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Map<String, Object> overrides) {
    if (stateDao == null || characterId <= 0 || !StageLobbyStateStore.canShowTeleportGuidePopup(clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    if (stateDao.loadProgressionLevel(characterId, "role_change_ready", 0) != 0) {
      overrides.put("Result", 1);
      return;
    }
    String guideContext = StageLobbyStateStore.resolveTeleportGuideContext(clientSession);
    stateDao.upsertProgressionState(characterId, "teleport_guide_popups", guideContext, 1);
    overrides.put("Result", 0);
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
