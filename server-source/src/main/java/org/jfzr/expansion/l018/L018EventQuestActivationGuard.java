/* 【模块职责】承接 0x1B6D（QuestIdsActivatedByEventUpdated）的前置拓扑、空间半径与幂等消费防重放校验。
 * 【上游入口与下游输出】供 QuestWave4AuxiliaryService/P12WaveHandlers 挂载调用；只读查询任务与场景表，并以 INSERT OR IGNORE 写入 p12_progression_state 独立键。
 * 【线程模型与不变量】并发安全内存账本配合 SQLite 原子判重；整批全量通过才记账，任一任务拒绝零副作用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.expansion.L018EventActivationGuardTest。
 */

package org.jfzr.expansion.l018;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l018.L018ActivationResult.ErrorCode;
import org.jfzr.expansion.l018.L018QuestTopologyChecker.CharacterProfile;
import org.jfzr.session.Session;

/**
 * Authoritative validator and idempotent consumption guard for {@code 0x1B6D}
 * ({@code QuestIdsActivatedByEventUpdated}).
 */
public final class L018EventQuestActivationGuard {
  public static final float MAX_NPC_INTERACT_RADIUS = 600.0f;
  public static final int DEFAULT_MAX_LEDGER_ENTRIES = 16_384;
  public static final String STATE_KEY_PREFIX = "l018_event_activated:";
  public static final String DEFAULT_EVENT_KEY = "event";
  private static final String CONSUME_SAVEPOINT = "l018_consume";

  private static final L018EventQuestActivationGuard SHARED =
      new L018EventQuestActivationGuard(MAX_NPC_INTERACT_RADIUS, DEFAULT_MAX_LEDGER_ENTRIES);

  private final float maxNpcInteractRadius;
  private final int maxLedgerEntries;
  private final LinkedHashMap<ConsumptionKey, Boolean> consumedLedger;

  private record ConsumptionKey(int characterId, String questId) {}

  public L018EventQuestActivationGuard() {
    this(MAX_NPC_INTERACT_RADIUS, DEFAULT_MAX_LEDGER_ENTRIES);
  }

  public L018EventQuestActivationGuard(float maxNpcInteractRadius) {
    this(maxNpcInteractRadius, DEFAULT_MAX_LEDGER_ENTRIES);
  }

  public L018EventQuestActivationGuard(float maxNpcInteractRadius, int maxLedgerEntries) {
    if (!Float.isFinite(maxNpcInteractRadius) || maxNpcInteractRadius <= 0.0f) {
      throw new IllegalArgumentException(
          "maxNpcInteractRadius must be positive and finite: " + maxNpcInteractRadius);
    }
    if (maxLedgerEntries <= 0) {
      throw new IllegalArgumentException("maxLedgerEntries must be positive: " + maxLedgerEntries);
    }
    this.maxNpcInteractRadius = maxNpcInteractRadius;
    this.maxLedgerEntries = maxLedgerEntries;
    this.consumedLedger = createBoundedLedger(maxLedgerEntries);
  }

  public static L018EventQuestActivationGuard shared() {
    return SHARED;
  }

  public float maxNpcInteractRadius() {
    return maxNpcInteractRadius;
  }

  public static L018ActivationResult validateAndConsume(
      P12WaveStateDao stateDao,
      int characterId,
      Session session,
      List<String> requestedQuestIds,
      String eventTriggerKey) {
    return SHARED.verifyAndConsume(stateDao, characterId, session, requestedQuestIds, eventTriggerKey);
  }

  public static L018ActivationResult validateAndConsume(
      Connection conn,
      int characterId,
      Session session,
      List<String> requestedQuestIds,
      String eventTriggerKey)
      throws SQLException {
    return SHARED.verifyAndConsume(conn, characterId, session, requestedQuestIds, eventTriggerKey);
  }

  public L018ActivationResult verifyAndConsume(
      P12WaveStateDao stateDao,
      int characterId,
      Session session,
      List<String> requestedQuestIds,
      String eventTriggerKey) {
    if (stateDao == null) {
      return L018ActivationResult.reject(ErrorCode.INVALID_REQUEST, "stateDao is null");
    }
    return stateDao.runAtomic(
        true,
        conn -> verifyAndConsume(conn, characterId, session, requestedQuestIds, eventTriggerKey));
  }

