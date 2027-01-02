// 【模块职责】执行再次挑战的准入、体力扣除、会话重置。
// 【上游入口与下游输出】由 StageLobbyStateStore 与现役玩法调用，保留原有协议字段。
// 【线程模型与不变量】先确认真实资源事务，再重置原角色当前房间。
// 【安全修改指南】用原舞台玩法回归与真实 SQLite 的回滚、重开结果验证。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.session.Session;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;
import org.jfzr.world.stage.StageReferences;
import static org.jfzr.feature.StageLobbyScenes.isInCombatDungeon;
import static org.jfzr.feature.StageLobbyScenes.isOnlineSession;
import static org.jfzr.feature.StageLobbyScenes.parseNonNegativeLong;
import static org.jfzr.feature.StageLobbyScenes.resolveStageContext;
import static org.jfzr.feature.StageLobbyScenes.resolveStageRunKey;
import static org.jfzr.feature.StageLobbyStateStore.DEFAULT_RECHALLENGE_FATIGUE_COST;
import static org.jfzr.feature.StageLobbyStateStore.log;
import static org.jfzr.feature.StageLobbyTables.tableColumns;
import static org.jfzr.feature.StageLobbyTables.tableExists;

final class StageRechallenge {
  private StageRechallenge() {}

  private static final ConcurrentHashMap<Integer, ReentrantLock> RECHALLENGE_LOCKS =
      new ConcurrentHashMap<>();
  static void handleRequestRechallenge(
      P12WaveStateDao dao, int characterId, Session clientSession, Map<String, Object> overrides) {
    handleRequestRechallenge(null, dao, characterId, clientSession, overrides);
  }

  static void handleRequestRechallenge(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Map<String, Object> overrides) {
    if (dao == null || characterId <= 0) {
      overrides.put("Result", 1);
      return;
    }
    ReentrantLock lock =
        RECHALLENGE_LOCKS.computeIfAbsent(characterId, ignored -> new ReentrantLock());
    lock.lock();
    try {
      handleRequestRechallengeLocked(context, dao, characterId, clientSession, overrides);
    } finally {
      lock.unlock();
    }
  }

  private static void handleRequestRechallengeLocked(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Map<String, Object> overrides) {
    if (!passesOnlineRechallengeGate(dao, characterId, clientSession)) {
      overrides.put("Result", 1);
      return;
    }
    String stageContext = resolveStageContext(dao, characterId, clientSession);
    if (stageContext.isEmpty() || dao.loadProgressionLevel(characterId, "role_change_ready", 0) != 0) {
      overrides.put("Result", 1);
      return;
    }
    String oldRunKey = resolveStageRunKey(clientSession);
    if (!tryConsumeRechallengeResources(context, dao, characterId, clientSession, stageContext)) {
      overrides.put("Result", 1);
      return;
    }
    resetSessionCombatRoomForRechallenge(dao, characterId, clientSession, oldRunKey);
    dao.upsertProgressionState(characterId, "stage_restart_ready", "RESET", 0);
    dao.incrementProgressionLevel(characterId, "stage_rechallenges", stageContext, 1);
    overrides.put("Result", 0);
  }

  private static boolean passesOnlineRechallengeGate(
      P12WaveStateDao dao, int characterId, Session clientSession) {
    if (!isOnlineSession(clientSession)) {
      return true;
    }
    if (!isInCombatDungeon(clientSession)) {
      return false;
    }
    var room = clientSession.stageRoom();
    StageCombatState combat = room == null ? null : room.combat();
    if (combat != null && combat.settlementDone()) {
      return true;
    }
    return dao.loadProgressionLevel(characterId, "stage_restart_ready", 0) > 0;
  }

  private static boolean tryConsumeRechallengeResources(
      GameContext context,
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      String stageContext) {
    boolean online = isOnlineSession(clientSession);
    Database db = dao.database();
    if (db == null) {
      return !online;
    }
    FatiguePrecheck precheck = inspectFatigueTables(dao, characterId, clientSession, stageContext);
    if (!precheck.shouldEnforce()) {
      return true;
    }
    if (!precheck.characterValid()) {
      return false;
    }
    return executeUnifiedRechallengeTxn(
        context, dao, db, characterId, clientSession, stageContext, precheck);
  }

