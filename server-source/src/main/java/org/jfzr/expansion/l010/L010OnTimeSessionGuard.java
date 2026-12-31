/* 【模块职责】维护按 06:00 CST 业务日分片、断线即停且单调计时的在线活动状态表 l010_ontime_daily_state。
 * 【上游入口与下游输出】供 GameHandler 断线/重连钩子与 L010ExpansionRouter_PR1002 调用，只读复用 DailyGrants.businessDay 规则。
 * 【线程模型与不变量】DDL 在业务事务外幂等提交；状态写经 runAtomic(true) 原子提交，单日累计钳制在 [0, 86400] 秒。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更结算、孤儿清理或跨日边界后运行 L010OnTimeLifecycleTest 与 build.py。
 */

package org.jfzr.expansion.l010;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.P12EventConfigStore;

/** Daily-sharded, disconnect-pausing, monotonic-clock guard for on-time event sessions. */
public final class L010OnTimeSessionGuard {
  public static final String TABLE_DAILY_STATE = "l010_ontime_daily_state";
  public static final String STATUS_ACTIVE = "ACTIVE";
  public static final String STATUS_PAUSED = "PAUSED";
  public static final String STATUS_REMOVED = "REMOVED";
  public static final long MAX_DAILY_SECONDS = 86_400L;
  private static final long NANOS_PER_SECOND = 1_000_000_000L;

  private static final String DDL_DAILY_STATE =
      "CREATE TABLE IF NOT EXISTS l010_ontime_daily_state ("
          + "character_id INTEGER NOT NULL, "
          + "event_key TEXT NOT NULL, "
          + "business_day_cst TEXT NOT NULL, "
          + "status TEXT NOT NULL DEFAULT 'ACTIVE' CHECK(status IN ('ACTIVE','PAUSED','REMOVED')), "
          + "session_token TEXT NOT NULL DEFAULT '', "
          + "started_mono_ns INTEGER NOT NULL DEFAULT 0, "
          + "accumulated_seconds INTEGER NOT NULL DEFAULT 0 "
          + "CHECK(accumulated_seconds >= 0 AND accumulated_seconds <= 86400), "
          + "updated_at INTEGER NOT NULL, "
          + "PRIMARY KEY (character_id, event_key, business_day_cst))";

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();
  private static final L010OnTimeSessionGuard DEFAULT_INSTANCE =
      new L010OnTimeSessionGuard(Clock.systemUTC(), System::nanoTime);

  private final Clock clock;
  private final LongSupplier monoNanos;

  public record DailyOnTimeState(
      int characterId,
      String eventKey,
      String businessDayCst,
      String status,
      String sessionToken,
      long startedMonoNs,
      long accumulatedSeconds,
      long updatedAt) {}

  public L010OnTimeSessionGuard() {
    this(Clock.systemUTC(), System::nanoTime);
  }

  public L010OnTimeSessionGuard(Clock clock, LongSupplier monoNanos) {
    this.clock = Objects.requireNonNull(clock, "clock");
    this.monoNanos = Objects.requireNonNull(monoNanos, "monoNanos");
  }

