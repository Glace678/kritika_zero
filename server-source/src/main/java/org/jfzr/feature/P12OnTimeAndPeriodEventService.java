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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleListBuilder;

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

  private static final String DDL_ONTIME =
      "CREATE TABLE IF NOT EXISTS p12_event_ontime_state ("
          + "character_id INTEGER NOT NULL, event_key TEXT NOT NULL, "
          + "event_kind TEXT NOT NULL DEFAULT 'ONTIME' CHECK(event_kind IN ('ONTIME','EFFECTIVE','KEEP_CONN')), "
          + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK(status IN ('ACTIVE','PAUSED','REMOVED')), "
          + "started_at_ms INTEGER NOT NULL DEFAULT 0 CHECK(started_at_ms >= 0), "
          + "accumulated_seconds INTEGER NOT NULL DEFAULT 0 CHECK(accumulated_seconds >= 0), "
          + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, event_key))";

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

  private static final Set<String> REMOVE_ONTIME_KINDS = Set.of("ONTIME", "KEEP_CONN");
  private static final Set<String> REMOVE_EFFECTIVE_KINDS = Set.of("EFFECTIVE");

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();
  private static final P12OnTimeAndPeriodEventService DEFAULT_INSTANCE =
      new P12OnTimeAndPeriodEventService(Clock.systemUTC(), true);

  private final Clock clock;
  private final boolean useMonotonicClock;

  public record OnTimeState(
      int characterId, String eventKey, String eventKind, String status,
      long startedAtMs, long accumulatedSeconds, long updatedAt) {}

  public record EventRewardConfig(
      String eventKey, int rewardTier, String itemId, int itemCount, long goldAmount, int minOnlineSeconds) {}

  private record EventRequest(String eventKey, int rewardTier, boolean valid) {}

  record GrantSync(boolean goldUpdated, List<P12StockSaveBridge.InventorySlotSync> slots) {
    static final GrantSync NONE = new GrantSync(false, List.of());
  }

  public P12OnTimeAndPeriodEventService() {
    this(Clock.systemUTC(), true);
  }

  public P12OnTimeAndPeriodEventService(Clock clock) {
    this(clock, false);
  }

  private P12OnTimeAndPeriodEventService(Clock clock, boolean useMonotonicClock) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.useMonotonicClock = useMonotonicClock;
  }

  private long currentTimeMillis() {
    long raw = clock.millis();
    return useMonotonicClock ? P12EventConfigStore.monotonicNowMillis(raw) : raw;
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
      case OP_REMOVE_ONTIME_EVENT ->
          handleRemove(stateDao, characterId, packet, overrides, false, REMOVE_ONTIME_KINDS);
      case OP_START_KEEP_CONNECTION_EVENT -> handleActivate(stateDao, characterId, packet, overrides, "KEEP_CONN", true);
      case OP_END_KEEP_CONNECTION_EVENT -> handleRewardPath(stateDao, characterId, packet, overrides, true);
      case OP_REQUEST_EVENT_REWARD, OP_REQUEST_PERIOD_EVENTS_REWARD ->
          handleRewardPath(stateDao, characterId, packet, overrides, false);
      case OP_ADD_EFFECTIVE_EVENT -> handleActivate(stateDao, characterId, packet, overrides, "EFFECTIVE", false);
      case OP_REMOVE_EFFECTIVE_EVENT ->
          handleRemove(stateDao, characterId, packet, overrides, true, REMOVE_EFFECTIVE_KINDS);
      default -> { return false; }
    }
    return true;
  }

  public OnTimeState loadStateReadOnly(P12WaveStateDao stateDao, int characterId, String eventKey) {
    if (stateDao == null || stateDao.database() == null || characterId <= 0 || !isValidKey(eventKey)) {
      return null;
    }
    try (Connection conn = stateDao.database().open()) {
      return TradeModels.tableExists(conn, TABLE_ONTIME) ? selectState(conn, characterId, eventKey) : null;
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read p12_event_ontime_state", failure);
    }
  }

  private void handleActivate(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      String defaultKind, boolean preserveOnTimeKind) {
    EventRequest req = parseRequest(packet.body(), false);
    long now = currentTimeMillis();
    if (!req.valid() || !P12EventConfigStore.isEventActive(stateDao, req.eventKey(), now)) {
      overrides.put("Result", RESULT_REJECTED);
      return;
    }
    ensureSchema(stateDao);
    try {
      stateDao.runAtomic(true, conn -> activateInTx(
          conn, characterId, req.eventKey(), defaultKind, preserveOnTimeKind, now));
      overrides.put("Result", RESULT_OK);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", RESULT_REJECTED);
    }
  }

  static boolean activateInTx(
      Connection conn, int characterId, String eventKey, String defaultKind,
      boolean preserveOnTimeKind, long now) throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(conn, eventKey, now)) {
      throw new BusinessRejectionException("event is not active: " + eventKey);
    }
    OnTimeState prev = selectState(conn, characterId, eventKey);
    long started = (prev != null && "ACTIVE".equals(prev.status()) && prev.startedAtMs() > 0L)
        ? prev.startedAtMs() : now;
    long acc = prev == null ? 0L : prev.accumulatedSeconds();
    String kind = (preserveOnTimeKind && prev != null && "ONTIME".equals(prev.eventKind()))
        ? "ONTIME" : defaultKind;
    upsertState(conn, characterId, eventKey, kind, "ACTIVE", started, acc, now);
    return true;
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
    List<String> registered = queryActiveOnTimeKeysReadOnly(stateDao, characterId, filterKey, currentTimeMillis());
    overrides.put("Result", RESULT_OK);
    overrides.put("RegistOnTimeEvent", encodeStringArray(registered));
  }

  private void handleRemove(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      boolean replyEventId, Set<String> allowedKinds) {
    EventRequest req = parseRequest(packet.body(), false);
    if (!req.valid()) {
      rejectOpcode(replyEventId ? OP_REMOVE_EFFECTIVE_EVENT : OP_REMOVE_ONTIME_EVENT, overrides);
      return;
    }
    ensureSchema(stateDao);
    long now = currentTimeMillis();
    boolean removed = stateDao.runAtomic(
        true, conn -> removeStateInTx(conn, characterId, req.eventKey(), now, allowedKinds));
    overrides.put("Result", removed ? RESULT_OK : RESULT_REJECTED);
    if (replyEventId) {
      overrides.put("EventId", removed ? req.eventKey() : "");
    }
  }

  private void handleRewardPath(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      boolean endKeepConnection) {
    EventRequest req = parseRequest(packet.body(), true);
    long now = currentTimeMillis();
    if (!req.valid() || !P12EventConfigStore.isEventActive(stateDao, req.eventKey(), now)) {
      overrides.put("Result", RESULT_REJECTED);
      return;
    }
    ensureSchema(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(now)).toString();
    try {
      GrantSync sync = stateDao.runAtomic(true, conn -> endKeepConnection
          ? endKeepConnectionInTx(conn, characterId, req.eventKey(), req.rewardTier(), businessDay, now)
          : claimRewardInTx(conn, characterId, req.eventKey(), req.rewardTier(), businessDay, now));
      overrides.put("Result", RESULT_OK);
      applySyncOverrides(overrides, sync);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", RESULT_REJECTED);
    }
  }

  GrantSync endKeepConnectionInTx(
      Connection conn, int characterId, String eventKey, int rewardTier, String businessDay, long now)
      throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(conn, eventKey, now)) {
      throw new BusinessRejectionException("event is not active: " + eventKey);
    }
    OnTimeState prev = selectState(conn, characterId, eventKey);
    if (prev == null || !"ACTIVE".equals(prev.status()) || prev.startedAtMs() <= 0L) {
      throw new BusinessRejectionException("no active keep-connection session");
    }
    long totalSec = computeEffectiveOnlineSeconds(prev, now);
    upsertState(conn, characterId, eventKey, prev.eventKind(), "PAUSED", 0L, totalSec, now);
    EventRewardConfig reward = selectRewardConfig(conn, eventKey, rewardTier);
    if (reward == null || totalSec < reward.minOnlineSeconds()) {
      return GrantSync.NONE;
    }
    if (!tryInsertClaimRow(conn, characterId, reward, businessDay, now)) {
      return GrantSync.NONE;
    }
    return deliverRewardInTx(conn, characterId, reward);
  }

  GrantSync claimRewardInTx(
      Connection conn, int characterId, String eventKey, int rewardTier, String businessDay, long now)
      throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(conn, eventKey, now)) {
      throw new BusinessRejectionException("event is not active: " + eventKey);
    }
    EventRewardConfig reward = selectRewardConfig(conn, eventKey, rewardTier);
    if (reward == null) {
      throw new BusinessRejectionException("missing configured reward for " + eventKey);
    }
    if (reward.minOnlineSeconds() > 0
        && computeEffectiveOnlineSeconds(selectState(conn, characterId, eventKey), now) < reward.minOnlineSeconds()) {
      throw new BusinessRejectionException("online duration below threshold");
    }
    if (!tryInsertClaimRow(conn, characterId, reward, businessDay, now)) {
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
    return new GrantSync(granted.goldUpdated(), granted.syncedSlots());
  }

  private static boolean removeStateInTx(
      Connection conn, int characterId, String eventKey, long now, Set<String> allowedKinds)
      throws SQLException {
    OnTimeState prev = selectState(conn, characterId, eventKey);
    if (prev == null || "REMOVED".equals(prev.status()) || !allowedKinds.contains(prev.eventKind())) {
      return false;
    }
    upsertState(conn, characterId, eventKey, prev.eventKind(), "REMOVED", 0L,
        computeEffectiveOnlineSeconds(prev, now), now);
    return true;
  }

  private static List<String> queryActiveOnTimeKeysReadOnly(
      P12WaveStateDao stateDao, int characterId, String filterKey, long now) {
    List<String> candidates = new ArrayList<>();
    try (Connection conn = stateDao.database().open()) {
      if (!TradeModels.tableExists(conn, TABLE_ONTIME)) {
        return List.of();
      }
      String sql = "SELECT event_key FROM p12_event_ontime_state "
          + "WHERE character_id = ? AND status = 'ACTIVE' AND event_kind IN ('ONTIME', 'KEEP_CONN') "
          + "ORDER BY event_key";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String key = rs.getString(1);
            if (filterKey == null || filterKey.equals(key)) {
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

  private static OnTimeState selectState(Connection conn, int characterId, String eventKey) throws SQLException {
    String sql = "SELECT event_kind, status, started_at_ms, accumulated_seconds, updated_at "
        + "FROM p12_event_ontime_state WHERE character_id = ? AND event_key = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new OnTimeState(characterId, eventKey, rs.getString(1), rs.getString(2),
                rs.getLong(3), rs.getLong(4), rs.getLong(5))
            : null;
      }
    }
  }

  private static void upsertState(
      Connection conn, int characterId, String eventKey, String kind,
      String status, long startedAtMs, long accSec, long updatedAt) throws SQLException {
    String sql = "INSERT INTO p12_event_ontime_state "
        + "(character_id, event_key, event_kind, status, started_at_ms, accumulated_seconds, updated_at) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(character_id, event_key) DO UPDATE SET "
        + "event_kind=excluded.event_kind, status=excluded.status, started_at_ms=excluded.started_at_ms, "
        + "accumulated_seconds=excluded.accumulated_seconds, updated_at=excluded.updated_at";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, eventKey);
      ps.setString(3, kind);
      ps.setString(4, status);
      ps.setLong(5, startedAtMs);
      ps.setLong(6, accSec);
      ps.setLong(7, updatedAt);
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

  private static long computeEffectiveOnlineSeconds(OnTimeState state, long now) {
    if (state == null) {
      return 0L;
    }
    long elapsed = ("ACTIVE".equals(state.status()) && state.startedAtMs() > 0L)
        ? Math.max(0L, (now - state.startedAtMs()) / 1000L) : 0L;
    return Math.addExact(state.accumulatedSeconds(), elapsed);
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