  public L018ActivationResult verifyAndConsume(
      Connection conn,
      int characterId,
      Session session,
      List<String> requestedQuestIds,
      String eventTriggerKey)
      throws SQLException {
    L018ActivationResult inputError =
        validateInputs(conn, characterId, session, requestedQuestIds);
    if (inputError != null) {
      return inputError;
    }
    if (L018CutsceneLockManager.shared().isLocked(characterId, System.currentTimeMillis())) {
      return L018ActivationResult.reject(
          ErrorCode.CUTSCENE_LOCKED, "character is locked in cutscene: " + characterId);
    }
    List<String> uniqueQuestIds = deduplicateQuestIds(requestedQuestIds);
    if (uniqueQuestIds == null) {
      return L018ActivationResult.reject(ErrorCode.INVALID_REQUEST, "blank quest id in request");
    }
    String normalizedEventKey = normalizeEventKey(eventTriggerKey);
    CharacterProfile profile = L018QuestTopologyChecker.loadCharacterProfile(conn, characterId);
    if (profile == null) {
      return L018ActivationResult.reject(
          ErrorCode.CHARACTER_NOT_FOUND, "character not found: " + characterId);
    }
    L018ActivationResult validationError =
        validateAllQuests(conn, characterId, session, profile, uniqueQuestIds, normalizedEventKey);
    if (validationError != null) {
      return validationError;
    }
    return consumeAtomically(conn, characterId, uniqueQuestIds, normalizedEventKey);
  }

  public static String stateKeyFor(String questId) {
    return STATE_KEY_PREFIX + questId;
  }

  private static L018ActivationResult validateInputs(
      Connection conn, int characterId, Session session, List<String> requestedQuestIds)
      throws SQLException {
    if (conn == null || session == null || characterId <= 0) {
      return L018ActivationResult.reject(ErrorCode.INVALID_REQUEST, "invalid guard context");
    }
    if (session.characterId() != characterId) {
      return L018ActivationResult.reject(ErrorCode.INVALID_REQUEST, "session character mismatch");
    }
    if (requestedQuestIds == null || requestedQuestIds.isEmpty()) {
      return L018ActivationResult.reject(ErrorCode.INVALID_REQUEST, "empty quest id list");
    }
    if (!TradeModels.tableExists(conn, "quest_rule_definition")
        || !TradeModels.tableExists(conn, "p12_progression_state")) {
      return L018ActivationResult.reject(
          ErrorCode.INVALID_REQUEST, "required quest or progression table missing");
    }
    return null;
  }

  private L018ActivationResult validateAllQuests(
      Connection conn,
      int characterId,
      Session session,
      CharacterProfile profile,
      List<String> questIds,
      String eventTriggerKey)
      throws SQLException {
    for (String questId : questIds) {
      if (isAlreadyConsumed(conn, characterId, questId)) {
        return L018ActivationResult.reject(
            ErrorCode.REPLAY_ALREADY_CONSUMED, "event quest already consumed: " + questId);
      }
      QuestRulesDao.Rule rule = loadRule(conn, questId);
      if (rule == null) {
        return L018ActivationResult.reject(
            ErrorCode.QUEST_NOT_FOUND, "quest rule not found: " + questId);
      }
      L018ActivationResult topologyError =
          L018QuestTopologyChecker.checkRule(conn, characterId, profile, rule);
      if (topologyError != null) {
        return topologyError;
      }
      L018ActivationResult spatialError =
          L018SpatialRadiusChecker.checkSpatialAndNpc(
              conn, session, rule, eventTriggerKey, maxNpcInteractRadius);
      if (spatialError != null) {
        return spatialError;
      }
    }
    return null;
  }