  public static L010OnTimeSessionGuard defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement stmt = connection.createStatement()) {
      stmt.execute(DDL_DAILY_STATE);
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

  public static int onConnect(P12WaveStateDao dao, int characterId, String sessionToken) {
    return DEFAULT_INSTANCE.handleConnect(dao, characterId, sessionToken);
  }

  public static int onDisconnect(P12WaveStateDao dao, int characterId, String sessionToken) {
    return DEFAULT_INSTANCE.handleDisconnect(dao, characterId, sessionToken);
  }

  public String currentBusinessDay() {
    return businessDayForMillis(clock.millis());
  }

  public static String businessDayForMillis(long epochMillis) {
    return DailyGrants.businessDay(Instant.ofEpochMilli(epochMillis)).toString();
  }

  Clock clock() {
    return clock;
  }

  public long nowMillis() {
    return clock.millis();
  }

  public long nowMonoNanos() {
    return monoNanos.getAsLong();
  }

  /**
   * Resumes today's paused rows under the new session and caps/pauses any orphaned ACTIVE rows
   * left behind by a previous session or server crash without counting downtime or offline gaps.
   */
  public int handleConnect(P12WaveStateDao dao, int characterId, String sessionToken) {
    if (!isValidSessionCall(dao, characterId, sessionToken)) {
      return 0;
    }
    ensureSchema(dao);
    long nowMs = clock.millis();
    long nowMono = monoNanos.getAsLong();
    String today = businessDayForMillis(nowMs);
    return dao.runAtomic(true, conn -> {
      int resumed = L010OnTimeDailyStore.resumeTodayPausedRowsInTx(
          conn, characterId, today, sessionToken, nowMs, nowMono);
      int orphaned = L010OnTimeDailyStore.pauseOrphanActiveRowsInTx(
          conn, characterId, sessionToken, nowMs);
      return resumed + orphaned;
    });
  }

  /**
   * Atomically settles monotonic elapsed seconds for all ACTIVE rows belonging to this session and
   * transitions them to PAUSED so offline time is never counted.
   */
  public int handleDisconnect(P12WaveStateDao dao, int characterId, String sessionToken) {
    if (!isValidSessionCall(dao, characterId, sessionToken)) {
      return 0;
    }
    long nowMs = clock.millis();
    long nowMono = monoNanos.getAsLong();
    return dao.runAtomic(true, conn -> {
      if (!TradeModels.tableExists(conn, TABLE_DAILY_STATE)) {
        return 0;
      }
      List<DailyOnTimeState> activeRows =
          L010OnTimeDailyStore.selectActiveBySession(conn, characterId, sessionToken);
      for (DailyOnTimeState row : activeRows) {
        long totalSec = computeSettledSeconds(row, nowMono, nowMs);
        L010OnTimeDailyStore.updatePausedRow(
            conn, row.characterId(), row.eventKey(), row.businessDayCst(), totalSec, nowMs);
      }
      return activeRows.size();
    });
  }

  public DailyOnTimeState activateInTx(
      Connection conn,
      int characterId,
      String eventKey,
      String sessionToken,
      long nowMs,
      long nowMono) throws SQLException {
    String today = businessDayForMillis(nowMs);
    L010OnTimeDailyStore.pauseStaleActiveForEventInTx(
        conn, characterId, eventKey, today, sessionToken, nowMs);
    DailyOnTimeState prev = L010OnTimeDailyStore.selectState(conn, characterId, eventKey, today);
    if (prev != null && STATUS_ACTIVE.equals(prev.status()) && sessionToken.equals(prev.sessionToken())) {
      return prev;
    }
    long acc = prev == null ? 0L : clampDailySeconds(prev.accumulatedSeconds(), 0L);
    L010OnTimeDailyStore.upsertState(
        conn, characterId, eventKey, today, STATUS_ACTIVE, sessionToken, nowMono, acc, nowMs);
    return new DailyOnTimeState(
        characterId, eventKey, today, STATUS_ACTIVE, sessionToken, nowMono, acc, nowMs);
  }

  public long pauseAndSettleInTx(
      Connection conn,
      int characterId,
      String eventKey,
      String sessionToken,
      long nowMs,
      long nowMono) throws SQLException {
    String today = businessDayForMillis(nowMs);
    DailyOnTimeState prev = L010OnTimeDailyStore.selectState(conn, characterId, eventKey, today);
    if (prev == null || !STATUS_ACTIVE.equals(prev.status()) || !sessionToken.equals(prev.sessionToken())) {
      throw new BusinessRejectionException("no active keep-connection session for today");
    }
    long totalSec = computeSettledSeconds(prev, nowMono, nowMs);
    L010OnTimeDailyStore.updatePausedRow(conn, characterId, eventKey, today, totalSec, nowMs);
    return totalSec;
  }

  public boolean removeInTx(
      Connection conn,
      int characterId,
      String eventKey,
      String sessionToken,
      long nowMs,
      long nowMono) throws SQLException {
    String today = businessDayForMillis(nowMs);
    DailyOnTimeState prev = L010OnTimeDailyStore.selectState(conn, characterId, eventKey, today);
    if (prev == null || STATUS_REMOVED.equals(prev.status())) {
      return false;
    }
    long totalSec = effectiveForRow(prev, sessionToken, nowMono, nowMs);
    L010OnTimeDailyStore.upsertState(
        conn, characterId, eventKey, today, STATUS_REMOVED, "", 0L, totalSec, nowMs);
    return true;
  }

  public long effectiveOnlineSecondsInTx(
      Connection conn,
      int characterId,
      String eventKey,
      String sessionToken,
      long nowMs,
      long nowMono) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_DAILY_STATE)) {
      return 0L;
    }
    String today = businessDayForMillis(nowMs);
    DailyOnTimeState row = L010OnTimeDailyStore.selectState(conn, characterId, eventKey, today);
    return effectiveForRow(row, sessionToken, nowMono, nowMs);
  }

  public long loadEffectiveOnlineSecondsReadOnly(
      P12WaveStateDao dao, int characterId, String eventKey, String sessionToken) {
    DailyOnTimeState row = loadTodayStateReadOnly(dao, characterId, eventKey);
    return effectiveForRow(row, sessionToken, monoNanos.getAsLong(), clock.millis());
  }

  public DailyOnTimeState loadTodayStateReadOnly(
      P12WaveStateDao dao, int characterId, String eventKey) {
    if (dao == null || dao.database() == null || characterId <= 0 || !isValidToken(eventKey)) {
      return null;
    }
    String today = currentBusinessDay();
    try (Connection conn = dao.database().open()) {
      if (!TradeModels.tableExists(conn, TABLE_DAILY_STATE)) {
        return null;
      }
      return L010OnTimeDailyStore.selectState(conn, characterId, eventKey, today);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read l010_ontime_daily_state", failure);
    }
  }

  public List<String> queryActiveEventKeysTodayReadOnly(
      P12WaveStateDao dao, int characterId, String filterKey, long nowMs) {
    if (dao == null || dao.database() == null || characterId <= 0) {
      return List.of();
    }
    String today = businessDayForMillis(nowMs);
    List<String> candidates =
        L010OnTimeDailyStore.readActiveKeysToday(dao, characterId, today, filterKey);
    List<String> active = new ArrayList<>(candidates.size());
    for (String key : candidates) {
      if (P12EventConfigStore.isEventActive(dao, key, nowMs)) {
        active.add(key);
      }
    }
    return List.copyOf(active);
  }

  public static long clampDailySeconds(long accumulatedSeconds, long deltaSeconds) {
    long safeAcc = Math.max(0L, Math.min(MAX_DAILY_SECONDS, accumulatedSeconds));
    long safeDelta = Math.max(0L, Math.min(MAX_DAILY_SECONDS, deltaSeconds));
    return Math.min(MAX_DAILY_SECONDS, safeAcc + safeDelta);
  }

  private static long effectiveForRow(
      DailyOnTimeState row, String sessionToken, long nowMono, long nowMs) {
    if (row == null) {
      return 0L;
    }
    boolean activeSameSession =
        STATUS_ACTIVE.equals(row.status())
            && isValidToken(sessionToken)
            && sessionToken.equals(row.sessionToken());
    if (!activeSameSession) {
      return clampDailySeconds(row.accumulatedSeconds(), 0L);
    }
    return computeSettledSeconds(row, nowMono, nowMs);
  }

  private static long computeSettledSeconds(DailyOnTimeState row, long nowMono, long nowMs) {
    long elapsedSec = computeElapsedSeconds(row, nowMono, nowMs);
    return clampDailySeconds(row.accumulatedSeconds(), elapsedSec);
  }

  private static long computeElapsedSeconds(DailyOnTimeState row, long nowMono, long nowMs) {
    long monoDiffNs = nowMono - row.startedMonoNs();
    if (monoDiffNs <= 0L) {
      return 0L;
    }
    long monoSec = Math.min(MAX_DAILY_SECONDS, monoDiffNs / NANOS_PER_SECOND);
    if (businessDayForMillis(nowMs).equals(row.businessDayCst())) {
      return monoSec;
    }
    long dayEndMs = DailyGrants.nextDayStartEpochSecond(LocalDate.parse(row.businessDayCst())) * 1000L;
    if (row.updatedAt() >= dayEndMs) {
      return 0L;
    }
    long wallRemainingSec = Math.max(0L, (dayEndMs - row.updatedAt()) / 1000L);
    return Math.min(monoSec, wallRemainingSec);
  }

  private static boolean isValidSessionCall(P12WaveStateDao dao, int characterId, String sessionToken) {
    return dao != null && dao.database() != null && characterId > 0 && isValidToken(sessionToken);
  }

  private static boolean isValidToken(String value) {
    return value != null && !value.isBlank();
  }
}
