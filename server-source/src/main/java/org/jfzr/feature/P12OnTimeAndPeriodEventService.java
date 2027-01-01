/* 【模块职责】独立管理在线定时、保持连接累计时长、通用/周期领奖与生效活动管理的持久化状态机与发奖。
 * 【上游入口与下游输出】P12EventSessionService 委派 9 条活动路由；读写独立表及库存/钱包并回填原生字段与同步标记。
 * 【线程模型与不变量】DDL 在事务外由 ensureSchema 幂等提交；业务写经 runAtomic(true) 原子提交或整笔回滚，06:00 CST 日去重。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更协议解码、配置校验或发奖后运行 P12LoopC11EventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.Function;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.redteam.guards.L083_PeriodEventRolloverGuard;
import org.jfzr.redteam.guards.L086_OnTimeStateGuard;
import org.jfzr.redteam.guards.L086_OnTimeStateGuard.ActivationResolution;
import org.jfzr.redteam.guards.L086_OnTimeStateGuard.DisconnectPauseResolution;

/** Independent state machine and reward service for the 9 Wave 5 OnTime/Period/Effective event routes. */
public final class P12OnTimeAndPeriodEventService {
  public static final int OP_ADD_ONTIME_EVENT = 0x486D;
  public static final int OP_REQUEST_ONTIME_EVENT = 0x78AA;
  public static final int OP_REMOVE_ONTIME_EVENT = 0x0ABE;
  public static final int OP_START_KEEP_CONNECTION_EVENT = 0x3243;
  public static final int OP_END_KEEP_CONNECTION_EVENT = 0xD55C;
  public static final int OP_REQUEST_EVENT_REWARD = 0x0AC7;
  public static final int OP_REQUEST_PERIOD_EVENTS_REWARD = 0x566E;
  public static final int OP_ADD_EFFECTIVE_EVENT = 0x58BC;
  public static final int OP_REMOVE_EFFECTIVE_EVENT = 0x920A;

  public static final int RESULT_OK = 0;
  public static final int RESULT_REJECTED = 1;

  private static final String TABLE_ONTIME = "p12_event_ontime_state";
  private static final String TABLE_REWARD_CFG = "p12_event_reward_config";
  private static final String COL_BUSINESS_DAY = "business_day_cst";

  private static final String DDL_ONTIME =
      "CREATE TABLE IF NOT EXISTS p12_event_ontime_state ("
          + "character_id INTEGER NOT NULL, event_key TEXT NOT NULL, "
          + "event_kind TEXT NOT NULL DEFAULT 'ONTIME' CHECK(event_kind IN ('ONTIME','EFFECTIVE','KEEP_CONN')), "
          + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK(status IN ('ACTIVE','PAUSED','REMOVED')), "
          + "started_at_ms INTEGER NOT NULL DEFAULT 0 CHECK(started_at_ms >= 0), "
          + "accumulated_seconds INTEGER NOT NULL DEFAULT 0 CHECK(accumulated_seconds >= 0), "
          + "updated_at INTEGER NOT NULL, "
          + "business_day_cst TEXT NOT NULL DEFAULT '', "
          + "PRIMARY KEY (character_id, event_key))";

  private static final String DDL_ADD_BUSINESS_DAY_COL =
      "ALTER TABLE p12_event_ontime_state ADD COLUMN business_day_cst TEXT NOT NULL DEFAULT ''";

  private static final String DDL_CLAIM =
      "CREATE TABLE IF NOT EXISTS p12_event_period_claim ("
          + "character_id INTEGER NOT NULL, event_key TEXT NOT NULL, "
          + "reward_tier INTEGER NOT NULL DEFAULT 0 CHECK(reward_tier >= 0), "
          + "business_day_cst TEXT NOT NULL, item_id TEXT NOT NULL DEFAULT '', "
          + "item_count INTEGER NOT NULL DEFAULT 0 CHECK(item_count >= 0), "
          + "gold_amount INTEGER NOT NULL DEFAULT 0 CHECK(gold_amount >= 0), "
          + "claimed_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, event_key, reward_tier, business_day_cst))";