  private L018ActivationResult consumeAtomically(
      Connection conn, int characterId, List<String> questIds, String eventTriggerKey)
      throws SQLException {
    long nowMillis = System.currentTimeMillis();
    List<ConsumptionKey> newlyInserted = new ArrayList<>(questIds.size());
    executeStatement(conn, "SAVEPOINT " + CONSUME_SAVEPOINT);
    boolean savepointActive = true;
    try {
      for (String questId : questIds) {
        if (!insertIdempotentState(conn, characterId, questId, eventTriggerKey, nowMillis)) {
          rollbackAndReleaseSavepoint(conn);
          savepointActive = false;
          return L018ActivationResult.reject(
              ErrorCode.REPLAY_ALREADY_CONSUMED, "concurrent replay detected: " + questId);
        }
        newlyInserted.add(new ConsumptionKey(characterId, questId));
      }
      executeStatement(conn, "RELEASE " + CONSUME_SAVEPOINT);
      savepointActive = false;
      recordInLedger(newlyInserted);
      return L018ActivationResult.ok(questIds);
    } catch (SQLException | RuntimeException failure) {
      if (savepointActive) {
        rollbackAndReleaseOnFailure(conn, failure);
      }
      throw failure;
    }
  }

  private boolean isAlreadyConsumed(Connection conn, int characterId, String questId)
      throws SQLException {
    if (isInLedger(new ConsumptionKey(characterId, questId))) {
      return true;
    }
    String sql =
        "SELECT 1 FROM p12_progression_state WHERE character_id = ? AND state_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKeyFor(questId));
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean insertIdempotentState(
      Connection conn, int characterId, String questId, String eventTriggerKey, long nowMillis)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO p12_progression_state"
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, 1, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKeyFor(questId));
      ps.setString(3, eventTriggerKey);
      ps.setLong(4, nowMillis);
      return ps.executeUpdate() == 1;
    }
  }

  private static QuestRulesDao.Rule loadRule(Connection conn, String questId) throws SQLException {
    try {
      return QuestRulesDao.find(conn, questId);
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception failure) {
      return null;
    }
  }

  private static List<String> deduplicateQuestIds(List<String> requested) {
    LinkedHashSet<String> unique = new LinkedHashSet<>();
    for (String raw : requested) {
      if (raw == null || raw.isBlank()) {
        return null;
      }
      unique.add(raw.trim());
    }
    return List.copyOf(unique);
  }

  private static String normalizeEventKey(String eventTriggerKey) {
    if (eventTriggerKey == null || eventTriggerKey.isBlank()) {
      return DEFAULT_EVENT_KEY;
    }
    return eventTriggerKey.trim();
  }

  private static LinkedHashMap<ConsumptionKey, Boolean> createBoundedLedger(int capacity) {
    int initialCapacity = Math.min(capacity, 256);
    return new LinkedHashMap<>(initialCapacity, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<ConsumptionKey, Boolean> eldest) {
        return size() > capacity;
      }
    };
  }

  private boolean isInLedger(ConsumptionKey key) {
    synchronized (consumedLedger) {
      return consumedLedger.get(key) != null;
    }
  }

  private void recordInLedger(List<ConsumptionKey> keys) {
    synchronized (consumedLedger) {
      for (ConsumptionKey key : keys) {
        consumedLedger.put(key, Boolean.TRUE);
      }
    }
  }

  int ledgerSize() {
    synchronized (consumedLedger) {
      return consumedLedger.size();
    }
  }

  public int maxLedgerEntries() {
    return maxLedgerEntries;
  }

  private static void executeStatement(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void rollbackAndReleaseSavepoint(Connection conn) throws SQLException {
    SQLException rollbackError = null;
    try {
      executeStatement(conn, "ROLLBACK TO " + CONSUME_SAVEPOINT);
    } catch (SQLException ex) {
      rollbackError = ex;
    } finally {
      try {
        executeStatement(conn, "RELEASE " + CONSUME_SAVEPOINT);
      } catch (SQLException releaseEx) {
        if (rollbackError != null) {
          rollbackError.addSuppressed(releaseEx);
        } else {
          rollbackError = releaseEx;
        }
      }
    }
    if (rollbackError != null) {
      throw rollbackError;
    }
  }

  private static void rollbackAndReleaseOnFailure(Connection conn, Throwable primary) {
    try {
      rollbackAndReleaseSavepoint(conn);
    } catch (SQLException cleanupEx) {
      primary.addSuppressed(cleanupEx);
    }
  }
}