  private static boolean executeUnifiedRechallengeTxn(
      GameContext context,
      P12WaveStateDao dao,
      Database db,
      int characterId,
      Session clientSession,
      String stageContext,
      FatiguePrecheck precheck) {
    StageInfoDao stageInfos = context == null ? null : context.stageInfos();
    StageReferences.Maze maze =
        stageInfos == null ? null : stageInfos.catalog().references().maze();
    ParallelMazeRules.EntryCheck mazeCheck =
        verifyRechallengeMaze(context, clientSession, characterId, stageContext, maze);
    if (!mazeCheck.allowed()) {
      return false;
    }
    int maxDaily = resolveMaxDailyPlayCount(db, stageContext);
    SoloEndgamePolicy.Mode endgameMode = db.solo().enabled()
        ? SoloEndgamePolicy.modeForStage(stageContext, maze == null ? null : maze.id())
        : null;
    if (precheck.cost() <= 0 && maxDaily <= 0 && endgameMode == null && mazeCheck.step() == null) {
      return true;
    }
    VipEffectsDao.Active vip = precheck.cost() > 0
        ? resolveVipForFatigue(dao, characterId, precheck.hasCharacterTable())
        : null;
    String resourceRoot = context != null && context.config() != null
        ? context.config().effectiveResourceRoot()
        : "";
    StageEntryResourceTxn.Request req = new StageEntryResourceTxn.Request(
        characterId,
        stageContext,
        resolveDifficultyLabel(clientSession),
        "",
        null,
        DailyGrants.businessDay(),
        precheck.cost(),
        vip,
        maxDaily,
        endgameMode,
        resourceRoot,
        maze,
        mazeCheck);
    try {
      return StageEntryResourceTxn.execute(db, stageInfos, req, null) != null;
    } catch (SQLException | RuntimeException failure) {
      log.warn(
          "[rechallenge] resource transaction rejected char={} stage={}: {}",
          characterId,
          stageContext,
          failure.getMessage());
      return false;
    }
  }

  private static ParallelMazeRules.EntryCheck verifyRechallengeMaze(
      GameContext context,
      Session clientSession,
      int characterId,
      String stageContext,
      StageReferences.Maze maze) {
    if (maze == null || !maze.id().equals(stageContext)) {
      return new ParallelMazeRules.EntryCheck(true, "non-maze", null, 0, 0, false);
    }
    int requestedStep = resolveRechallengeMazeStep(clientSession, maze);
    long combatPower = computeRechallengeCombatPower(context, clientSession, characterId);
    return ParallelMazeRules.verifyEntry(
        maze, stageContext, requestedStep, 0, false, combatPower);
  }

  private static int resolveRechallengeMazeStep(Session clientSession, StageReferences.Maze maze) {
    int diff = clientSession == null ? 0 : clientSession.dungeonDifficulty();
    if (diff > 0 && maze.steps().contains(diff)) {
      return diff;
    }
    int minStep = Integer.MAX_VALUE;
    for (int step : maze.steps()) {
      if (step < minStep) {
        minStep = step;
      }
    }
    return minStep == Integer.MAX_VALUE ? 1 : minStep;
  }

  private static long computeRechallengeCombatPower(
      GameContext context, Session clientSession, int characterId) {
    if (context == null || clientSession == null) {
      return 0L;
    }
    try {
      var character = context.characters().findById((long) characterId);
      if (character == null) {
        return 0L;
      }
      return TownCombatPowerSync.computeAuthoritativeCombatPower(
              context, clientSession, character)
          .orElse(0L);
    } catch (RuntimeException failure) {
      log.warn("[rechallenge] combat power check failed char={}: {}", characterId, failure.getMessage());
      return 0L;
    }
  }

  private static int resolveMaxDailyPlayCount(Database db, String stageId) {
    try (Connection conn = db.open()) {
      if (!tableExists(conn, "StageInfo")
          || !tableColumns(conn, "StageInfo").contains("maxdailyplaycount")) {
        return 0;
      }
      String raw = StageEntryResourceTxn.readStageColumn(db, "MaxDailyPlayCount", stageId);
      return StageEntryResourceTxn.parsePositiveInt(raw);
    } catch (SQLException | RuntimeException failure) {
      log.warn("[rechallenge] StageInfo daily limit lookup failed stage={}: {}", stageId, failure.getMessage());
      return 0;
    }
  }

  private static String resolveDifficultyLabel(Session clientSession) {
    int diff = clientSession == null ? 0 : clientSession.dungeonDifficulty();
    return diff > 0 ? "DIFF_" + diff : "NORMAL";
  }

  private record FatiguePrecheck(
      boolean shouldEnforce, boolean characterValid, boolean hasCharacterTable, int cost) {}

  private static FatiguePrecheck inspectFatigueTables(
      P12WaveStateDao dao, int characterId, Session clientSession, String stageContext) {
    boolean online = isOnlineSession(clientSession);
    Database db = dao.database();
    try (Connection conn = db.open()) {
      boolean hasFatigue =
          tableExists(conn, "character_fatigue")
              && tableExists(conn, "fatigue_rule")
              && hasFatigueRuleRow(conn);
      if (!hasFatigue) {
        return online
            ? new FatiguePrecheck(true, false, false, 0)
            : new FatiguePrecheck(false, true, false, 0);
      }
      boolean hasCharTable = tableExists(conn, "game_character");
      boolean charValid = !online || !hasCharTable || characterExists(conn, characterId);
      boolean enforceFatigue = !db.solo().enabled() || isSoloFatigueEnforced(conn);
      int cost = enforceFatigue ? resolveRechallengeFatigueCost(conn, stageContext) : 0;
      return new FatiguePrecheck(true, charValid, hasCharTable, cost);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect fatigue tables for rechallenge", failure);
    }
  }

