// 【模块职责】提供活动副本狩猎结算的零冲突防线胶囊：事务外建表缓存、fail-closed 清场判定、严格金币回滚与单调周期键守卫。
// 【上游入口与下游输出】供 StageEventLimitStore 一行接线调用；读写 g12 限次/狩猎会话/奖励台账与 p12_progression_state。
// 【线程模型与不变量】建表按 Database 弱引用缓存并在事务外幂等提交；结算与 npc_hunting_clears 递增同事务原子提交，更新 0 行即抛 BusinessRejectionException 回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更清场判定、金币上限回滚或 0 限次语义后运行 org.jfzr.redteam.race.L086_StageEventHuntingRaceTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.Collections;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterProgressionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.StageEventLimitStore;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;

/**
 * 零冲突活动副本狩猎防线胶囊。
 *
 * <p>封装 {@link StageEventLimitStore} 在 {@code 0x81A0}/{@code 0xEB76} 路径的四类核心修复：
 * 1) 事务外按 {@link Database} 缓存幂等建表；2) {@code !hasCombatInstance} / 非 eventLoop / 零命中
 * fail-closed 清场判定；3) 严格 32 位金币上限回滚与同事务 {@code npc_hunting_clears} 递增；
 * 4) 基于 {@link P12EventConfigStore#monotonicNowMillis(long)} 的日/周周期键及 {@code 0} 限次禁止入场语义。
 */
public final class L086_StageEventHuntingGuard {
  public static final int END_TYPE_CLEAR = 0;
  public static final int END_TYPE_FAIL = 1;
  public static final int END_TYPE_ABORT = 2;
  public static final long BASE_HUNTING_CLEAR_EXP = StageEventLimitStore.BASE_HUNTING_CLEAR_EXP;
  public static final long BASE_HUNTING_CLEAR_GOLD = StageEventLimitStore.BASE_HUNTING_CLEAR_GOLD;
  public static final long MIN_ONLINE_CLEAR_DURATION_MS =
      StageEventLimitStore.MIN_ONLINE_CLEAR_DURATION_MS;
  public static final long HUNTING_SESSION_TTL_MS = StageEventLimitStore.HUNTING_SESSION_TTL_MS;
  public static final int MAX_ONLINE_SOFT_REJECTS = StageEventLimitStore.MAX_ONLINE_SOFT_REJECTS;

  private static final String HUNTING_EXP_SOURCE = "NPC_HUNTING";
  private static final String STATE_ACTIVE = "ACTIVE";
  private static final String STATE_ENDED = "ENDED";
  private static final String STATE_EXPIRED = "EXPIRED";
  private static final String STATE_FAILED = "FAILED";
  private static final String PERIOD_DAILY = "DAILY";
  private static final String PERIOD_WEEKLY = "WEEKLY";

  private static final Object SCHEMA_LOCK = new Object();
  private static final Set<Database> INITIALIZED_DATABASES =
      Collections.newSetFromMap(new WeakHashMap<>());
  private static final ConcurrentHashMap<Integer, SoftRejectCounter> SOFT_REJECTS =
      new ConcurrentHashMap<>();

  private L086_StageEventHuntingGuard() {}

  /** 单调时间基下的 06:00 CST 日/周周期键快照。 */
  public record MonotonicPeriodWindow(
      long monotonicNowMillis, Instant instant, String dayKey, String weekKey) {}

  /** 在线清场核验快照（包含 eventLoop 归属与战斗实例存在性）。 */
  public record StrictClearSnapshot(
      boolean online,
      boolean onOwnerLane,
      String currentStage,
      boolean inCombatDungeon,
      boolean hasCombatInstance,
      boolean settlementDone,
      boolean hasClearedSector,
      boolean monstersCleared,
      int combatHits) {}

  /** 严格清场授权结论。 */
  public enum StrictClearAuthorization {
    AUTHORIZED,
    SOFT_REJECT,
    HARD_REJECT_FAIL_SESSION
  }

  /** 严格狩猎结算结果。 */
  public record StrictHuntingOutcome(
      boolean closed,
      int endType,
      boolean rewardGranted,
      CharacterProgressionDao.Change progressionChange,
      boolean goldGranted,
      long expGranted,
      long goldAmount,
      String rejectReason) {
    public static StrictHuntingOutcome rejected(String reason) {
      return new StrictHuntingOutcome(false, END_TYPE_FAIL, false, null, false, 0L, 0L, reason);
    }
  }