  private static final String DDL_REWARD_CFG =
      "CREATE TABLE IF NOT EXISTS p12_event_reward_config ("
          + "event_key TEXT NOT NULL, reward_tier INTEGER NOT NULL DEFAULT 0 CHECK(reward_tier >= 0), "
          + "item_id TEXT NOT NULL DEFAULT '', item_count INTEGER NOT NULL DEFAULT 0 CHECK(item_count >= 0), "
          + "gold_amount INTEGER NOT NULL DEFAULT 0 CHECK(gold_amount >= 0), "
          + "min_online_seconds INTEGER NOT NULL DEFAULT 0 CHECK(min_online_seconds >= 0), "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY (event_key, reward_tier))";

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();
  private static final P12OnTimeAndPeriodEventService DEFAULT_INSTANCE =
      new P12OnTimeAndPeriodEventService(Clock.systemUTC());

  private final Clock clock;

  public record OnTimeState(
      int characterId, String eventKey, String eventKind, String status,
      long startedAtMs, long accumulatedSeconds, long updatedAt, String businessDayCst) {
    public OnTimeState(
        int characterId, String eventKey, String eventKind, String status,
        long startedAtMs, long accumulatedSeconds, long updatedAt) {
      this(characterId, eventKey, eventKind, status, startedAtMs, accumulatedSeconds, updatedAt, "");
    }
  }

  public record EventRewardConfig(
      String eventKey, int rewardTier, String itemId, int itemCount, long goldAmount, int minOnlineSeconds) {}

  private record EventRequest(String eventKey, int rewardTier, boolean valid) {}

  private record GrantSync(
      boolean accepted, boolean goldUpdated, List<P12StockSaveBridge.InventorySlotSync> slots) {
    static final GrantSync NONE = new GrantSync(true, false, List.of());
    static final GrantSync REJECTED = new GrantSync(false, false, List.of());
  }

  public P12OnTimeAndPeriodEventService() {
    this(Clock.systemUTC());
  }

  public P12OnTimeAndPeriodEventService(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public static P12OnTimeAndPeriodEventService defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  public static boolean handleDefault(
      P12WaveStateDao stateDao, int characterId, int opcode, Packet packet, Map<String, Object> overrides) {
    return DEFAULT_INSTANCE.handle(stateDao, characterId, opcode, packet, overrides);
  }

  public static boolean supports(int opcode) {
    return switch (opcode) {
      case OP_ADD_ONTIME_EVENT, OP_REQUEST_ONTIME_EVENT, OP_REMOVE_ONTIME_EVENT,
          OP_START_KEEP_CONNECTION_EVENT, OP_END_KEEP_CONNECTION_EVENT,
          OP_REQUEST_EVENT_REWARD, OP_REQUEST_PERIOD_EVENTS_REWARD,
          OP_ADD_EFFECTIVE_EVENT, OP_REMOVE_EFFECTIVE_EVENT -> true;
      default -> false;
    };
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(DDL_ONTIME);
      stmt.execute(DDL_CLAIM);
      stmt.execute(DDL_REWARD_CFG);
    }
    if (!TradeModels.columnExists(connection, TABLE_ONTIME, COL_BUSINESS_DAY)) {
      try (Statement stmt = connection.createStatement()) {
        stmt.execute(DDL_ADD_BUSINESS_DAY_COL);
      }
    }
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
    Objects.requireNonNull(stateDao, "stateDao");
    Database db = stateDao.database();
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(db))) {
        return;
      }
      stateDao.runAtomic(true, conn -> {
        ensureSchema(conn);
        return Boolean.TRUE;
      });
      SCHEMA_READY.put(db, Boolean.TRUE);
    }
  }

  /** Registers or updates a config-table reward for an event tier (no hardcoded rewards in code). */
  public static void configureReward(
      P12WaveStateDao stateDao, String eventKey, int rewardTier,
      String itemId, int itemCount, long goldAmount, int minOnlineSeconds) {
    if (stateDao == null || !isValidKey(eventKey) || rewardTier < 0 || itemCount < 0
        || goldAmount < 0L || minOnlineSeconds < 0 || (itemCount == 0 && goldAmount == 0L)) {
      throw new IllegalArgumentException("Invalid event reward config");
    }
    String safeItem = itemId == null ? "" : itemId.trim();
    if (itemCount > 0 && safeItem.isEmpty()) {
      throw new IllegalArgumentException("Item ID required when itemCount > 0");
    }
    ensureSchema(stateDao);
    long now = System.currentTimeMillis();
    String sql = "INSERT INTO p12_event_reward_config "
        + "(event_key, reward_tier, item_id, item_count, gold_amount, min_online_seconds, updated_at) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(event_key, reward_tier) DO UPDATE SET "
        + "item_id=excluded.item_id, item_count=excluded.item_count, gold_amount=excluded.gold_amount, "
        + "min_online_seconds=excluded.min_online_seconds, updated_at=excluded.updated_at";
    stateDao.runAtomic(true, conn -> {
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, eventKey);
        ps.setInt(2, rewardTier);
        ps.setString(3, safeItem);
        ps.setInt(4, itemCount);
        ps.setLong(5, goldAmount);
        ps.setInt(6, minOnlineSeconds);
        ps.setLong(7, now);
        ps.executeUpdate();
      }
      return Boolean.TRUE;
    });
  }

  public boolean handle(
      P12WaveStateDao stateDao, int characterId, int opcode, Packet packet, Map<String, Object> overrides) {
    if (!supports(opcode)) {
      return false;
    }
    if (stateDao == null || stateDao.database() == null || characterId <= 0 || packet == null) {
      rejectOpcode(opcode, overrides);
      return true;
    }
    switch (opcode) {
      case OP_ADD_ONTIME_EVENT -> handleActivate(stateDao, characterId, packet, overrides, "ONTIME", false);
      case OP_REQUEST_ONTIME_EVENT -> handleRequestOnTimeEvents(stateDao, characterId, packet, overrides);
      case OP_REMOVE_ONTIME_EVENT -> handleRemove(stateDao, characterId, packet, overrides, false);
      case OP_START_KEEP_CONNECTION_EVENT -> handleActivate(stateDao, characterId, packet, overrides, "KEEP_CONN", true);
      case OP_END_KEEP_CONNECTION_EVENT -> handleRewardPath(stateDao, characterId, packet, overrides, true);
      case OP_REQUEST_EVENT_REWARD, OP_REQUEST_PERIOD_EVENTS_REWARD ->
          handleRewardPath(stateDao, characterId, packet, overrides, false);
      case OP_ADD_EFFECTIVE_EVENT -> handleActivate(stateDao, characterId, packet, overrides, "EFFECTIVE", false);
      case OP_REMOVE_EFFECTIVE_EVENT -> handleRemove(stateDao, characterId, packet, overrides, true);
      default -> { return false; }
    }
    return true;
  }

  public static int onDisconnect(P12WaveStateDao stateDao, int characterId) {
    return DEFAULT_INSTANCE.pauseActiveOnDisconnect(stateDao, characterId);
  }

  public int pauseActiveOnDisconnect(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0) {
      return 0;
    }
    return stateDao.runAtomic(true, conn -> pauseActiveOnDisconnectInTx(conn, characterId));
  }

  private int pauseActiveOnDisconnectInTx(Connection conn, int characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_ONTIME)) {
      return 0;
    }
    boolean hasBusinessDayCol = TradeModels.columnExists(conn, TABLE_ONTIME, COL_BUSINESS_DAY);
    List<OnTimeState> activeStates = selectActiveStates(conn, characterId, hasBusinessDayCol);
    if (activeStates.isEmpty()) {
      return 0;
    }
    long txNow = clock.millis();
    String currentDay = L086_OnTimeStateGuard.resolveCstBusinessDay(txNow);
    for (OnTimeState state : activeStates) {
      DisconnectPauseResolution paused = L086_OnTimeStateGuard.computeDisconnectPause(
          state.status(),
          state.startedAtMs(),
          state.accumulatedSeconds(),
          effectiveUpdatedAt(state),
          currentDay,
          txNow,
          businessDayResolverFor(state));
      updatePausedStateOnDisconnect(conn, state, paused, currentDay, hasBusinessDayCol);
    }
    return activeStates.size();
  }

  public OnTimeState loadStateReadOnly(P12WaveStateDao stateDao, int characterId, String eventKey) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0 || !isValidKey(eventKey)) {
      return null;
    }
    try (Connection conn = stateDao.database().open()) {
      if (!TradeModels.tableExists(conn, TABLE_ONTIME)) {
        return null;
      }
      boolean hasBusinessDayCol = TradeModels.columnExists(conn, TABLE_ONTIME, COL_BUSINESS_DAY);
      return selectState(conn, characterId, eventKey, hasBusinessDayCol);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read p12_event_ontime_state", failure);
    }
  }

  private void handleActivate(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      String defaultKind, boolean preserveOnTimeKind) {
    EventRequest req = parseRequest(packet.body(), false);
    long preNow = clock.millis();
    if (!req.valid() || !P12EventConfigStore.isEventActive(stateDao, req.eventKey(), preNow)) {
      overrides.put("Result", RESULT_REJECTED);
      return;
    }
    ensureSchema(stateDao);
    try {
      stateDao.runAtomic(true, conn -> {
        long txNow = clock.millis();
        L083_PeriodEventRolloverGuard.requireEventActiveInTx(conn, req.eventKey(), txNow);
        String currentDay = L086_OnTimeStateGuard.resolveCstBusinessDay(txNow);
        OnTimeState prev = selectState(conn, characterId, req.eventKey(), true);
        long prevAcc = (prev == null || L086_OnTimeStateGuard.STATUS_REMOVED.equals(prev.status()))
            ? 0L : prev.accumulatedSeconds();
        ActivationResolution next = L086_OnTimeStateGuard.resolveActivation(
            prev == null ? null : prev.status(),
            prev == null ? 0L : prev.startedAtMs(),
            prevAcc,
            effectiveUpdatedAt(prev),
            txNow,
            currentDay,
            businessDayResolverFor(prev));
        String kind = (preserveOnTimeKind && prev != null && "ONTIME".equals(prev.eventKind()))
            ? "ONTIME" : defaultKind;
        upsertState(conn, characterId, req.eventKey(), kind, next.status(),
            next.startedAtMs(), next.accumulatedSeconds(), next.updatedAtMs(), currentDay);
        return Boolean.TRUE;
      });
      overrides.put("Result", RESULT_OK);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", RESULT_REJECTED);
    }
  }

  private void handleRequestOnTimeEvents(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body();
    String filterKey = null;
    if (body != null && body.length > 0) {
      EventRequest req = parseRequest(body, false);
      if (!req.valid()) {
        rejectOpcode(OP_REQUEST_ONTIME_EVENT, overrides);
        return;
      }
      filterKey = req.eventKey();
    }
    List<String> registered = queryActiveOnTimeKeysReadOnly(stateDao, characterId, filterKey, clock.millis());
    overrides.put("Result", RESULT_OK);
    overrides.put("RegistOnTimeEvent", encodeStringArray(registered));
  }

  private void handleRemove(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      boolean replyEventId) {
    EventRequest req = parseRequest(packet.body(), false);
    if (!req.valid()) {
      rejectOpcode(replyEventId ? OP_REMOVE_EFFECTIVE_EVENT : OP_REMOVE_ONTIME_EVENT, overrides);
      return;
    }
    ensureSchema(stateDao);
    boolean removed = stateDao.runAtomic(
        true, conn -> removeStateInTx(conn, characterId, req.eventKey(), clock.millis()));
    overrides.put("Result", removed ? RESULT_OK : RESULT_REJECTED);
    if (replyEventId) {
      overrides.put("EventId", removed ? req.eventKey() : "");
    }
  }

  private void handleRewardPath(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      boolean endKeepConnection) {
    EventRequest req = parseRequest(packet.body(), true);
    long preNow = clock.millis();
    if (!req.valid() || !P12EventConfigStore.isEventActive(stateDao, req.eventKey(), preNow)) {
      overrides.put("Result", RESULT_REJECTED);
      return;
    }
    ensureSchema(stateDao);
    try {
      GrantSync sync = stateDao.runAtomic(true, conn -> {
        long txNow = clock.millis();
        L083_PeriodEventRolloverGuard.requireEventActiveInTx(conn, req.eventKey(), txNow);
        String businessDay = L086_OnTimeStateGuard.resolveCstBusinessDay(txNow);
        return endKeepConnection
            ? endKeepConnectionInTx(conn, characterId, req.eventKey(), req.rewardTier(), businessDay, txNow)
            : claimRewardInTx(conn, characterId, req.eventKey(), req.rewardTier(), businessDay, txNow);
      });
      if (!sync.accepted()) {
        overrides.put("Result", RESULT_REJECTED);
        return;
      }
      overrides.put("Result", RESULT_OK);
      applySyncOverrides(overrides, sync);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", RESULT_REJECTED);
    }
  }

  private GrantSync endKeepConnectionInTx(
      Connection conn, int characterId, String eventKey, int rewardTier, String businessDay, long txNow)
      throws SQLException {
    OnTimeState prev = selectState(conn, characterId, eventKey, true);
    if (prev == null || !L086_OnTimeStateGuard.STATUS_ACTIVE.equals(prev.status()) || prev.startedAtMs() <= 0L) {
      throw new BusinessRejectionException("no active keep-connection session");
    }
    long monotonicNow = Math.max(txNow, effectiveUpdatedAt(prev));
    if (!businessDay.equals(resolveStoredBusinessDay(prev))) {
      upsertState(conn, characterId, eventKey, prev.eventKind(),
          L086_OnTimeStateGuard.STATUS_PAUSED, 0L, 0L, monotonicNow, businessDay);
      return GrantSync.REJECTED;
    }
    long totalSec = L086_OnTimeStateGuard.computeDayScopedEffectiveSeconds(
        prev.status(), prev.startedAtMs(), prev.accumulatedSeconds(),
        effectiveUpdatedAt(prev), businessDay, monotonicNow, businessDayResolverFor(prev));
    upsertState(conn, characterId, eventKey, prev.eventKind(),
        L086_OnTimeStateGuard.STATUS_PAUSED, 0L, totalSec, monotonicNow, businessDay);
    EventRewardConfig reward = selectRewardConfig(conn, eventKey, rewardTier);
    if (reward == null || totalSec < reward.minOnlineSeconds()) {
      return GrantSync.NONE;
    }
    if (!tryInsertClaimRow(conn, characterId, reward, businessDay, monotonicNow)) {
      return GrantSync.NONE;
    }
    return deliverRewardInTx(conn, characterId, reward);
  }

  private GrantSync claimRewardInTx(
      Connection conn, int characterId, String eventKey, int rewardTier, String businessDay, long txNow)
      throws SQLException {
    EventRewardConfig reward = selectRewardConfig(conn, eventKey, rewardTier);
    if (reward == null) {
      throw new BusinessRejectionException("missing configured reward for " + eventKey);
    }
    OnTimeState prev = selectState(conn, characterId, eventKey, true);
    if (prev != null && L086_OnTimeStateGuard.STATUS_REMOVED.equals(prev.status())) {
      throw new BusinessRejectionException("event removed for " + eventKey);
    }
    if (reward.minOnlineSeconds() > 0) {
      if (prev == null) {
        throw new BusinessRejectionException("missing on-time state for " + eventKey);
      }
      if (!businessDay.equals(resolveStoredBusinessDay(prev))) {
        long monotonicNow = Math.max(txNow, effectiveUpdatedAt(prev));
        upsertState(conn, characterId, eventKey, prev.eventKind(),
            L086_OnTimeStateGuard.STATUS_PAUSED, 0L, 0L, monotonicNow, businessDay);
        return GrantSync.REJECTED;
      }
      long effectiveSec = L086_OnTimeStateGuard.computeDayScopedEffectiveSeconds(
          prev.status(), prev.startedAtMs(), prev.accumulatedSeconds(),
          effectiveUpdatedAt(prev), businessDay, txNow, businessDayResolverFor(prev));
      if (effectiveSec < reward.minOnlineSeconds()) {
        throw new BusinessRejectionException("online duration below threshold");
      }
    }
    if (!tryInsertClaimRow(conn, characterId, reward, businessDay, txNow)) {
      throw new BusinessRejectionException("already claimed on business day " + businessDay);
    }
    return deliverRewardInTx(conn, characterId, reward);
  }

  private static GrantSync deliverRewardInTx(
      Connection conn, int characterId, EventRewardConfig reward) throws SQLException {
    P12EventRewardBridge.RewardBundleSync granted =
        P12EventRewardBridge.grantRewardBundleStrictInTx(
            conn,
            characterId,
            reward.goldAmount(),
            reward.itemId(),
            reward.itemCount(),
            "inventory full for event reward");
    return new GrantSync(true, granted.goldUpdated(), granted.syncedSlots());
  }

  private static boolean removeStateInTx(Connection conn, int characterId, String eventKey, long txNow)
      throws SQLException {
    OnTimeState prev = selectState(conn, characterId, eventKey, true);
    if (prev == null || L086_OnTimeStateGuard.STATUS_REMOVED.equals(prev.status())) {
      return false;
    }
    String currentDay = L086_OnTimeStateGuard.resolveCstBusinessDay(txNow);
    long monotonicNow = Math.max(txNow, effectiveUpdatedAt(prev));
    upsertState(conn, characterId, eventKey, prev.eventKind(),
        L086_OnTimeStateGuard.STATUS_REMOVED, 0L, 0L, monotonicNow, currentDay);
    return true;
  }

  private static List<String> queryActiveOnTimeKeysReadOnly(
      P12WaveStateDao stateDao, int characterId, String filterKey, long now) {
    List<String> candidates = new ArrayList<>();
    String currentDay = L086_OnTimeStateGuard.resolveCstBusinessDay(now);
    try (Connection conn = stateDao.database().open()) {
      if (!TradeModels.tableExists(conn, TABLE_ONTIME)) {
        return List.of();
      }
      boolean hasBusinessDayCol = TradeModels.columnExists(conn, TABLE_ONTIME, COL_BUSINESS_DAY);
      String sql = hasBusinessDayCol
          ? "SELECT event_key, started_at_ms, updated_at, business_day_cst FROM p12_event_ontime_state "
              + "WHERE character_id = ? AND status = 'ACTIVE' AND event_kind IN ('ONTIME', 'KEEP_CONN') "
              + "ORDER BY event_key"
          : "SELECT event_key, started_at_ms, updated_at, '' FROM p12_event_ontime_state "
              + "WHERE character_id = ? AND status = 'ACTIVE' AND event_kind IN ('ONTIME', 'KEEP_CONN') "
              + "ORDER BY event_key";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String key = rs.getString(1);
            String rowDay = resolveRowBusinessDay(rs.getString(4), rs.getLong(3), rs.getLong(2));
            if (currentDay.equals(rowDay) && (filterKey == null || filterKey.equals(key))) {
              candidates.add(key);
            }
          }
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query active on-time events", failure);
    }
    List<String> active = new ArrayList<>(candidates.size());
    for (String key : candidates) {
      if (P12EventConfigStore.isEventActive(stateDao, key, now)) {
        active.add(key);
      }
    }
    return List.copyOf(active);
  }

  private static List<OnTimeState> selectActiveStates(
      Connection conn, int characterId, boolean hasBusinessDayCol) throws SQLException {
    String sql = hasBusinessDayCol
        ? "SELECT event_key, event_kind, status, started_at_ms, accumulated_seconds, updated_at, business_day_cst "
            + "FROM p12_event_ontime_state WHERE character_id = ? AND status = 'ACTIVE' ORDER BY event_key"
        : "SELECT event_key, event_kind, status, started_at_ms, accumulated_seconds, updated_at, '' "
            + "FROM p12_event_ontime_state WHERE character_id = ? AND status = 'ACTIVE' ORDER BY event_key";
    List<OnTimeState> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new OnTimeState(
              characterId, rs.getString(1), rs.getString(2), rs.getString(3),
              rs.getLong(4), rs.getLong(5), rs.getLong(6), safeDay(rs.getString(7))));
        }
      }
    }
    return rows;
  }

  private static void updatePausedStateOnDisconnect(
      Connection conn, OnTimeState state, DisconnectPauseResolution paused,
      String currentDay, boolean hasBusinessDayCol) throws SQLException {
    if (hasBusinessDayCol) {
      upsertState(conn, state.characterId(), state.eventKey(), state.eventKind(),
          paused.status(), paused.startedAtMs(), paused.accumulatedSeconds(),
          paused.updatedAtMs(), currentDay);
      return;
    }
    String sql = "UPDATE p12_event_ontime_state SET status = ?, started_at_ms = ?, "
        + "accumulated_seconds = ?, updated_at = ? WHERE character_id = ? AND event_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, paused.status());
      ps.setLong(2, paused.startedAtMs());
      ps.setLong(3, paused.accumulatedSeconds());
      ps.setLong(4, paused.updatedAtMs());
      ps.setInt(5, state.characterId());
      ps.setString(6, state.eventKey());
      ps.executeUpdate();
    }
  }

  private static OnTimeState selectState(
      Connection conn, int characterId, String eventKey, boolean hasBusinessDayCol) throws SQLException {
    String sql = hasBusinessDayCol
        ? "SELECT event_kind, status, started_at_ms, accumulated_seconds, updated_at, business_day_cst "
            + "FROM p12_event_ontime_state WHERE character_id = ? AND event_key = ?"
        : "SELECT event_kind, status, started_at_ms, accumulated_seconds, updated_at, '' "
            + "FROM p12_event_ontime_state WHERE character_id = ? AND event_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new OnTimeState(characterId, eventKey, rs.getString(1), rs.getString(2),
                rs.getLong(3), rs.getLong(4), rs.getLong(5), safeDay(rs.getString(6)))
            : null;
      }
    }
  }

  private static void upsertState(
      Connection conn, int characterId, String eventKey, String kind,
      String status, long startedAtMs, long accSec, long updatedAt, String businessDayCst)
      throws SQLException {
    String sql = "INSERT INTO p12_event_ontime_state "
        + "(character_id, event_key, event_kind, status, started_at_ms, accumulated_seconds, "
        + "updated_at, business_day_cst) VALUES (?, ?, ?, ?, ?, ?, ?, ?) "
        + "ON CONFLICT(character_id, event_key) DO UPDATE SET "
        + "event_kind=excluded.event_kind, status=excluded.status, started_at_ms=excluded.started_at_ms, "
        + "accumulated_seconds=excluded.accumulated_seconds, updated_at=excluded.updated_at, "
        + "business_day_cst=excluded.business_day_cst";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      ps.setString(3, kind);
      ps.setString(4, status);
      ps.setLong(5, startedAtMs);
      ps.setLong(6, accSec);
      ps.setLong(7, updatedAt);
      ps.setString(8, safeDay(businessDayCst));
      ps.executeUpdate();
    }
  }

  private static EventRewardConfig selectRewardConfig(Connection conn, String eventKey, int rewardTier)
      throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_REWARD_CFG)) {
      return null;
    }
    String sql = "SELECT item_id, item_count, gold_amount, min_online_seconds "
        + "FROM p12_event_reward_config WHERE event_key = ? AND reward_tier = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, eventKey);
      ps.setInt(2, rewardTier);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new EventRewardConfig(eventKey, rewardTier, rs.getString(1), rs.getInt(2),
                rs.getLong(3), rs.getInt(4))
            : null;
      }
    }
  }

  private static boolean tryInsertClaimRow(
      Connection conn, int characterId, EventRewardConfig reward, String businessDay, long now)
      throws SQLException {
    String sql = "INSERT OR IGNORE INTO p12_event_period_claim "
        + "(character_id, event_key, reward_tier, business_day_cst, item_id, item_count, gold_amount, claimed_at) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, reward.eventKey());
      ps.setInt(3, reward.rewardTier());
      ps.setString(4, businessDay);
      ps.setString(5, reward.itemId());
      ps.setInt(6, reward.itemCount());
      ps.setLong(7, reward.goldAmount());
      ps.setLong(8, now);
      return ps.executeUpdate() == 1;
    }
  }

  private static String resolveStoredBusinessDay(OnTimeState state) {
    if (state == null) {
      return "";
    }
    return resolveRowBusinessDay(state.businessDayCst(), state.updatedAt(), state.startedAtMs());
  }

  private static String resolveRowBusinessDay(String businessDayCst, long updatedAt, long startedAtMs) {
    if (businessDayCst != null && !businessDayCst.isBlank()) {
      return businessDayCst;
    }
    long refMs = updatedAt > 0L ? updatedAt : startedAtMs;
    return refMs > 0L ? L086_OnTimeStateGuard.resolveCstBusinessDay(refMs) : "";
  }

  private static long effectiveUpdatedAt(OnTimeState state) {
    if (state == null) {
      return 0L;
    }
    return state.updatedAt() > 0L ? state.updatedAt() : state.startedAtMs();
  }

  private static Function<Long, String> businessDayResolverFor(OnTimeState state) {
    String storedDay = resolveStoredBusinessDay(state);
    if (!storedDay.isEmpty()) {
      return ignored -> storedDay;
    }
    return L086_OnTimeStateGuard::resolveCstBusinessDay;
  }

  private static String safeDay(String businessDayCst) {
    return businessDayCst == null ? "" : businessDayCst;
  }

  private static void applySyncOverrides(Map<String, Object> overrides, GrantSync sync) {
    if (sync.goldUpdated()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!sync.slots().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, sync.slots());
    }
  }

  private static void rejectOpcode(int opcode, Map<String, Object> overrides) {
    overrides.put("Result", RESULT_REJECTED);
    if (opcode == OP_REQUEST_ONTIME_EVENT) {
      overrides.put("RegistOnTimeEvent", P12BinaryWireCodec.ContainerPayload.arrayOf(List.of(), 0));
    } else if (opcode == OP_REMOVE_EFFECTIVE_EVENT) {
      overrides.put("EventId", "");
    }
  }

  private static P12BinaryWireCodec.ContainerPayload encodeStringArray(List<String> keys) {
    List<byte[]> items = new ArrayList<>(keys.size());
    for (String key : keys) {
      items.add(RoleListBuilder.wstr(key));
    }
    return P12BinaryWireCodec.ContainerPayload.arrayOf(items, 0);
  }

  private static EventRequest parseRequest(byte[] body, boolean allowTier) {
    if (body == null || body.length < 4) {
      return new EventRequest("", 0, false);
    }
    int next = P12WireDecoders.nextWideStringOffset(body, 0);
    if (next < 4 || body[next - 2] != 0 || body[next - 1] != 0) {
      return new EventRequest("", 0, false);
    }
    String key = P12WireDecoders.tryReadWideStringAt(body, 0);
    if (!isValidKey(key)) {
      return new EventRequest("", 0, false);
    }
    if (next == body.length) {
      return new EventRequest(key, 0, true);
    }
    if (allowTier && next + 4 == body.length) {
      int tier = P12WireDecoders.readIntAt(body, next);
      return tier >= 0 ? new EventRequest(key, tier, true) : new EventRequest("", 0, false);
    }
    return new EventRequest("", 0, false);
  }

  private static boolean isValidKey(String key) {
    return key != null && !key.isBlank() && key.equals(key.strip())
        && key.chars().noneMatch(Character::isISOControl);
  }
}
