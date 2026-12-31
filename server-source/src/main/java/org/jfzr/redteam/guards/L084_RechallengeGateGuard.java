// 【模块职责】封装重挑战会话级进本互斥令牌与原子准入校验闸门，统一复用 StageEntryResourceTxn 资源扣减规则。
// 【上游入口与下游输出】供 StageLobbyStateStore.handleRequestRechallenge 次日 1 行接线调用；复用 StageEntryResourceTxn、ParallelMazeRules、SoloEndgamePolicy 与活动限次表。
// 【线程模型与不变量】以会话级与角色级互斥集合串行化重挑战入口，仅在 SQLite BEGIN IMMEDIATE 事务提交成功后重置旧 dungeonRunId，失败或回滚必保留会话态并释放令牌。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验顺序、回滚恢复或限次规则后复跑 StageEntryClearLootRaceTest 与 DungeonEntryResourceLimitsRegression。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.SoloEndgamePolicy;
import org.jfzr.session.Session;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageEntryResourceTxn;
import org.jfzr.world.stage.StageReferences;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L084_RechallengeGateGuard {
  private static final Logger log = LoggerFactory.getLogger(L084_RechallengeGateGuard.class);
  private static final Set<Session> RECHALLENGE_IN_PROGRESS =
      Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
  private static final Set<Integer> CHARACTER_IN_PROGRESS = ConcurrentHashMap.newKeySet();

  private static final class GateRejectionException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    GateRejectionException(String message) {
      super(message);
    }
  }

  public record RechallengeContext(
      StageInfoDao stageInfos,
      int parallelMazeStep,
      long combatPower,
      String resourceRoot,
      StageEntryResourceTxn.BeforeCommitHook beforeCommit) {
    public static RechallengeContext empty() {
      return new RechallengeContext(null, 0, 0L, "", null);
    }
  }

  private record EventLimitRule(int dailyLimit, int weeklyLimit, boolean enabled, int minLevel) {}

  private L084_RechallengeGateGuard() {}

  public static boolean isInProgress(Session clientSession) {
    return clientSession != null && RECHALLENGE_IN_PROGRESS.contains(clientSession);
  }

  public static boolean isCharacterInProgress(int characterId) {
    return characterId > 0 && CHARACTER_IN_PROGRESS.contains(characterId);
  }

  /** 次日维护窗口 1 行接线默认入口：直接替代 StageLobbyStateStore.handleRequestRechallenge 的无锁扣减逻辑。 */
  public static boolean tryAcquireAndValidate(
      P12WaveStateDao dao, int characterId, Session clientSession, Map<String, Object> overrides) {
    return tryAcquireAndValidate(
        dao, characterId, clientSession, overrides, RechallengeContext.empty());
  }

  /** 完整上下文入口：校验会话互斥令牌、疲劳/日限/终局/迷宫门票金币/活动限次，事务提交后才重置 dungeonRunId。 */
  public static boolean tryAcquireAndValidate(
      P12WaveStateDao dao, int characterId, Session clientSession,
      Map<String, Object> overrides, RechallengeContext context) {
    RechallengeContext safeCtx = context == null ? RechallengeContext.empty() : context;
    if (dao == null || dao.database() == null || characterId <= 0) {
      return reject(overrides);
    }
    String stageId = resolveStageId(dao, characterId, clientSession);
    if (stageId.isEmpty() || dao.loadProgressionLevel(characterId, "role_change_ready", 0) != 0) {
      return reject(overrides);
    }
    if (!acquireMutex(clientSession, characterId)) {
      log.warn("[rechallenge-gate] concurrent rechallenge blocked char={} stage={}", characterId, stageId);
      return reject(overrides);
    }
    try {
      if (!executeAtomicGate(dao, characterId, clientSession, stageId, safeCtx)) {
        return reject(overrides);
      }
      resetSessionCombatRoom(clientSession);
      dao.upsertProgressionState(characterId, "stage_restart_ready", "RESET", 0);
      dao.incrementProgressionLevel(characterId, "stage_rechallenges", stageId, 1);
      putResult(overrides, 0);
      return true;
    } finally {
      releaseMutex(clientSession, characterId);
    }
  }

  private static boolean executeAtomicGate(
      P12WaveStateDao dao, int characterId, Session clientSession,
      String stageId, RechallengeContext ctx) {
    Database db = dao.database();
    StageInfoDao stageInfos = resolveStageInfos(db, ctx);
    StageReferences.Maze maze = resolveMaze(stageInfos);
    int mazeStep = ctx.parallelMazeStep() > 0
        ? ctx.parallelMazeStep()
        : dao.loadProgressionLevel(characterId, "parallel_maze_step", 0);
    ParallelMazeRules.EntryCheck mazeCheck =
        ParallelMazeRules.verifyEntry(maze, stageId, mazeStep, 0, false, ctx.combatPower());
    if (!mazeCheck.allowed()) {
      log.warn("[rechallenge-gate] maze check rejected char={} stage={} reason={}",
          characterId, stageId, mazeCheck.reason());
      return false;
    }
    StageEntryResourceTxn.Request req =
        buildTxnRequest(db, stageInfos, characterId, clientSession, stageId, maze, mazeCheck, ctx);
    StageEntryResourceTxn.BeforeCommitHook hook = (conn, entryRecorded) -> {
      enforceEventStageLimitInTxn(conn, characterId, clientSession, stageId);
      if (ctx.beforeCommit() != null) {
        ctx.beforeCommit().run(conn, entryRecorded);
      }
    };
    try {
      return StageEntryResourceTxn.execute(db, stageInfos, req, hook) != null;
    } catch (GateRejectionException rejected) {
      log.warn("[rechallenge-gate] gate rejected char={} stage={} reason={}",
          characterId, stageId, rejected.getMessage());
      return false;
    } catch (SQLException | RuntimeException failure) {
      log.warn("[rechallenge-gate] transaction rolled back char={} stage={}: {}",
          characterId, stageId, failure.getMessage());
      return false;
    }
  }

  private static StageEntryResourceTxn.Request buildTxnRequest(
      Database db, StageInfoDao stageInfos, int characterId, Session clientSession,
      String stageId, StageReferences.Maze maze, ParallelMazeRules.EntryCheck mazeCheck,
      RechallengeContext ctx) {
    boolean enforceFatigue = !db.solo().enabled() || enforceFatigueInSolo(db, stageInfos);
    int fatigueCost = enforceFatigue ? resolveFatigueCost(db, stageInfos, stageId) : 0;
    int maxDaily = readPositiveStageColumn(db, "MaxDailyPlayCount", stageId);
    String mazeId = maze == null ? null : maze.id();
    SoloEndgamePolicy.Mode endgameMode = db.solo().enabled()
        ? SoloEndgamePolicy.modeForStage(stageId, mazeId) : null;
    VipEffectsDao.Active vip = fatigueCost > 0 ? resolveVip(db, characterId) : null;
    LocalDate today = DailyGrants.businessDay();
    String difficulty = resolveDifficulty(db, clientSession);
    StageLicenseDao.ReturnPoint returnPoint = resolveReturnPoint(clientSession, characterId);
    String originVillage = returnPoint == null ? "" : returnPoint.village();
    String resourceRoot = ctx.resourceRoot() == null ? "" : ctx.resourceRoot();
    return new StageEntryResourceTxn.Request(
        characterId, stageId, difficulty, originVillage, returnPoint, today,
        fatigueCost, vip, maxDaily, endgameMode, resourceRoot, maze, mazeCheck);
  }

  private static void enforceEventStageLimitInTxn(
      Connection conn, int characterId, Session clientSession, String stageId) throws SQLException {
    if (!TradeModels.tableExists(conn, "g12_account_stage_limit_rule")) {
      return;
    }
    EventLimitRule rule = loadExplicitEventRule(conn, stageId);
    if (rule == null) {
      return;
    }
    if (!rule.enabled() || !meetsCharacterLevel(conn, characterId, rule.minLevel())) {
      throw new GateRejectionException("event stage rule disabled or level unmet");
    }
    long accountId = resolveAccountId(conn, clientSession, characterId);
    if (accountId <= 0L) {
      throw new GateRejectionException("unresolved account for event stage limit");
    }
    if (!TradeModels.tableExists(conn, "g12_account_stage_limit_usage")) {
      throw new GateRejectionException("missing g12_account_stage_limit_usage table");
    }
    Instant now = Instant.now();
    String today = DailyGrants.businessDay(now).toString();
    String thisWeek = DailyGrants.businessWeek(now).toString();
    if (rule.dailyLimit() > 0 && loadEventUsage(conn, accountId, stageId, "DAILY", today) >= rule.dailyLimit()) {
      throw new GateRejectionException("event daily limit reached");
    }
    if (rule.weeklyLimit() > 0 && loadEventUsage(conn, accountId, stageId, "WEEKLY", thisWeek) >= rule.weeklyLimit()) {
      throw new GateRejectionException("event weekly limit reached");
    }
    incrementEventUsage(conn, accountId, stageId, "DAILY", today, now.toEpochMilli());
    incrementEventUsage(conn, accountId, stageId, "WEEKLY", thisWeek, now.toEpochMilli());
  }

  private static EventLimitRule loadExplicitEventRule(Connection conn, String stageId)
      throws SQLException {
    String sql = "SELECT daily_limit, weekly_limit, enabled, min_level "
        + "FROM g12_account_stage_limit_rule WHERE stage_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new EventLimitRule(rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0, rs.getInt(4))
            : null;
      }
    }
  }

  private static boolean meetsCharacterLevel(Connection conn, int characterId, int minLevel)
      throws SQLException {
    if (minLevel <= 1 || !TradeModels.tableExists(conn, "game_character")) {
      return true;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT level FROM game_character WHERE id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) >= minLevel;
      }
    }
  }

  private static long resolveAccountId(Connection conn, Session clientSession, int characterId)
      throws SQLException {
    if (clientSession != null && clientSession.accountId() > 0L) {
      return clientSession.accountId();
    }
    if (!TradeModels.tableExists(conn, "game_character")) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT account_id FROM game_character WHERE id = ? LIMIT 1")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int loadEventUsage(
      Connection conn, long accountId, String stageId, String periodType, String periodKey)
      throws SQLException {
    String sql = "SELECT used_count FROM g12_account_stage_limit_usage "
        + "WHERE account_id = ? AND stage_key = ? AND period_type = ? AND period_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, stageId);
      ps.setString(3, periodType);
      ps.setString(4, periodKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void incrementEventUsage(
      Connection conn, long accountId, String stageId, String periodType, String periodKey, long nowMs)
      throws SQLException {
    String sql = "INSERT INTO g12_account_stage_limit_usage "
        + "(account_id, stage_key, period_type, period_key, used_count, updated_at) "
        + "VALUES (?, ?, ?, ?, 1, ?) "
        + "ON CONFLICT(account_id, stage_key, period_type, period_key) DO UPDATE SET "
        + "used_count = used_count + 1, updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, stageId);
      ps.setString(3, periodType);
      ps.setString(4, periodKey);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static boolean acquireMutex(Session clientSession, int characterId) {
    if (!CHARACTER_IN_PROGRESS.add(characterId)) {
      return false;
    }
    if (clientSession != null && !RECHALLENGE_IN_PROGRESS.add(clientSession)) {
      CHARACTER_IN_PROGRESS.remove(characterId);
      return false;
    }
    return true;
  }

  private static void releaseMutex(Session clientSession, int characterId) {
    if (clientSession != null) {
      RECHALLENGE_IN_PROGRESS.remove(clientSession);
    }
    CHARACTER_IN_PROGRESS.remove(characterId);
  }

  private static StageInfoDao resolveStageInfos(Database db, RechallengeContext ctx) {
    if (ctx.stageInfos() != null) {
      return ctx.stageInfos();
    }
    try {
      return new StageInfoDao(db);
    } catch (RuntimeException unavailable) {
      log.debug("[rechallenge-gate] default StageInfoDao unavailable: {}", unavailable.getMessage());
      return null;
    }
  }

  private static StageReferences.Maze resolveMaze(StageInfoDao stageInfos) {
    if (stageInfos == null || stageInfos.catalog() == null) {
      return null;
    }
    return stageInfos.catalog().references().maze();
  }

  private static boolean enforceFatigueInSolo(Database db, StageInfoDao stageInfos) {
    if (stageInfos != null) {
      return StageEntryResourceTxn.enforceFatigueInSolo(stageInfos);
    }
    if (Boolean.getBoolean("jfzr.dungeon.enforceFatigueInSolo")) {
      return true;
    }
    String setting = readGameplaySetting(db, "dungeon_entry.enforce_fatigue_in_solo");
    return setting != null && Boolean.parseBoolean(setting.trim());
  }

  private static int resolveFatigueCost(Database db, StageInfoDao stageInfos, String stageId) {
    String key = "stage.fatigue_cost." + stageId;
    String specific = stageInfos != null ? stageInfos.optionalSetting(key) : readGameplaySetting(db, key);
    if (specific != null && !specific.isBlank()) {
      return StageEntryResourceTxn.parsePositiveInt(specific);
    }
    int stageFatigue = readPositiveStageColumn(db, "Fatigue", stageId);
    if (stageFatigue > 0) {
      return stageFatigue;
    }
    if (stageInfos != null) {
      return StageEntryResourceTxn.fatigueCostForStage(stageInfos, stageId);
    }
    String fallback = readGameplaySetting(db, "dungeon_entry.default_fatigue_cost");
    return fallback != null && !fallback.isBlank() ? StageEntryResourceTxn.parsePositiveInt(fallback) : 1;
  }

  private static int readPositiveStageColumn(Database db, String column, String stageId) {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "StageInfo") || !hasColumn(conn, "StageInfo", column)) {
        return 0;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect StageInfo." + column, failure);
    }
    return StageEntryResourceTxn.parsePositiveInt(StageEntryResourceTxn.readStageColumn(db, column, stageId));
  }

  private static VipEffectsDao.Active resolveVip(Database db, int characterId) {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "game_character")) {
        return new VipEffectsDao.Active(1, "BRONZE", false, Map.of());
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to check game_character table for VIP", failure);
    }
    return new VipEffectsDao(db).activeForCharacter(characterId);
  }

  private static String resolveDifficulty(Database db, Session clientSession) {
    int wireValue = clientSession == null ? 0 : clientSession.dungeonDifficulty();
    if (wireValue <= 0) {
      return "NORMAL";
    }
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "stage_difficulty_enum")) {
        return "NORMAL";
      }
      try (PreparedStatement ps =
          conn.prepareStatement("SELECT name FROM stage_difficulty_enum WHERE wire_value = ? LIMIT 1")) {
        ps.setInt(1, wireValue);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getString(1) : "NORMAL";
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to resolve difficulty name", failure);
    }
  }

  private static StageLicenseDao.ReturnPoint resolveReturnPoint(Session clientSession, int characterId) {
    if (clientSession == null) {
      return null;
    }
    StageLicenseDao.ReturnPoint point = clientSession.pendingVillageReturn();
    return point != null && point.characterId() == characterId ? point : null;
  }

  private static String resolveStageId(P12WaveStateDao dao, int characterId, Session clientSession) {
    if (clientSession != null && !clientSession.villageEntry() && isValidCombatStage(clientSession.currentStage())) {
      return clientSession.currentStage().trim();
    }
    String selected = dao.loadProgressionValue(characterId, "role_combat_stage", "").trim();
    return isValidCombatStage(selected) ? selected : "";
  }

  private static boolean isValidCombatStage(String stageId) {
    if (stageId == null || stageId.isBlank()) {
      return false;
    }
    String upper = stageId.trim().toUpperCase(Locale.ROOT);
    return !upper.contains("VILLAGE") && !upper.contains("TOWN");
  }

  private static String readGameplaySetting(Database db, String key) {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "gameplay_setting")) {
        return null;
      }
      try (PreparedStatement ps =
          conn.prepareStatement("SELECT value FROM gameplay_setting WHERE key = ? LIMIT 1")) {
        ps.setString(1, key);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? rs.getString(1) : null;
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read gameplay_setting: " + key, failure);
    }
  }

  private static boolean hasColumn(Connection conn, String table, String column) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("PRAGMA table_info(" + table + ")");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static void resetSessionCombatRoom(Session clientSession) {
    if (clientSession == null) {
      return;
    }
    clientSession.resetQuestActors();
    clientSession.leaveStageRoom();
    clientSession.clearWaveAckCounts();
    clientSession.clearedSectors().clear();
    clientSession.combatPlayerHp(-1.0);
    clientSession.combatPlayerMp(-1.0);
    clientSession.combatHits(0);
    clientSession.monsterDeathOpenedDoor(false);
    clientSession.combatBossSector(false);
    clientSession.dungeonRunId(null);
    clientSession.dungeonRunStartedAtMillis(0L);
  }

  private static boolean reject(Map<String, Object> overrides) {
    putResult(overrides, 1);
    return false;
  }

  private static void putResult(Map<String, Object> overrides, int result) {
    if (overrides != null) {
      overrides.put("Result", result);
    }
  }
}
