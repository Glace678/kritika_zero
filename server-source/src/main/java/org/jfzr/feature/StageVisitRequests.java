// 【模块职责】处理普通副本的大厅、排位查询、角色准备与地图进度请求。
// 【上游入口与下游输出】P12CombatStageService 在原分派位置调用，返回现有字段并保存已有进度。
// 【线程模型与不变量】沿用当前角色的 DAO 与会话，不创建新路由或变更权限。
// 【安全修改指南（供人类与轻量 AI 阅读）】回归正常准备状态和地图计数的落盘；后台权限、封禁与调试入口不在本模块。

package org.jfzr.feature;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.game.GameContext;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.StagePracticeControl;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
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
  private static final SecureRandom INTRUSION_RNG = new SecureRandom();
  private static final String[] INTRUSION_CONFIG_TABLES = {"IntrusionInfo", "EventIntrusion"};

  private record IntrusionRule(String npcId, String dropId, double probability) {}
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
    if (state > 0
        && StageLobbyStateStore.isOnlineSession(clientSession)
        && !StageLobbyStateStore.isOnlineCombatTerminalState(clientSession)) {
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
    handleStageMisc(null, stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  static void handleStageMisc(
      GameContext context,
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
        context, stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  static void handleStageNavigationAndCounters(
      GameContext context,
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
          context, stateDao, characterId, clientSession, overrides);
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
    if (opcode == OP_INTRUSION_NPC_POP) {
      handleIntrusionNpcPop(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_RENEW_NPC_SUMMON) {
      handleRenewNpcSummon(clientSession, overrides);
      return;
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

  private static void handleIntrusionNpcPop(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (stateDao == null
        || stateDao.database() == null
        || characterId <= 0
        || !StageLobbyStateStore.isInCombatDungeon(clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    String stageId = clientSession.currentStage().trim();
    String requestedId = packet == null ? "" : tryReadWideString(packet.body()).trim();
    if (!requestedId.isEmpty() && !isValidMapIdentifier(requestedId)) {
      overrides.put("Result", 1);
      return;
    }
    IntrusionRule rule =
        loadIntrusionRule(stateDao, stageId, requestedId, StageLobbyStateStore.currentClock());
    if (rule == null || rule.npcId().isBlank() || !Double.isFinite(rule.probability()) || rule.probability() <= 0.0) {
      overrides.put("Result", 1);
      return;
    }
    String runKey = StageLobbyStateStore.resolveStageRunKey(clientSession);
    boolean triggered = StageLobbyStateStore.claimAndRollRunIntrusion(
        stateDao,
        characterId,
        runKey,
        stageId,
        rule.npcId(),
        rule.dropId(),
        rule.probability(),
        () -> StageLobbyStateStore.nextIntrusionRoll(INTRUSION_RNG));
    if (triggered && StageLobbyStateStore.isCombatReadable(clientSession)) {
      clientSession.stageRoom().combat().registerIntrusionNpc(clientSession, rule.npcId());
    }
    overrides.put("Result", triggered ? 0 : 1);
  }

  private static void handleRenewNpcSummon(Session clientSession, Map<String, Object> overrides) {
    if (!StageLobbyStateStore.isInCombatDungeon(clientSession)
        || !StageLobbyStateStore.isCombatReadable(clientSession)) {
      overrides.put("ReviveActorIds", ContainerPayload.arrayOf(List.of(), 0));
      return;
    }
    String stageId = clientSession.currentStage().trim();
    List<Integer> actorSerials =
        clientSession.stageRoom().combat().reviveDeadSummonedNpcs(stageId);
    if (actorSerials.isEmpty()) {
      overrides.put("ReviveActorIds", ContainerPayload.arrayOf(List.of(), 0));
      return;
    }
    List<byte[]> items = new ArrayList<>(actorSerials.size());
    for (int actorSerial : actorSerials) {
      items.add(new PacketWriter().u32(actorSerial).toByteArray());
    }
    overrides.put("ReviveActorIds", ContainerPayload.arrayOf(items, 0));
  }

  private static IntrusionRule loadIntrusionRule(
      P12WaveStateDao stateDao, String stageId, String requestedId, Clock activeClock) {
    try (Connection conn = stateDao.database().open()) {
      for (String table : INTRUSION_CONFIG_TABLES) {
        if (!StageLobbyStateStore.tableExists(conn, table)) {
          continue;
        }
        IntrusionRule fromTable = queryIntrusionTable(conn, table, stageId, requestedId);
        if (fromTable != null) {
          return fromTable;
        }
      }
      if (StageLobbyStateStore.tableExists(conn, "login_configuration_definition")) {
        return queryLoginEventIntrusion(conn, stageId, requestedId, activeClock);
      }
      return null;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to load intrusion configuration for " + stageId, failure);
    }
  }

  private static IntrusionRule queryIntrusionTable(
      Connection conn, String table, String stageId, String requestedId) throws SQLException {
    Set<String> cols = StageLobbyStateStore.tableColumns(conn, table);
    String npcCol = firstColumn(cols, "npcid", "npc_id", "intrusionnpcid");
    String probCol = firstColumn(cols, "probability", "ratevalue", "rate", "poprate", "triggerprobability");
    if (npcCol.isEmpty() || probCol.isEmpty()) {
      return null;
    }
    String dropCol = firstColumn(cols, "dropid", "droptableid", "itemdropid", "drop_id");
    String stageCol = firstColumn(cols, "stageid", "stage_id");
    String idCol = firstColumn(cols, "id", "eventintrusionid");
    String dropExpr = dropCol.isEmpty() ? "''" : "COALESCE(" + dropCol + ", '')";
    StringBuilder sql = new StringBuilder();
    sql.append("SELECT ").append(npcCol).append(", ").append(dropExpr).append(", ").append(probCol)
        .append(" FROM ").append(table).append(" WHERE 1=1");
    List<String> params = new ArrayList<>();
    if (!stageCol.isEmpty()) {
      sql.append(" AND (").append(stageCol).append(" = ? OR COALESCE(").append(stageCol).append(", '') = '')");
      params.add(stageId);
    }
    if (!requestedId.isEmpty() && !idCol.isEmpty()) {
      sql.append(" AND ").append(idCol).append(" = ?");
      params.add(requestedId);
    }
    sql.append(" LIMIT 1");
    try (PreparedStatement ps = conn.prepareStatement(sql.toString())) {
      for (int i = 0; i < params.size(); i++) {
        ps.setString(i + 1, params.get(i));
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        String npcId = rs.getString(1) == null ? "" : rs.getString(1).trim();
        String dropId = rs.getString(2) == null ? "" : rs.getString(2).trim();
        if (dropId.isEmpty()) {
          dropId = lookupStageIntrusionDrop(conn, stageId, npcId);
        }
        return new IntrusionRule(npcId, dropId, rs.getDouble(3));
      }
    }
  }

  private static String lookupStageIntrusionDrop(Connection conn, String stageId, String npcId)
      throws SQLException {
    if (!StageLobbyStateStore.tableExists(conn, "IntrusionStageDropInfo")) {
      return "";
    }
    Set<String> cols = StageLobbyStateStore.tableColumns(conn, "IntrusionStageDropInfo");
    String dropCol = firstColumn(cols, "dropid", "droptableid", "itemdropid", "drop_id", "id");
    String stageCol = firstColumn(cols, "stageid", "stage_id");
    if (dropCol.isEmpty() || stageCol.isEmpty()) {
      return "";
    }
    String sql = "SELECT " + dropCol + " FROM IntrusionStageDropInfo WHERE " + stageCol + " = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || rs.getString(1) == null) {
          return "";
        }
        return rs.getString(1).trim();
      }
    }
  }

  private static IntrusionRule queryLoginEventIntrusion(
      Connection conn, String stageId, String requestedId, Clock activeClock) throws SQLException {
    String sql =
        "SELECT definition_xml FROM login_configuration_definition "
            + "WHERE definition_xml LIKE '%EventIntrusion%' ORDER BY ordinal";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        IntrusionRule parsed =
            parseEventIntrusionXml(rs.getString(1), stageId, requestedId, activeClock);
        if (parsed != null) {
          return parsed;
        }
      }
      return null;
    }
  }

  private static IntrusionRule parseEventIntrusionXml(
      String xml, String stageId, String requestedId, Clock activeClock) {
    if (xml == null || xml.isBlank() || stageId == null || stageId.isBlank()) {
      return null;
    }
    Element root;
    try {
      root = QuestRulesDao.documentText(xml).getDocumentElement();
    } catch (Exception failure) {
      log.warn("[intrusion] failed to parse EventIntrusion XML: {}", failure.getMessage());
      return null;
    }
    List<Element> eventScopes = collectEventConfigScopes(root);
    for (Element eventScope : eventScopes) {
      if (!isWithinEventSchedule(eventScope, activeClock)) {
        continue;
      }
      NodeList infos = eventScope.getElementsByTagName("EventIntrusionInfos");
      for (int i = 0; i < infos.getLength(); i++) {
        if (!(infos.item(i) instanceof Element container)) {
          continue;
        }
        IntrusionRule rule =
            extractIntrusionFromContainer(eventScope, container, stageId, requestedId);
        if (rule != null) {
          return rule;
        }
      }
    }
    return null;
  }

  private static List<Element> collectEventConfigScopes(Element root) {
    if ("EventConfiguration".equals(root.getTagName())) {
      return List.of(root);
    }
    NodeList configs = root.getElementsByTagName("EventConfiguration");
    List<Element> scopes = new ArrayList<>();
    for (int i = 0; i < configs.getLength(); i++) {
      if (configs.item(i) instanceof Element elem) {
        scopes.add(elem);
      }
    }
    return scopes.isEmpty() ? List.of(root) : scopes;
  }

  private static boolean isWithinEventSchedule(Element eventScope, Clock activeClock) {
    Clock effectiveClock = activeClock == null ? Clock.systemUTC() : activeClock;
    ZoneId zone = effectiveClock.getZone();
    Instant start = parseXmlDateTimeTag(eventScope, "StartDateTime", zone);
    Instant end = parseXmlDateTimeTag(eventScope, "EndDateTime", zone);
    if (start == null || end == null || end.isBefore(start)) {
      return false;
    }
    Instant now = effectiveClock.instant();
    return !now.isBefore(start) && !now.isAfter(end);
  }

  private static Instant parseXmlDateTimeTag(Element parent, String tagName, ZoneId zone) {
    NodeList nodes = parent.getElementsByTagName(tagName);
    for (int i = 0; i < nodes.getLength(); i++) {
      if (nodes.item(i) instanceof Element elem) {
        return parseXmlDateTimeElement(elem, zone);
      }
    }
    return null;
  }

  private static Instant parseXmlDateTimeElement(Element elem, ZoneId zone) {
    String raw = readDirectElementTextOrValue(elem);
    if (!raw.isEmpty()) {
      return parseDateTimeString(raw, zone);
    }
    String yearRaw = readXmlTagValue(elem, "Year");
    String monthRaw = readXmlTagValue(elem, "Month");
    String dateRaw = readXmlTagValue(elem, "Date");
    if (dateRaw.isEmpty()) {
      dateRaw = readXmlTagValue(elem, "Day");
    }
    if (yearRaw.isEmpty() || monthRaw.isEmpty() || dateRaw.isEmpty()) {
      return null;
    }
    String hourRaw = readXmlTagValue(elem, "Hour");
    String minuteRaw = readXmlTagValue(elem, "Minute");
    String secondRaw = readXmlTagValue(elem, "Second");
    try {
      int year = Integer.parseInt(yearRaw);
      int month = Integer.parseInt(monthRaw);
      int day = Integer.parseInt(dateRaw);
      int hour = hourRaw.isEmpty() ? 0 : Integer.parseInt(hourRaw);
      int minute = minuteRaw.isEmpty() ? 0 : Integer.parseInt(minuteRaw);
      int second = secondRaw.isEmpty() ? 0 : Integer.parseInt(secondRaw);
      return LocalDateTime.of(year, month, day, hour, minute, second).atZone(zone).toInstant();
    } catch (NumberFormatException | DateTimeException invalid) {
      return null;
    }
  }

  private static Instant parseDateTimeString(String raw, ZoneId zone) {
    try {
      return Instant.parse(raw);
    } catch (DateTimeException ignored) {
      // fall through to offset/local datetime formats
    }
    try {
      return OffsetDateTime.parse(raw).toInstant();
    } catch (DateTimeException ignored) {
      // fall through to local datetime formats
    }
    try {
      LocalDateTime local = FeaturePackets.parseExpire(raw);
      return local == null ? null : local.atZone(zone).toInstant();
    } catch (DateTimeException invalid) {
      return null;
    }
  }

  private static String readDirectElementTextOrValue(Element elem) {
    String attr = elem.getAttribute("value");
    if (attr != null && !attr.isBlank()) {
      return attr.trim();
    }
    if (hasChildElement(elem)) {
      return "";
    }
    String text = elem.getTextContent();
    return text == null ? "" : text.trim();
  }

  private static boolean hasChildElement(Element elem) {
    NodeList children = elem.getChildNodes();
    for (int i = 0; i < children.getLength(); i++) {
      if (children.item(i).getNodeType() == Node.ELEMENT_NODE) {
        return true;
      }
    }
    return false;
  }

  private static IntrusionRule extractIntrusionFromContainer(
      Element eventScope, Element container, String stageId, String requestedId) {
    Set<String> containerStages = collectAllowedStages(container);
    Set<String> allowedStages =
        containerStages.isEmpty() ? collectAllowedStages(eventScope) : containerStages;
    if (allowedStages.isEmpty() || !allowedStages.contains(stageId)) {
      return null;
    }
    String groupId = readXmlTagValue(container, "EventIntrusionId");
    if (!requestedId.isEmpty() && !requestedId.equals(groupId)) {
      return null;
    }
    double groupProb = parseDoubleOrZero(readXmlTagValue(container, "EventIntrusionGroupProbability"));
    String npcId = readXmlTagValue(container, "NpcId");
    if (npcId.isEmpty()) {
      return null;
    }
    double rateValue = parseDoubleOrZero(readXmlTagValue(container, "RateValue"));
    double effectiveProb = rateValue > 0.0 ? groupProb * rateValue : groupProb;
    return new IntrusionRule(npcId, groupId, effectiveProb);
  }

  private static Set<String> collectAllowedStages(Element scope) {
    Set<String> stages = new LinkedHashSet<>();
    collectSingleTagValues(scope, "StageId", stages);
    collectListTagValues(scope, "Stages", stages);
    collectListTagValues(scope, "StageList", stages);
    return stages;
  }

  private static void collectSingleTagValues(Element scope, String tagName, Set<String> target) {
    NodeList nodes = scope.getElementsByTagName(tagName);
    for (int i = 0; i < nodes.getLength(); i++) {
      if (nodes.item(i) instanceof Element elem) {
        addStageTokens(readDirectElementTextOrValue(elem), target);
      }
    }
  }

  private static void collectListTagValues(Element scope, String tagName, Set<String> target) {
    NodeList nodes = scope.getElementsByTagName(tagName);
    for (int i = 0; i < nodes.getLength(); i++) {
      if (!(nodes.item(i) instanceof Element listElem)) {
        continue;
      }
      addStageTokens(readDirectElementTextOrValue(listElem), target);
      NodeList items = listElem.getElementsByTagName("item");
      for (int j = 0; j < items.getLength(); j++) {
        if (items.item(j) instanceof Element itemElem) {
          addStageTokens(readDirectElementTextOrValue(itemElem), target);
        }
      }
    }
  }

  private static void addStageTokens(String raw, Set<String> target) {
    if (raw == null || raw.isBlank()) {
      return;
    }
    for (String part : raw.split(",")) {
      String token = part.trim();
      if (!token.isEmpty()) {
        target.add(token);
      }
    }
  }

  private static String readXmlTagValue(Element parent, String tagName) {
    NodeList nodes = parent.getElementsByTagName(tagName);
    for (int i = 0; i < nodes.getLength(); i++) {
      if (!(nodes.item(i) instanceof Element elem)) {
        continue;
      }
      String attr = elem.getAttribute("value");
      if (attr != null && !attr.isBlank()) {
        return attr.trim();
      }
      String text = elem.getTextContent();
      if (text != null && !text.isBlank()) {
        return text.trim();
      }
    }
    return "";
  }

  private static double parseDoubleOrZero(String raw) {
    if (raw == null || raw.isBlank()) {
      return 0.0;
    }
    try {
      return Double.parseDouble(raw.trim());
    } catch (NumberFormatException ignored) {
      return 0.0;
    }
  }

  private static String firstColumn(Set<String> cols, String... candidates) {
    for (String candidate : candidates) {
      if (cols.contains(candidate)) {
        return candidate;
      }
    }
    return "";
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