  private record LimitRule(
      String stageKey, int dailyLimit, int weeklyLimit, boolean enabled, int minLevel) {}

  private record ActiveHuntingSession(String stageKey, long startedAt) {}

  private record SoftRejectCounter(String stageKey, long startedAt, int attempts) {}

  /**
   * 事务外按 {@link Database} 缓存幂等创建 g12 限次与狩猎相关表，避免在 {@code runAtomic}
   * 写事务内重复执行 4 条 DDL 或被业务回滚撤销建表。
   */
  public static void ensureSchemaOutsideTx(P12WaveStateDao dao) {
    if (dao == null || dao.database() == null) {
      return;
    }
    Database db = dao.database();
    synchronized (SCHEMA_LOCK) {
      if (INITIALIZED_DATABASES.contains(db)) {
        return;
      }
      try (Connection conn = db.open()) {
        StageEventLimitStore.ensureSchema(conn);
        INITIALIZED_DATABASES.add(db);
      } catch (SQLException failure) {
        throw new IllegalStateException("Failed to ensure stage event hunting schema outside tx", failure);
      }
    }
  }

  /** 查询指定 {@link Database} 是否已完成事务外建表缓存。 */
  public static boolean isSchemaCached(Database db) {
    if (db == null) {
      return false;
    }
    synchronized (SCHEMA_LOCK) {
      return INITIALIZED_DATABASES.contains(db);
    }
  }

  /** 清理指定 {@link Database} 的建表缓存（仅供测试隔离使用）。 */
  public static void clearSchemaCacheForTesting(Database db) {
    if (db == null) {
      return;
    }
    synchronized (SCHEMA_LOCK) {
      INITIALIZED_DATABASES.remove(db);
    }
  }

  /** 清理指定角色的软拒绝计数（仅供测试隔离使用）。 */
  public static void clearSoftRejectsForTesting(int characterId) {
    SOFT_REJECTS.remove(characterId);
  }

  /**
   * 通过 {@link P12EventConfigStore#monotonicNowMillis(long)} 推进单调时钟并计算 06:00 CST 日/周周期键，
   * 防止跨 06:00 CST 时钟回拨重置限次配额。
   */
  public static MonotonicPeriodWindow captureMonotonicPeriodWindow(Clock clock) {
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;
    return captureMonotonicPeriodWindow(effectiveClock.millis());
  }

  /** 使用指定原始毫秒时间戳推进单调高水位并派生 06:00 CST 日/周周期键。 */
  public static MonotonicPeriodWindow captureMonotonicPeriodWindow(long rawNowMillis) {
    long monotonicMs = P12EventConfigStore.monotonicNowMillis(rawNowMillis);
    Instant instant = Instant.ofEpochMilli(monotonicMs);
    String dayKey = DailyGrants.businessDay(instant).toString();
    String weekKey = DailyGrants.businessWeek(instant).toString();
    return new MonotonicPeriodWindow(monotonicMs, instant, dayKey, weekKey);
  }

  /**
   * 修复 {@code dailyLimit == 0} / {@code weeklyLimit == 0} 语义反转：
   * 仅负值表示无限制，{@code 0} 严格表示禁止入场，正值要求 {@code usedCount < limit}。
   */
  public static boolean isQuotaAllowed(int limit, int usedCount) {
    if (limit < 0) {
      return true;
    }
    if (limit == 0) {
      return false;
    }
    return usedCount < limit;
  }