  private static boolean isSoloFatigueEnforced(Connection conn) throws SQLException {
    if (Boolean.getBoolean("jfzr.dungeon.enforceFatigueInSolo")) {
      return true;
    }
    if (!tableExists(conn, "gameplay_setting")) {
      return false;
    }
    String setting = readGameplaySetting(conn, "dungeon_entry.enforce_fatigue_in_solo");
    return setting != null && Boolean.parseBoolean(setting.trim());
  }

  private static VipEffectsDao.Active resolveVipForFatigue(
      P12WaveStateDao dao, int characterId, boolean hasCharacterTable) {
    if (!hasCharacterTable) {
      return new VipEffectsDao.Active(1, "BRONZE", false, Map.of());
    }
    return new VipEffectsDao(dao.database()).activeForCharacter(characterId);
  }

  private static int resolveRechallengeFatigueCost(Connection conn, String stageContext)
      throws SQLException {
    if (!tableExists(conn, "gameplay_setting")) {
      return DEFAULT_RECHALLENGE_FATIGUE_COST;
    }
    String specific = readGameplaySetting(conn, "stage.fatigue_cost." + stageContext);
    if (specific != null && !specific.isBlank()) {
      return (int) Math.min(Integer.MAX_VALUE, parseNonNegativeLong(specific));
    }
    String fallback = readGameplaySetting(conn, "dungeon_entry.default_fatigue_cost");
    if (fallback != null && !fallback.isBlank()) {
      return (int) Math.min(Integer.MAX_VALUE, parseNonNegativeLong(fallback));
    }
    return DEFAULT_RECHALLENGE_FATIGUE_COST;
  }

  private static void resetSessionCombatRoomForRechallenge(
      P12WaveStateDao dao, int characterId, Session clientSession, String oldRunKey) {
    long nowMs = System.currentTimeMillis();
    if (clientSession != null) {
      clearRechallengeTransfersAndGate(clientSession);
      clientSession.pendingSectorName(null);
      clientSession.pendingSectorTail(null);
      clientSession.pendingReopenGate(null);
      clientSession.pendingLoadEndBody(null);
      clientSession.pendingSpawnBodies(null);
      clientSession.entrySector(null);
      clientSession.changeSectorLoadEndSent(false);
      clientSession.loadRound(0);
      clientSession.tutorialASent(false);
      clientSession.round1TailSent(false);
      clientSession.postEnterSent(false);
      GameHandler.clearStageLoadedMark(clientSession);
      clientSession.resetQuestActors();
      clientSession.leaveStageRoom();
      clientSession.clearWaveAckCounts();
      clientSession.clearedSectors().clear();
      clientSession.combatPlayerHp(-1.0);
      clientSession.combatPlayerMp(-1.0);
      clientSession.combatHits(0);
      clientSession.monsterDeathOpenedDoor(false);
      clientSession.combatBossSector(false);
      clientSession.dungeonRunId("rechallenge:" + characterId + ":" + UUID.randomUUID());
      clientSession.dungeonRunStartedAtMillis(nowMs);
      P12CombatReports.clearSessionBuffsAndFloors(clientSession, nowMs);
    }
    StageEventLimitStore.abortActiveHuntingSessionIfPresent(dao, characterId, nowMs);
    clearTransformStateForRechallenge(dao, characterId, oldRunKey);
  }

  private static void clearTransformStateForRechallenge(
      P12WaveStateDao dao, int characterId, String oldRunKey) {
    if (dao == null || characterId <= 0) {
      return;
    }
    if (dao.database() != null && oldRunKey != null && !oldRunKey.isBlank()) {
      dao.runAtomic(
          true,
          conn -> {
            if (!tableExists(conn, "g12_stage_transform_state")) {
              return null;
            }
            String sql =
                "DELETE FROM g12_stage_transform_state WHERE character_id = ? AND run_key = ?";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
              ps.setInt(1, characterId);
              ps.setString(2, oldRunKey);
              ps.executeUpdate();
            }
            return null;
          });
    }
    dao.upsertProgressionState(characterId, "active_transform_monster", "", 0);
  }

  private static void clearRechallengeTransfersAndGate(Session clientSession) {
    var room = clientSession.stageRoom();
    if (room == null) {
      return;
    }
    var channel = clientSession.channel();
    if (channel != null && channel.isActive() && channel.eventLoop().inEventLoop()) {
      room.transfers().resetRun(clientSession);
      return;
    }
    room.transfers().cancel();
    if (channel != null && channel.eventLoop().inEventLoop()) {
      room.waves().reset(clientSession);
    }
    if (clientSession.gate() != null) {
      clientSession.gate().discard("rechallenge reset");
    }
  }
  private static boolean hasFatigueRuleRow(Connection conn) throws SQLException {
    String sql = "SELECT 1 FROM fatigue_rule WHERE id = 1 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next();
    }
  }

  private static boolean characterExists(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT 1 FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String readGameplaySetting(Connection conn, String key) throws SQLException {
    String sql = "SELECT value FROM gameplay_setting WHERE key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }
}
