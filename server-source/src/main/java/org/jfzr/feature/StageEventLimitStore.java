// 【模块职责】管理账号维度每日/每周副本限次、活动本准入校验及 NPC 狩猎结束状态机。
// 【上游入口与下游输出】StageVisitRequests 委派 0x81A0/0xD9DC/0xEB76；读写 g12_account_stage_limit_* 与狩猎会话表。
// 【线程模型与不变量】所有限次扣减与会话关闭在 runAtomic 内原子执行；账号下多角色共享同一限次配额。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更限次或狩猎结算规则后运行 LoopG12StageRankingEventRegression 与 P12AllWavesRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;
import org.jfzr.session.StageRoom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageEventLimitStore {
  private static final Logger log = LoggerFactory.getLogger(StageEventLimitStore.class);
  public static final String DEFAULT_GRADED_STAGE = StageGradedRewardStore.DEFAULT_GRADED_STAGE;
  public static final int DEFAULT_EVENT_DAILY_LIMIT = 3;
  public static final int DEFAULT_EVENT_WEEKLY_LIMIT = 10;
  public static final long MIN_NPC_HUNTING_CLEAR_MS = 5_000L;
  public static final long HUNTING_SESSION_TTL_MS = 30L * 60L * 1000L;
  public static final long MIN_ONLINE_CLEAR_DURATION_MS = MIN_NPC_HUNTING_CLEAR_MS;
  public static final int MAX_ONLINE_SOFT_REJECTS = 2;
  public static final long BASE_HUNTING_CLEAR_EXP = 2_000L;
  public static final long BASE_HUNTING_CLEAR_GOLD = 5_000L;
  private static final String HUNTING_EXP_SOURCE = "NPC_HUNTING";
  private static final long UNRESOLVED_ACCOUNT_ID = 0L;
  private static final int END_TYPE_CLEAR = 0;
  private static final int END_TYPE_FAIL = 1;
  private static final int END_TYPE_ABORT = 2;
  private static final String STATE_ACTIVE = "ACTIVE";
  private static final String STATE_ENDED = "ENDED";
  private static final String STATE_EXPIRED = "EXPIRED";
  private static final String STATE_FAILED = "FAILED";
  private static final String PERIOD_DAILY = "DAILY";
  private static final String PERIOD_WEEKLY = "WEEKLY";
  private static volatile Clock clock = Clock.systemUTC();
  private static final ConcurrentHashMap<Integer, SoftRejectCounter> HUNTING_SOFT_REJECTS =
      new ConcurrentHashMap<>();

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS g12_account_stage_limit_rule ("
        + "stage_key TEXT PRIMARY KEY, "
        + "daily_limit INTEGER NOT NULL DEFAULT 3, "
        + "weekly_limit INTEGER NOT NULL DEFAULT 10, "
        + "enabled INTEGER NOT NULL DEFAULT 1, "
        + "min_level INTEGER NOT NULL DEFAULT 1)",
    "CREATE TABLE IF NOT EXISTS g12_account_stage_limit_usage ("
        + "account_id INTEGER NOT NULL, "
        + "stage_key TEXT NOT NULL, "
        + "period_type TEXT NOT NULL, "
        + "period_key TEXT NOT NULL, "
        + "used_count INTEGER NOT NULL DEFAULT 0, "
        + "updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (account_id, stage_key, period_type, period_key))",
    "CREATE TABLE IF NOT EXISTS g12_npc_hunting_session ("
        + "character_id INTEGER PRIMARY KEY, "
        + "stage_key TEXT NOT NULL, "
        + "state TEXT NOT NULL, "
        + "started_at INTEGER NOT NULL, "
        + "ended_at INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS g12_npc_hunting_reward_ledger ("
        + "character_id INTEGER NOT NULL, "
        + "stage_key TEXT NOT NULL, "
        + "started_at INTEGER NOT NULL, "
        + "exp_granted INTEGER NOT NULL, "
        + "gold_granted INTEGER NOT NULL, "
        + "granted_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, stage_key, started_at))"
  };

  private StageEventLimitStore() {}

  public record AccountStageLimitSnapshot(
      long accountId,
      String dayKey,
      String weekKey,
      Map<String, Integer> dailyUsed,
      Map<String, Integer> weeklyUsed) {}

  private record LimitRule(
      String stageKey, int dailyLimit, int weeklyLimit, boolean enabled, int minLevel) {}

  private record ActiveHuntingSession(String stageKey, long startedAt) {}

  private record SoftRejectCounter(String stageKey, long startedAt, int attempts) {}

  private record OnlineClearSnapshot(
      boolean online,
      String currentStage,
      boolean inCombatDungeon,
      boolean hasCombatInstance,
      boolean settlementDone,
      boolean hasClearedSector,
      boolean monstersCleared,
      int combatHits) {}

  private enum ClearAuthorization {
    AUTHORIZED,
    SOFT_REJECT,
    HARD_REJECT_FAIL_SESSION
  }

  private record HuntingRewardResult(
      boolean rewardGranted,
      CharacterProgressionDao.Change progressionChange,
      boolean goldGranted) {
    private static HuntingRewardResult none() {
      return new HuntingRewardResult(false, null, false);
    }
  }

  private record HuntingEndOutcome(
      boolean closed,
      int endType,
      boolean rewardGranted,
      CharacterProgressionDao.Change progressionChange,
      boolean goldGranted) {
    private static HuntingEndOutcome rejected() {
      return new HuntingEndOutcome(false, END_TYPE_FAIL, false, null, false);
    }
  }

  public static void useClock(Clock customClock) {
    clock = customClock == null ? Clock.systemUTC() : customClock;
  }

  public static void resetClock() {
    clock = Clock.systemUTC();
  }

  static long currentMillis() {
    return clock.millis();
  }

  public static String dayKey(Instant instant) {
    return DailyGrants.businessDay(instant).toString();
  }

  public static String weekKey(Instant instant) {
    return DailyGrants.businessWeek(instant).toString();
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
  }

  public static void recordGradedClear(
      P12WaveStateDao dao,
      int characterId,
      String stageId,
      int clearedSectors,
      int mvpClassType,
      long clearTimeMs) {
    StageGradedRewardStore.recordGradedClear(
        dao, characterId, stageId, clearedSectors, mvpClassType, clearTimeMs);
  }

  public static void configureStageLimitRule(
      P12WaveStateDao dao,
      String stageKey,
      int dailyLimit,
      int weeklyLimit,
      boolean enabled,
      int minLevel) {
    if (dao == null || stageKey == null || stageKey.isBlank()) {
      return;
    }
    String safeKey = stageKey.trim();
    dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      String sql =
          "INSERT INTO g12_account_stage_limit_rule (stage_key, daily_limit, weekly_limit, enabled, min_level) "
              + "VALUES (?, ?, ?, ?, ?) "
              + "ON CONFLICT(stage_key) DO UPDATE SET daily_limit = excluded.daily_limit, "
              + "weekly_limit = excluded.weekly_limit, enabled = excluded.enabled, "
              + "min_level = excluded.min_level";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, safeKey);
        ps.setInt(2, Math.max(0, dailyLimit));
        ps.setInt(3, Math.max(0, weeklyLimit));
        ps.setInt(4, enabled ? 1 : 0);
        ps.setInt(5, Math.max(1, minLevel));
        ps.executeUpdate();
      }
      return null;
    });
  }

  public static AccountStageLimitSnapshot listAccountLimits(
      P12WaveStateDao dao, long accountId, Instant now) {
    return loadAccountLimits(dao, accountId > 0L ? accountId : UNRESOLVED_ACCOUNT_ID, now);
  }

  private static AccountStageLimitSnapshot loadAccountLimits(
      P12WaveStateDao dao, long accountId, Instant now) {
    Instant moment = now == null ? clock.instant() : now;
    String today = dayKey(moment);
    String thisWeek = weekKey(moment);
    if (dao == null || accountId == UNRESOLVED_ACCOUNT_ID) {
      return new AccountStageLimitSnapshot(0L, today, thisWeek, Map.of(), Map.of());
    }
    try (Connection conn = dao.database().open()) {
      if (!tableExists(conn, "g12_account_stage_limit_usage")) {
        return new AccountStageLimitSnapshot(accountId, today, thisWeek, Map.of(), Map.of());
      }
      Map<String, Integer> daily = loadPeriodUsage(conn, accountId, PERIOD_DAILY, today);
      Map<String, Integer> weekly = loadPeriodUsage(conn, accountId, PERIOD_WEEKLY, thisWeek);
      return new AccountStageLimitSnapshot(
          accountId, today, thisWeek, Collections.unmodifiableMap(daily), Collections.unmodifiableMap(weekly));
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to list account stage limits for " + accountId, failure);
    }
  }

  static void handleStartEventStage(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || characterId <= 0) {
      overrides.put("IsValidationPass", false);
      return;
    }
    Packet business = unwrapRequestPacket(clientSession, characterId, packet);
    if (business == null) {
      overrides.put("IsValidationPass", false);
      return;
    }
    String stageKey = parseEventStageKey(business, clientSession);
    if (stageKey.isEmpty()) {
      overrides.put("IsValidationPass", false);
      return;
    }
    Instant now = clock.instant();
    String today = dayKey(now);
    String thisWeek = weekKey(now);
    long nowMs = now.toEpochMilli();
    boolean allowed = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long accountId = resolveAccountIdSafe(conn, clientSession, characterId);
      return accountId != UNRESOLVED_ACCOUNT_ID
          && tryConsumeEventEntryAtomic(
              conn, accountId, characterId, clientSession, stageKey, today, thisWeek, nowMs);
    });
    overrides.put("IsValidationPass", allowed);
  }

  static void handleListAccountStageLimit(
      P12WaveStateDao dao, int characterId, Session clientSession, Map<String, Object> overrides) {
    if (dao == null
        || characterId <= 0
        || (clientSession != null && clientSession.characterId() != characterId)) {
      overrides.put("Index", 0L);
      return;
    }
    long accountId = resolveAccountIdReadOnly(dao, clientSession, characterId);
    AccountStageLimitSnapshot snapshot = loadAccountLimits(dao, accountId, clock.instant());
    overrides.put("Index", (long) Math.max(snapshot.dailyUsed().size(), snapshot.weeklyUsed().size()));
    if (!snapshot.dailyUsed().isEmpty()) {
      overrides.put("DailyList", encodeLimitMap(snapshot.dailyUsed()));
    }
    if (!snapshot.weeklyUsed().isEmpty()) {
      overrides.put("WeeklyList", encodeLimitMap(snapshot.weeklyUsed()));
    }
  }

  private static ContainerPayload encodeLimitMap(Map<String, Integer> usage) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(usage.size());
    for (Map.Entry<String, Integer> entry : usage.entrySet()) {
      byte[] key = RoleListBuilder.wstr(entry.getKey());
      byte[] value = new PacketWriter().u32(entry.getValue()).toByteArray();
      entries.add(Map.entry(key, value));
    }
    return ContainerPayload.mapOf(entries);
  }

  static void handleNpcHuntingEnd(
      P12WaveStateDao dao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || characterId <= 0) {
      overrides.put("EndType", END_TYPE_FAIL);
      return;
    }
    Packet business = unwrapRequestPacket(clientSession, characterId, packet);
    if (business == null) {
      overrides.put("EndType", END_TYPE_FAIL);
      return;
    }
    byte[] body = business.body() == null ? new byte[0] : business.body();
    if (body.length < 4) {
      overrides.put("EndType", END_TYPE_FAIL);
      return;
    }
    int requestedEndType = P12WireDecoders.readIntAt(body, 0);
    if (requestedEndType < END_TYPE_CLEAR || requestedEndType > END_TYPE_ABORT) {
      overrides.put("EndType", END_TYPE_FAIL);
      return;
    }
    long nowMs = clock.millis();
    OnlineClearSnapshot clearSnapshot = captureOnlineClearSnapshot(clientSession);
    HuntingEndOutcome outcome = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      if (resolveAccountIdSafe(conn, clientSession, characterId) == UNRESOLVED_ACCOUNT_ID) {
        return HuntingEndOutcome.rejected();
      }
      return settleNpcHuntingEndAtomic(conn, characterId, clearSnapshot, requestedEndType, nowMs);
    });
    overrides.put("EndType", outcome.endType());
    if (outcome.closed() && outcome.endType() == END_TYPE_CLEAR) {
      dao.incrementProgressionLevel(characterId, "npc_hunting_clears", "DONE", 1);
      if (outcome.progressionChange() != null && outcome.progressionChange().applied()) {
        overrides.put(P12StockSaveBridge.PROGRESSION_SYNC_KEY, outcome.progressionChange());
      }
      if (outcome.goldGranted()) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
    }
  }

  private static Packet unwrapRequestPacket(Session clientSession, int characterId, Packet packet) {
    if (clientSession == null || clientSession.characterId() != characterId || packet == null) {
      return null;
    }
    try {
      return SocialBody.businessPacket(clientSession, packet);
    } catch (BusinessRejectionException rejected) {
      log.warn(
          "[event-stage] rejected request char={} op=0x{}: {}",
          characterId,
          Integer.toHexString(packet.opcode()),
          rejected.getMessage());
      return null;
    }
  }

  private static OnlineClearSnapshot captureOnlineClearSnapshot(Session clientSession) {
    if (clientSession == null || clientSession.channel() == null) {
      return new OnlineClearSnapshot(false, "", false, false, false, false, false, 0);
    }
    String rawStage = clientSession.currentStage();
    String currentStage = rawStage == null ? "" : rawStage.trim();
    boolean inCombatDungeon = isInCombatDungeon(clientSession);
    StageRoom room = clientSession.stageRoom();
    StageCombatState combat = room == null ? null : room.combat();
    boolean settlementDone = combat != null && combat.settlementDone();
    boolean onOwnerLane =
        clientSession.channel().isRegistered() && clientSession.channel().eventLoop().inEventLoop();
    int aliveCount = 0;
    int pendingAliveCount = 0;
    boolean trackedMonsters = false;
    if (combat != null && onOwnerLane) {
      aliveCount = combat.aliveSerials().length;
      pendingAliveCount = combat.pendingAliveCount();
      trackedMonsters = aliveCount > 0
          || pendingAliveCount > 0
          || !combat.monsterSerials().isEmpty()
          || combat.sectorClassified() > 0;
    }
    String runId = clientSession.dungeonRunId();
    boolean hasRunId = runId != null && !runId.isBlank();
    boolean hasCombatInstance = combat != null && (trackedMonsters || hasRunId || settlementDone);
    boolean hasClearedSector = !clientSession.clearedSectors().isEmpty();
    boolean monstersCleared = onOwnerLane && aliveCount == 0 && pendingAliveCount == 0;
    return new OnlineClearSnapshot(
        true,
        currentStage,
        inCombatDungeon,
        hasCombatInstance,
        settlementDone,
        hasClearedSector,
        monstersCleared,
        clientSession.combatHits());
  }

  private static HuntingEndOutcome settleNpcHuntingEndAtomic(
      Connection conn,
      int characterId,
      OnlineClearSnapshot clearSnapshot,
      int requestedEndType,
      long nowMs) throws SQLException {
    ActiveHuntingSession active = loadActiveHuntingSession(conn, characterId);
    if (active == null) {
      return HuntingEndOutcome.rejected();
    }
    if (isHuntingSessionExpiredByTtl(active.startedAt(), nowMs)) {
      archiveHuntingSessionState(conn, characterId, STATE_EXPIRED, nowMs);
      return HuntingEndOutcome.rejected();
    }
    if (requestedEndType == END_TYPE_CLEAR) {
      ClearAuthorization auth = evaluateOnlineHuntingClear(clearSnapshot, active, nowMs);
      if (auth == ClearAuthorization.HARD_REJECT_FAIL_SESSION) {
        archiveHuntingSessionState(conn, characterId, STATE_FAILED, nowMs);
        return HuntingEndOutcome.rejected();
      }
      if (auth == ClearAuthorization.SOFT_REJECT) {
        if (recordSoftReject(characterId, active) > MAX_ONLINE_SOFT_REJECTS) {
          archiveHuntingSessionState(conn, characterId, STATE_FAILED, nowMs);
        }
        return HuntingEndOutcome.rejected();
      }
    }
    if (!archiveHuntingSessionState(conn, characterId, STATE_ENDED, nowMs)) {
      return HuntingEndOutcome.rejected();
    }
    if (requestedEndType != END_TYPE_CLEAR) {
      return new HuntingEndOutcome(true, requestedEndType, false, null, false);
    }
    HuntingRewardResult reward = grantHuntingClearRewardAtomic(conn, characterId, active, nowMs);
    return new HuntingEndOutcome(
        true, END_TYPE_CLEAR, reward.rewardGranted(), reward.progressionChange(), reward.goldGranted());
  }

  private static ClearAuthorization evaluateOnlineHuntingClear(
      OnlineClearSnapshot snapshot, ActiveHuntingSession active, long nowMs) {
    if (!snapshot.online()) {
      return ClearAuthorization.AUTHORIZED;
    }
    if (snapshot.inCombatDungeon() && !active.stageKey().equals(snapshot.currentStage())) {
      return ClearAuthorization.HARD_REJECT_FAIL_SESSION;
    }
    if (!snapshot.inCombatDungeon()) {
      return ClearAuthorization.SOFT_REJECT;
    }
    if (nowMs - active.startedAt() < MIN_ONLINE_CLEAR_DURATION_MS) {
      return ClearAuthorization.SOFT_REJECT;
    }
    if (!snapshot.hasCombatInstance()) {
      return ClearAuthorization.AUTHORIZED;
    }
    boolean hasClearProof = snapshot.settlementDone()
        || (snapshot.hasClearedSector() && snapshot.monstersCleared() && snapshot.combatHits() > 0);
    return hasClearProof ? ClearAuthorization.AUTHORIZED : ClearAuthorization.SOFT_REJECT;
  }

  private static int recordSoftReject(int characterId, ActiveHuntingSession active) {
    SoftRejectCounter updated =
        HUNTING_SOFT_REJECTS.compute(
            characterId,
            (key, existing) -> {
              if (existing != null
                  && existing.startedAt() == active.startedAt()
                  && existing.stageKey().equals(active.stageKey())) {
                return new SoftRejectCounter(
                    active.stageKey(), active.startedAt(), existing.attempts() + 1);
              }
              return new SoftRejectCounter(active.stageKey(), active.startedAt(), 1);
            });
    return updated.attempts();
  }

  private static HuntingRewardResult grantHuntingClearRewardAtomic(
      Connection conn, int characterId, ActiveHuntingSession active, long nowMs)
      throws SQLException {
    LimitRule rule = loadRule(conn, active.stageKey());
    int minLevel = rule == null ? 1 : rule.minLevel();
    int tier = Math.max(1, (minLevel + 9) / 10);
    long expGranted = BASE_HUNTING_CLEAR_EXP * tier;
    long goldGranted = BASE_HUNTING_CLEAR_GOLD * tier;
    if (!insertHuntingRewardLedger(
        conn, characterId, active.stageKey(), active.startedAt(), expGranted, goldGranted, nowMs)) {
      return HuntingRewardResult.none();
    }
    String expEventKey = "npc_hunting:" + active.stageKey() + ":" + active.startedAt();
    CharacterProgressionDao.Change progressionChange =
        StageGradedRewardExp.applyInTx(conn, characterId, expEventKey, HUNTING_EXP_SOURCE, expGranted);
    boolean goldUpdated = applyCharacterGoldDelta(conn, characterId, goldGranted);
    return new HuntingRewardResult(true, progressionChange, goldUpdated);
  }

  private static boolean insertHuntingRewardLedger(
      Connection conn,
      int characterId,
      String stageKey,
      long startedAt,
      long expGranted,
      long goldGranted,
      long nowMs) throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO g12_npc_hunting_reward_ledger "
            + "(character_id, stage_key, started_at, exp_granted, gold_granted, granted_at) "
            + "VALUES (?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageKey);
      ps.setLong(3, startedAt);
      ps.setLong(4, expGranted);
      ps.setLong(5, goldGranted);
      ps.setLong(6, nowMs);
      return ps.executeUpdate() == 1;
    }
  }

  private static void applyCharacterRewardDeltas(
      Connection conn, int characterId, long expDelta, long goldDelta) throws SQLException {
    if (!tableExists(conn, "game_character")) return;
    boolean hasExp = hasTableColumn(conn, "game_character", "exp");
    boolean hasGold = hasTableColumn(conn, "game_character", "gold");
    if (hasExp && expDelta > 0L) {
      updateCharacterColumn(conn,
          "UPDATE game_character SET exp = exp + ? WHERE id = ? AND exp + ? <= 2147483647",
          expDelta, characterId);
    }
    if (hasGold && goldDelta > 0L) {
      updateCharacterColumn(conn,
          "UPDATE game_character SET gold = gold + ? WHERE id = ? AND gold + ? <= 2147483647",
          goldDelta, characterId);
    }
  }

  private static boolean applyCharacterGoldDelta(
      Connection conn, int characterId, long goldDelta) throws SQLException {
    if (goldDelta <= 0L || !tableExists(conn, "game_character") || !hasTableColumn(conn, "game_character", "gold")) {
      return false;
    }
    return updateCharacterColumn(
            conn, "UPDATE game_character SET gold = gold + ? WHERE id = ? AND gold + ? <= 2147483647", goldDelta, characterId)
        > 0;
  }

  private static int updateCharacterColumn(
      Connection conn, String sql, long delta, int characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, delta);
      ps.setInt(2, characterId);
      ps.setLong(3, delta);
      return ps.executeUpdate();
    }
  }

  enum RechallengeEventLimitStatus {
    NOT_CONFIGURED,
    ALLOWED,
    REJECTED
  }

  static boolean hasConfiguredEventLimitRule(Connection conn, String stageContext)
      throws SQLException {
    if (conn == null || stageContext == null || stageContext.isBlank()) {
      return false;
    }
    return loadExplicitRule(conn, stageContext.trim()) != null;
  }

  static RechallengeEventLimitStatus precheckEventLimitForRechallenge(
      P12WaveStateDao dao, int characterId, Session clientSession, String stageContext) {
    if (dao == null
        || dao.database() == null
        || characterId <= 0
        || stageContext == null
        || stageContext.isBlank()) {
      return RechallengeEventLimitStatus.NOT_CONFIGURED;
    }
    String trimmed = stageContext.trim();
    Instant now = clock.instant();
    String today = dayKey(now);
    String thisWeek = weekKey(now);
    try (Connection conn = dao.database().open()) {
      LimitRule rule = loadExplicitRule(conn, trimmed);
      if (rule == null) {
        return RechallengeEventLimitStatus.NOT_CONFIGURED;
      }
      if (!rule.enabled() || !meetsCharacterLevel(conn, characterId, rule.minLevel())) {
        return RechallengeEventLimitStatus.REJECTED;
      }
      long accountId = resolveAccountIdSafe(conn, clientSession, characterId);
      if (accountId == UNRESOLVED_ACCOUNT_ID) {
        return RechallengeEventLimitStatus.REJECTED;
      }
      if (!tableExists(conn, "g12_account_stage_limit_usage")) {
        return RechallengeEventLimitStatus.ALLOWED;
      }
      if (isQuotaExhausted(conn, accountId, rule, today, thisWeek)) {
        return RechallengeEventLimitStatus.REJECTED;
      }
      return RechallengeEventLimitStatus.ALLOWED;
    } catch (SQLException failure) {
      log.warn(
          "[event-stage] rechallenge precheck failed char={} stage={}: {}",
          characterId,
          trimmed,
          failure.getMessage());
      return RechallengeEventLimitStatus.REJECTED;
    }
  }

  static boolean tryConsumeEventLimitForRechallenge(
      P12WaveStateDao dao, int characterId, Session clientSession, String stageContext) {
    if (dao == null
        || dao.database() == null
        || characterId <= 0
        || stageContext == null
        || stageContext.isBlank()) {
      return false;
    }
    String trimmed = stageContext.trim();
    Instant now = clock.instant();
    String today = dayKey(now);
    String thisWeek = weekKey(now);
    long nowMs = now.toEpochMilli();
    return Boolean.TRUE.equals(
        dao.runAtomic(
            true,
            conn -> {
              LimitRule rule = loadExplicitRule(conn, trimmed);
              if (rule == null) {
                return true;
              }
              ensureSchema(conn);
              if (!rule.enabled() || !meetsCharacterLevel(conn, characterId, rule.minLevel())) {
                return false;
              }
              long accountId = resolveAccountIdSafe(conn, clientSession, characterId);
              if (accountId == UNRESOLVED_ACCOUNT_ID) {
                return false;
              }
              if (isQuotaExhausted(conn, accountId, rule, today, thisWeek)) {
                return false;
              }
              String canonicalKey = rule.stageKey();
              archiveHuntingSessionState(conn, characterId, STATE_ENDED, nowMs);
              incrementUsage(conn, accountId, canonicalKey, PERIOD_DAILY, today, nowMs);
              incrementUsage(conn, accountId, canonicalKey, PERIOD_WEEKLY, thisWeek, nowMs);
              openHuntingSession(conn, characterId, canonicalKey, nowMs);
              incrementProgressionLevelAtomic(
                  conn, characterId, "event_stage_runs", canonicalKey, 1, nowMs);
              return true;
            }));
  }

  private static boolean isQuotaExhausted(
      Connection conn, long accountId, LimitRule rule, String today, String thisWeek)
      throws SQLException {
    String canonicalKey = rule.stageKey();
    int dailyUsed = loadUsageCount(conn, accountId, canonicalKey, PERIOD_DAILY, today);
    if (rule.dailyLimit() > 0 && dailyUsed >= rule.dailyLimit()) {
      return true;
    }
    int weeklyUsed = loadUsageCount(conn, accountId, canonicalKey, PERIOD_WEEKLY, thisWeek);
    return rule.weeklyLimit() > 0 && weeklyUsed >= rule.weeklyLimit();
  }

  private static boolean tryConsumeEventEntryAtomic(
      Connection conn,
      long accountId,
      int characterId,
      Session clientSession,
      String stageKey,
      String today,
      String thisWeek,
      long nowMs) throws SQLException {
    LimitRule rule = loadRule(conn, stageKey);
    if (rule == null
        || !rule.enabled()
        || !meetsCharacterLevel(conn, characterId, rule.minLevel())
        || hasActiveHuntingSession(conn, characterId, clientSession, nowMs)) {
      return false;
    }
    if (isQuotaExhausted(conn, accountId, rule, today, thisWeek)) {
      return false;
    }
    String canonicalKey = rule.stageKey();
    incrementUsage(conn, accountId, canonicalKey, PERIOD_DAILY, today, nowMs);
    incrementUsage(conn, accountId, canonicalKey, PERIOD_WEEKLY, thisWeek, nowMs);
    openHuntingSession(conn, characterId, canonicalKey, nowMs);
    incrementProgressionLevelAtomic(conn, characterId, "event_stage_runs", canonicalKey, 1, nowMs);
    return true;
  }

  private static LimitRule loadExplicitRule(Connection conn, String stageKey) throws SQLException {
    if (!tableExists(conn, "g12_account_stage_limit_rule")) {
      return null;
    }
    String sql =
        "SELECT stage_key, daily_limit, weekly_limit, enabled, min_level "
            + "FROM g12_account_stage_limit_rule "
            + "WHERE LOWER(stage_key) = LOWER(?) "
            + "ORDER BY CASE WHEN stage_key = ? THEN 0 ELSE 1 END, stage_key ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageKey);
      ps.setString(2, stageKey);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new LimitRule(
              rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4) != 0, rs.getInt(5));
        }
      }
    }
    return null;
  }

  private static LimitRule loadRule(Connection conn, String stageKey) throws SQLException {
    LimitRule explicit = loadExplicitRule(conn, stageKey);
    if (explicit != null) {
      return explicit;
    }
    String stageInfoKey = lookupRegisteredStageInStageInfo(conn, stageKey);
    if (stageInfoKey != null) {
      return new LimitRule(
          stageInfoKey, DEFAULT_EVENT_DAILY_LIMIT, DEFAULT_EVENT_WEEKLY_LIMIT, true, 1);
    }
    return null;
  }

  private static String lookupRegisteredStageInStageInfo(Connection conn, String stageKey)
      throws SQLException {
    if (isTownStageName(stageKey) || !tableExists(conn, "StageInfo")) {
      return null;
    }
    boolean hasStageType = hasTableColumn(conn, "StageInfo", "StageType");
    String sql = hasStageType
        ? "SELECT Id FROM StageInfo WHERE LOWER(Id) = LOWER(?) "
            + "AND (StageType IS NULL OR UPPER(StageType) != 'VILLAGE') "
            + "ORDER BY CASE WHEN Id = ? THEN 0 ELSE 1 END, Id ASC LIMIT 1"
        : "SELECT Id FROM StageInfo WHERE LOWER(Id) = LOWER(?) "
            + "ORDER BY CASE WHEN Id = ? THEN 0 ELSE 1 END, Id ASC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stageKey);
      ps.setString(2, stageKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void incrementProgressionLevelAtomic(
      Connection conn,
      int characterId,
      String stateKey,
      String stateValue,
      int delta,
      long nowMs) throws SQLException {
    String sql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, ?, ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, "
            + "level_value = level_value + excluded.level_value, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stateKey);
      ps.setString(3, stateValue == null ? "" : stateValue);
      ps.setInt(4, delta);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static boolean meetsCharacterLevel(Connection conn, int characterId, int minLevel)
      throws SQLException {
    if (minLevel <= 1 || !tableExists(conn, "game_character")) {
      return true;
    }
    String sql = "SELECT level FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) >= minLevel;
      }
    }
  }

  private static int loadUsageCount(
      Connection conn, long accountId, String stageKey, String periodType, String periodKey)
      throws SQLException {
    String sql =
        "SELECT used_count FROM g12_account_stage_limit_usage "
            + "WHERE account_id = ? AND stage_key = ? AND period_type = ? AND period_key = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, stageKey);
      ps.setString(3, periodType);
      ps.setString(4, periodKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void incrementUsage(
      Connection conn, long accountId, String stageKey, String periodType, String periodKey, long nowMs)
      throws SQLException {
    String sql =
        "INSERT INTO g12_account_stage_limit_usage "
            + "(account_id, stage_key, period_type, period_key, used_count, updated_at) "
            + "VALUES (?, ?, ?, ?, 1, ?) "
            + "ON CONFLICT(account_id, stage_key, period_type, period_key) DO UPDATE SET "
            + "used_count = used_count + 1, updated_at = excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, stageKey);
      ps.setString(3, periodType);
      ps.setString(4, periodKey);
      ps.setLong(5, nowMs);
      ps.executeUpdate();
    }
  }

  private static boolean hasActiveHuntingSession(
      Connection conn, int characterId, Session clientSession, long nowMs) throws SQLException {
    ActiveHuntingSession active = loadActiveHuntingSession(conn, characterId);
    if (active == null) {
      return false;
    }
    boolean stale = isHuntingSessionExpiredByTtl(active.startedAt(), nowMs)
        || isSessionOutsideHuntingStage(clientSession, active.stageKey());
    if (stale) {
      archiveHuntingSessionState(conn, characterId, STATE_EXPIRED, nowMs);
      return false;
    }
    return true;
  }

  private static ActiveHuntingSession loadActiveHuntingSession(Connection conn, int characterId)
      throws SQLException {
    String sql =
        "SELECT stage_key, started_at FROM g12_npc_hunting_session "
            + "WHERE character_id = ? AND state = 'ACTIVE' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new ActiveHuntingSession(rs.getString(1), rs.getLong(2)) : null;
      }
    }
  }

  static boolean abortActiveHuntingSessionIfPresent(
      P12WaveStateDao dao, int characterId, long nowMs) {
    if (dao == null || dao.database() == null || characterId <= 0) {
      return false;
    }
    long effectiveNow = nowMs > 0L ? nowMs : currentMillis();
    return Boolean.TRUE.equals(
        dao.runAtomic(
            true,
            conn -> {
              if (!tableExists(conn, "g12_npc_hunting_session")) {
                return false;
              }
              return archiveHuntingSessionState(conn, characterId, STATE_ENDED, effectiveNow);
            }));
  }

  private static boolean archiveHuntingSessionState(
      Connection conn, int characterId, String targetState, long nowMs) throws SQLException {
    String sql =
        "UPDATE g12_npc_hunting_session SET state = ?, ended_at = ? "
            + "WHERE character_id = ? AND state = 'ACTIVE'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, targetState);
      ps.setLong(2, nowMs);
      ps.setInt(3, characterId);
      boolean archived = ps.executeUpdate() == 1;
      if (archived) {
        HUNTING_SOFT_REJECTS.remove(characterId);
      }
      return archived;
    }
  }

  private static boolean isHuntingSessionExpiredByTtl(long startedAt, long nowMs) {
    return startedAt <= 0L || (nowMs - startedAt) >= HUNTING_SESSION_TTL_MS;
  }

  private static boolean isSessionOutsideHuntingStage(Session session, String activeStageKey) {
    if (session == null) {
      return false;
    }
    String current = session.currentStage();
    if (current == null || current.isBlank()) {
      return false;
    }
    String trimmed = current.trim();
    return isTownStageName(trimmed) || !trimmed.equals(activeStageKey);
  }

  private static boolean isInCombatDungeon(Session session) {
    if (session == null) {
      return false;
    }
    String stage = session.currentStage();
    return stage != null && !stage.isBlank() && !isTownStageName(stage);
  }

  private static boolean isTownStageName(String stage) {
    if (stage == null || stage.isBlank()) {
      return false;
    }
    String lower = stage.trim().toLowerCase(Locale.ROOT);
    if (lower.contains("stage") || lower.contains("dungeon")) {
      return false;
    }
    return lower.contains("village") || lower.contains("town") || lower.contains("lobby");
  }

  private static boolean hasTableColumn(Connection conn, String tableName, String columnName)
      throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }

  private static void openHuntingSession(
      Connection conn, int characterId, String stageKey, long nowMs) throws SQLException {
    String sql =
        "INSERT INTO g12_npc_hunting_session (character_id, stage_key, state, started_at, ended_at) "
            + "VALUES (?, ?, 'ACTIVE', ?, 0) "
            + "ON CONFLICT(character_id) DO UPDATE SET stage_key = excluded.stage_key, "
            + "state = 'ACTIVE', started_at = excluded.started_at, ended_at = 0 "
            + "WHERE g12_npc_hunting_session.state != 'ACTIVE'";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageKey);
      ps.setLong(3, nowMs);
      ps.executeUpdate();
    }
    HUNTING_SOFT_REJECTS.remove(characterId);
  }

  private static Map<String, Integer> loadPeriodUsage(
      Connection conn, long accountId, String periodType, String periodKey) throws SQLException {
    String sql =
        "SELECT stage_key, used_count FROM g12_account_stage_limit_usage "
            + "WHERE account_id = ? AND period_type = ? AND period_key = ? ORDER BY stage_key ASC";
    LinkedHashMap<String, Integer> result = new LinkedHashMap<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, periodType);
      ps.setString(3, periodKey);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          result.put(rs.getString(1), rs.getInt(2));
        }
      }
    }
    return result;
  }

  private static long resolveAccountIdSafe(Connection conn, Session session, int characterId) {
    try {
      return resolveAccountId(conn, session, characterId);
    } catch (SQLException failure) {
      log.warn("[event-stage] account resolution failed char={}", characterId, failure);
      return UNRESOLVED_ACCOUNT_ID;
    }
  }

  private static long resolveAccountId(Connection conn, Session session, int characterId)
      throws SQLException {
    if (characterId <= 0) {
      return UNRESOLVED_ACCOUNT_ID;
    }
    long sessionAccountId =
        session != null && session.accountId() > 0L ? session.accountId() : UNRESOLVED_ACCOUNT_ID;
    if (!tableExists(conn, "game_character")) {
      return sessionAccountId > 0L ? sessionAccountId : -Math.abs((long) characterId);
    }
    String sql = "SELECT account_id FROM game_character WHERE id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          long dbAccountId = rs.getLong(1);
          if (dbAccountId <= 0L || (sessionAccountId > 0L && sessionAccountId != dbAccountId)) {
            return UNRESOLVED_ACCOUNT_ID;
          }
          return dbAccountId;
        }
      }
    }
    return session != null && session.channel() != null ? UNRESOLVED_ACCOUNT_ID : sessionAccountId;
  }

  private static long resolveAccountIdReadOnly(
      P12WaveStateDao dao, Session session, int characterId) {
    try (Connection conn = dao.database().open()) {
      return resolveAccountId(conn, session, characterId);
    } catch (SQLException failure) {
      log.warn("[event-stage] read-only account resolution failed char={}", characterId, failure);
      return UNRESOLVED_ACCOUNT_ID;
    }
  }

  private static String parseEventStageKey(Packet packet, Session session) {
    byte[] body = packet == null || packet.body() == null ? new byte[0] : packet.body();
    String stageText = P12WireDecoders.tryReadWideStringAt(body, 0).trim();
    if (!stageText.isEmpty() && isSafeIdentifier(stageText)) {
      return stageText;
    }
    if (body.length >= 4) {
      int stageHash = P12WireDecoders.readIntAt(body, 0);
      if (stageHash > 0) {
        return "EVENT_" + stageHash;
      }
    }
    String current = session == null ? null : session.currentStage();
    return current != null && !current.isBlank() && isSafeIdentifier(current.trim())
        ? current.trim()
        : "";
  }

  private static boolean isSafeIdentifier(String value) {
    if (value.isEmpty() || value.length() > 64) {
      return false;
    }
    for (int i = 0; i < value.length(); i++) {
      char ch = value.charAt(i);
      boolean ok = Character.isLetterOrDigit(ch) || ch == '_' || ch == '-' || ch == '.';
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  static boolean tableExists(Connection conn, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