  /** 在当前线程采集在线会话的严格清场快照。 */
  public static StrictClearSnapshot captureStrictOnlineClearSnapshot(Session clientSession) {
    if (clientSession == null || clientSession.channel() == null) {
      return new StrictClearSnapshot(false, false, "", false, false, false, false, false, 0);
    }
    String rawStage = clientSession.currentStage();
    String currentStage = rawStage == null ? "" : rawStage.trim();
    boolean inCombatDungeon = isInCombatDungeon(currentStage);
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
      trackedMonsters =
          aliveCount > 0
              || pendingAliveCount > 0
              || !combat.monsterSerials().isEmpty()
              || combat.sectorClassified() > 0;
    }
    String runId = clientSession.dungeonRunId();
    boolean hasRunId = runId != null && !runId.isBlank();
    boolean hasCombatInstance = combat != null && (trackedMonsters || hasRunId || settlementDone);
    boolean hasClearedSector = !clientSession.clearedSectors().isEmpty();
    boolean monstersCleared = onOwnerLane && aliveCount == 0 && pendingAliveCount == 0;
    return new StrictClearSnapshot(
        true,
        onOwnerLane,
        currentStage,
        inCombatDungeon,
        hasCombatInstance,
        settlementDone,
        hasClearedSector,
        monstersCleared,
        clientSession.combatHits());
  }

  /**
   * fail-closed 清场判定：
   * 拒绝离线/缺失通道、非 eventLoop 缺失权威战斗快照、{@code !hasCombatInstance}、
   * {@code combatHits <= 0}、时长不足 {@link #MIN_ONLINE_CLEAR_DURATION_MS} 或清怪证据不完整的请求。
   */
  public static StrictClearAuthorization evaluateStrictOnlineClear(
      StrictClearSnapshot snapshot, String activeStageKey, long startedAtMs, long nowMs) {
    if (snapshot == null || activeStageKey == null || activeStageKey.isBlank()) {
      return StrictClearAuthorization.HARD_REJECT_FAIL_SESSION;
    }
    if (!snapshot.online()) {
      return StrictClearAuthorization.SOFT_REJECT;
    }
    if (snapshot.inCombatDungeon() && !activeStageKey.equals(snapshot.currentStage())) {
      return StrictClearAuthorization.HARD_REJECT_FAIL_SESSION;
    }
    if (!snapshot.inCombatDungeon()) {
      return StrictClearAuthorization.SOFT_REJECT;
    }
    if (nowMs - startedAtMs < MIN_ONLINE_CLEAR_DURATION_MS) {
      return StrictClearAuthorization.SOFT_REJECT;
    }
    if (!snapshot.onOwnerLane()) {
      return StrictClearAuthorization.SOFT_REJECT;
    }
    if (!snapshot.hasCombatInstance()) {
      return StrictClearAuthorization.SOFT_REJECT;
    }
    if (snapshot.combatHits() <= 0) {
      return StrictClearAuthorization.SOFT_REJECT;
    }
    boolean hasClearProof =
        snapshot.settlementDone() || (snapshot.hasClearedSector() && snapshot.monstersCleared());
    return hasClearProof
        ? StrictClearAuthorization.AUTHORIZED
        : StrictClearAuthorization.SOFT_REJECT;
  }

  /** 便捷重载：直接从 {@link Session} 采集快照并执行 fail-closed 清场判定。 */
  public static StrictClearAuthorization evaluateStrictOnlineClear(
      Session clientSession, String activeStageKey, long startedAtMs, long nowMs) {
    return evaluateStrictOnlineClear(
        captureStrictOnlineClearSnapshot(clientSession), activeStageKey, startedAtMs, nowMs);
  }

  /**
   * 事务内严格入账金币：更新行数不为 1（含 32 位上限溢出或角色不存在）时立即抛
   * {@link BusinessRejectionException}，触发外层 SQLite 事务整单回滚，杜绝静默吞奖。
   */
  public static boolean grantGoldStrictInTx(Connection conn, int characterId, long goldDelta)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (goldDelta < 0L) {
      throw new BusinessRejectionException("invalid negative hunting gold reward: " + goldDelta);
    }
    if (goldDelta == 0L) {
      return false;
    }
    if (characterId <= 0
        || !TradeModels.tableExists(conn, "game_character")
        || !TradeModels.columnExists(conn, "game_character", "gold")) {
      throw new BusinessRejectionException("hunting reward character unavailable: " + characterId);
    }
    if (goldDelta > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("wallet ceiling exceeded for hunting reward");
    }
    long ceiling = Integer.MAX_VALUE - goldDelta;
    boolean hasUpdatedAt = TradeModels.columnExists(conn, "game_character", "updated_at");
    String sql =
        hasUpdatedAt
            ? "UPDATE game_character SET gold = gold + ?, updated_at = datetime('now') "
                + "WHERE id = ? AND typeof(gold) = 'integer' AND gold BETWEEN 0 AND ?"
            : "UPDATE game_character SET gold = gold + ? "
                + "WHERE id = ? AND typeof(gold) = 'integer' AND gold BETWEEN 0 AND ?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, goldDelta);
      stmt.setInt(2, characterId);
      stmt.setLong(3, ceiling);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("wallet ceiling exceeded for hunting reward");
      }
      return true;
    }
  }

  /**
   * 单事务严格原子结算狩猎奖励：
   * 校验会话存活与 fail-closed 清场授权，归档 {@code STATE_ENDED}，按原版公式
   * （经验 {@code 2000 * tier}、金币 {@code 5000 * tier}）写入奖励台账、入账经验与金币，
   * 并在同一事务内原子递增 {@code npc_hunting_clears}。金币超上限或台账冲突时抛
   * {@link BusinessRejectionException} 触发整单回滚。
   */
  public static StrictHuntingOutcome settleHuntingRewardStrictInTx(
      Connection conn,
      int characterId,
      StrictClearSnapshot clearSnapshot,
      int requestedEndType,
      long nowMs)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (characterId <= 0
        || requestedEndType < END_TYPE_CLEAR
        || requestedEndType > END_TYPE_ABORT) {
      return StrictHuntingOutcome.rejected("invalid_request");
    }
    ActiveHuntingSession active = loadActiveHuntingSession(conn, characterId);
    if (active == null) {
      return StrictHuntingOutcome.rejected("no_active_session");
    }
    if (isHuntingSessionExpiredByTtl(active.startedAt(), nowMs)) {
      archiveHuntingSessionState(conn, characterId, STATE_EXPIRED, nowMs);
      return StrictHuntingOutcome.rejected("session_expired");
    }
    if (requestedEndType == END_TYPE_CLEAR) {
      StrictClearAuthorization auth =
          evaluateStrictOnlineClear(clearSnapshot, active.stageKey(), active.startedAt(), nowMs);
      if (auth == StrictClearAuthorization.HARD_REJECT_FAIL_SESSION) {
        archiveHuntingSessionState(conn, characterId, STATE_FAILED, nowMs);
        return StrictHuntingOutcome.rejected("hard_reject_wrong_stage");
      }
      if (auth == StrictClearAuthorization.SOFT_REJECT) {
        if (recordSoftReject(characterId, active) > MAX_ONLINE_SOFT_REJECTS) {
          archiveHuntingSessionState(conn, characterId, STATE_FAILED, nowMs);
          return StrictHuntingOutcome.rejected("soft_reject_limit_exceeded");
        }
        return StrictHuntingOutcome.rejected("soft_reject_clear_not_verified");
      }
    }
    if (!archiveHuntingSessionState(conn, characterId, STATE_ENDED, nowMs)) {
      return StrictHuntingOutcome.rejected("session_already_closed");
    }
    if (requestedEndType != END_TYPE_CLEAR) {
      return new StrictHuntingOutcome(true, requestedEndType, false, null, false, 0L, 0L, "");
    }
    LimitRule rule = loadRule(conn, active.stageKey());
    int minLevel = rule == null ? 1 : rule.minLevel();
    int tier = Math.max(1, (minLevel + 9) / 10);
    long expGranted = BASE_HUNTING_CLEAR_EXP * tier;
    long goldGranted = BASE_HUNTING_CLEAR_GOLD * tier;
    if (!insertHuntingRewardLedger(
        conn, characterId, active.stageKey(), active.startedAt(), expGranted, goldGranted, nowMs)) {
      throw new BusinessRejectionException("duplicate hunting reward ledger");
    }
    String expEventKey = "npc_hunting:" + active.stageKey() + ":" + active.startedAt();
    CharacterProgressionDao.Change progressionChange =
        applyHuntingExpInTx(conn, characterId, expEventKey, expGranted);
    boolean goldUpdated = grantGoldStrictInTx(conn, characterId, goldGranted);
    incrementProgressionLevelInTx(conn, characterId, "npc_hunting_clears", "DONE", 1, nowMs);
    return new StrictHuntingOutcome(
        true,
        END_TYPE_CLEAR,
        true,
        progressionChange,
        goldUpdated,
        expGranted,
        goldGranted,
        "");
  }

  /**
   * 完整受保护的狩猎结算入口：事务外缓存建表 + 单调时钟 + {@code runAtomic} 严格回滚。
   * 捕获 {@link BusinessRejectionException} 后返回拒绝结果，由 {@code runAtomic} 保证整单回滚。
   */
  public static StrictHuntingOutcome handleNpcHuntingEndStrict(
      P12WaveStateDao dao,
      int characterId,
      StrictClearSnapshot clearSnapshot,
      int requestedEndType,
      Clock clock) {
    if (dao == null || characterId <= 0) {
      return StrictHuntingOutcome.rejected("invalid_dao_or_character");
    }
    ensureSchemaOutsideTx(dao);
    MonotonicPeriodWindow window = captureMonotonicPeriodWindow(clock);
    try {
      return dao.runAtomic(
          true,
          conn ->
              settleHuntingRewardStrictInTx(
                  conn, characterId, clearSnapshot, requestedEndType, window.monotonicNowMillis()));
    } catch (BusinessRejectionException rejected) {
      return StrictHuntingOutcome.rejected(rejected.getMessage());
    }
  }

  /**
   * 事务内严格限次消费与狩猎会话开启：应用修复后的 0 限次禁止语义与单调日/周周期键。
   */
  public static boolean tryConsumeEventEntryStrictInTx(
      Connection conn,
      long accountId,
      int characterId,
      Session clientSession,
      String stageKey,
      MonotonicPeriodWindow window)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    Objects.requireNonNull(window, "window");
    if (accountId <= 0L || characterId <= 0 || stageKey == null || stageKey.isBlank()) {
      return false;
    }
    LimitRule rule = loadRule(conn, stageKey.trim());
    if (rule == null
        || !rule.enabled()
        || !meetsCharacterLevel(conn, characterId, rule.minLevel())
        || hasActiveHuntingSession(conn, characterId, clientSession, window.monotonicNowMillis())) {
      return false;
    }
    String canonicalKey = rule.stageKey();
    int dailyUsed = loadUsageCount(conn, accountId, canonicalKey, PERIOD_DAILY, window.dayKey());
    if (!isQuotaAllowed(rule.dailyLimit(), dailyUsed)) {
      return false;
    }
    int weeklyUsed = loadUsageCount(conn, accountId, canonicalKey, PERIOD_WEEKLY, window.weekKey());
    if (!isQuotaAllowed(rule.weeklyLimit(), weeklyUsed)) {
      return false;
    }
    long nowMs = window.monotonicNowMillis();
    incrementUsage(conn, accountId, canonicalKey, PERIOD_DAILY, window.dayKey(), nowMs);
    incrementUsage(conn, accountId, canonicalKey, PERIOD_WEEKLY, window.weekKey(), nowMs);
    openHuntingSession(conn, characterId, canonicalKey, nowMs);
    incrementProgressionLevelInTx(conn, characterId, "event_stage_runs", canonicalKey, 1, nowMs);
    return true;
  }

  /**
   * 配置活动副本限次规则（事务外建表缓存，保留负值作为“无限制”、0 作为“禁止入场”）。
   */
  public static void configureStageLimitRuleStrict(
      P12WaveStateDao dao,
      String stageKey,
      int dailyLimit,
      int weeklyLimit,
      boolean enabled,
      int minLevel) {
    if (dao == null || stageKey == null || stageKey.isBlank()) {
      return;
    }
    ensureSchemaOutsideTx(dao);
    String safeKey = stageKey.trim();
    dao.runAtomic(
        true,
        conn -> {
          String sql =
              "INSERT INTO g12_account_stage_limit_rule "
                  + "(stage_key, daily_limit, weekly_limit, enabled, min_level) "
                  + "VALUES (?, ?, ?, ?, ?) "
                  + "ON CONFLICT(stage_key) DO UPDATE SET "
                  + "daily_limit = excluded.daily_limit, "
                  + "weekly_limit = excluded.weekly_limit, "
                  + "enabled = excluded.enabled, "
                  + "min_level = excluded.min_level";
          try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, safeKey);
            ps.setInt(2, dailyLimit);
            ps.setInt(3, weeklyLimit);
            ps.setInt(4, enabled ? 1 : 0);
            ps.setInt(5, Math.max(1, minLevel));
            ps.executeUpdate();
          }
          return null;
        });
  }

  private static int recordSoftReject(int characterId, ActiveHuntingSession active) {
    SoftRejectCounter updated =
        SOFT_REJECTS.compute(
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

  private static CharacterProgressionDao.Change applyHuntingExpInTx(
      Connection conn, int characterId, String expEventKey, long expDelta) throws SQLException {
    if (expDelta <= 0L
        || !TradeModels.tableExists(conn, "game_character")
        || !TradeModels.columnExists(conn, "game_character", "exp")) {
      return null;
    }
    if (hasFullProgressionSchema(conn)) {
      try {
        return CharacterProgressionDao.grant(
            conn, characterId, expEventKey, expDelta, HUNTING_EXP_SOURCE);
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (Exception failure) {
        throw new SQLException("Failed to grant hunting exp", failure);
      }
    }
    return applyMinimalExpInTx(conn, characterId, expDelta);
  }

  private static boolean hasFullProgressionSchema(Connection conn) throws SQLException {
    return TradeModels.columnExists(conn, "game_character", "level")
        && TradeModels.columnExists(conn, "game_character", "class_id")
        && TradeModels.columnExists(conn, "game_character", "updated_at")
        && TradeModels.tableExists(conn, "character_progression")
        && TradeModels.tableExists(conn, "character_exp_event")
        && TradeModels.tableExists(conn, "character_exp_curve")
        && TradeModels.tableExists(conn, "gameplay_setting")
        && TradeModels.tableExists(conn, "SkillPointPerLevelInfo")
        && TradeModels.tableExists(conn, "SkillPointInfo")
        && TradeModels.tableExists(conn, "ClassInfo");
  }

  private static CharacterProgressionDao.Change applyMinimalExpInTx(
      Connection conn, int characterId, long expDelta) throws SQLException {
    boolean hasLevel = TradeModels.columnExists(conn, "game_character", "level");
    String selectSql =
        hasLevel
            ? "SELECT level, exp FROM game_character WHERE id = ? LIMIT 1"
            : "SELECT 1, exp FROM game_character WHERE id = ? LIMIT 1";
    int beforeLevel;
    long beforeExp;
    try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        beforeLevel = Math.max(1, rs.getInt(1));
        beforeExp = Math.max(0L, rs.getLong(2));
      }
    }
    long afterExp = Math.addExact(beforeExp, expDelta);
    String updateSql = "UPDATE game_character SET exp = ? WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(updateSql)) {
      ps.setLong(1, afterExp);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
    CharacterProgressionDao.State before = new CharacterProgressionDao.State(beforeLevel, beforeExp, 0);
    CharacterProgressionDao.State after = new CharacterProgressionDao.State(beforeLevel, afterExp, 0);
    return new CharacterProgressionDao.Change(true, before, after, expDelta);
  }

  private static boolean insertHuntingRewardLedger(
      Connection conn,
      int characterId,
      String stageKey,
      long startedAt,
      long expGranted,
      long goldGranted,
      long nowMs)
      throws SQLException {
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

  private static void incrementProgressionLevelInTx(
      Connection conn,
      int characterId,
      String stateKey,
      String stateValue,
      int delta,
      long nowMs)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_progression_state")) {
      return;
    }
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

  private static LimitRule loadRule(Connection conn, String stageKey) throws SQLException {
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
    String stageInfoKey = lookupRegisteredStageInStageInfo(conn, stageKey);
    if (stageInfoKey != null) {
      return new LimitRule(
          stageInfoKey,
          StageEventLimitStore.DEFAULT_EVENT_DAILY_LIMIT,
          StageEventLimitStore.DEFAULT_EVENT_WEEKLY_LIMIT,
          true,
          1);
    }
    return null;
  }

  private static String lookupRegisteredStageInStageInfo(Connection conn, String stageKey)
      throws SQLException {
    if (isTownStageName(stageKey) || !TradeModels.tableExists(conn, "StageInfo")) {
      return null;
    }
    boolean hasStageType = TradeModels.columnExists(conn, "StageInfo", "StageType");
    String sql =
        hasStageType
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

  private static boolean meetsCharacterLevel(Connection conn, int characterId, int minLevel)
      throws SQLException {
    if (minLevel <= 1 || !TradeModels.tableExists(conn, "game_character")) {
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
      Connection conn,
      long accountId,
      String stageKey,
      String periodType,
      String periodKey,
      long nowMs)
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
    boolean stale =
        isHuntingSessionExpiredByTtl(active.startedAt(), nowMs)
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
    SOFT_REJECTS.remove(characterId);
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
        SOFT_REJECTS.remove(characterId);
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

  private static boolean isInCombatDungeon(String stage) {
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
}
