/* 【模块职责】基于服务端单调时钟实现 0x28CC 在线时长核验、防变速齿轮与分日持久化账本。
 * 【上游入口与下游输出】网关/游戏服会话生命周期与 0x28CC 上行调用本服务；只读对齐 DailyGrants，写入独立账本表。
 * 【线程模型与不变量】按角色串行化水位更新；DDL 在写事务外幂等执行；单日入账严格不超过 86400 秒且不回包。
 * 【安全修改指南】修改水位推进、日切或 SQL 后运行 server-source/build.py 与 L010ConnectionTimeAntiCheatTest。
 */

package org.jfzr.expansion.l010;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;

/** Monotonic-clock 0x28CC online-time accounting and anti-speedhack engine. */
public final class L010ConnectionTimeService {
  public static final int OP_REQUEST_CONNECTION_TIME_SAVE = 0x28CC;
  public static final int DISPOSITION_NO_REPLY = 0;
  public static final long MAX_DAILY_SECONDS = 86_400L;
  private static final long NANOS_PER_SECOND = 1_000_000_000L;
  private static final String TABLE_LEDGER = "l010_connection_time_ledger";

  private static final String DDL_LEDGER =
      "CREATE TABLE IF NOT EXISTS l010_connection_time_ledger ("
          + "character_id INTEGER NOT NULL, "
          + "business_day_cst TEXT NOT NULL, "
          + "daily_seconds INTEGER NOT NULL DEFAULT 0 "
          + "CHECK(daily_seconds >= 0 AND daily_seconds <= 86400), "
          + "total_seconds INTEGER NOT NULL DEFAULT 0 CHECK(total_seconds >= 0), "
          + "last_save_epoch_ms INTEGER NOT NULL DEFAULT 0, "
          + "PRIMARY KEY (character_id, business_day_cst))";

  private static final String SQL_TABLE_EXISTS =
      "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?";

  private static final String SQL_SELECT_DAILY =
      "SELECT daily_seconds, total_seconds, last_save_epoch_ms "
          + "FROM l010_connection_time_ledger "
          + "WHERE character_id = ? AND business_day_cst = ?";

  private static final String SQL_SELECT_MAX_TOTAL =
      "SELECT COALESCE(MAX(total_seconds), 0) "
          + "FROM l010_connection_time_ledger WHERE character_id = ?";

  private static final String SQL_UPSERT_LEDGER =
      "INSERT INTO l010_connection_time_ledger ("
          + "character_id, business_day_cst, daily_seconds, total_seconds, last_save_epoch_ms) "
          + "VALUES (?, ?, ?, ?, ?) "
          + "ON CONFLICT(character_id, business_day_cst) DO UPDATE SET "
          + "daily_seconds = excluded.daily_seconds, "
          + "total_seconds = excluded.total_seconds, "
          + "last_save_epoch_ms = excluded.last_save_epoch_ms";

  private static final WeakHashMap<Database, Boolean> SCHEMA_READY = new WeakHashMap<>();

  private final Database database;
  private final LongSupplier nanoClock;
  private final Clock wallClock;
  private final ConcurrentHashMap<Integer, SessionWatermark> sessions = new ConcurrentHashMap<>();

  public record SaveResult(
      int characterId,
      LocalDate businessDayCst,
      long serverElapsedSeconds,
      long acceptedSeconds,
      long dailySeconds,
      long totalSeconds,
      boolean noReply) {}

  public record LedgerSnapshot(
      int characterId,
      LocalDate businessDayCst,
      long dailySeconds,
      long totalSeconds,
      long lastSaveEpochMs) {}

  private static final class SessionWatermark {
    long lastAckNano;
    long carryNanos;
    LocalDate businessDayCst;

    SessionWatermark(long lastAckNano, LocalDate businessDayCst) {
      this.lastAckNano = lastAckNano;
      this.carryNanos = 0L;
      this.businessDayCst = businessDayCst;
    }
  }

  public L010ConnectionTimeService(Database database) {
    this(database, System::nanoTime, Clock.systemUTC());
  }

  public L010ConnectionTimeService(Database database, LongSupplier nanoClock, Clock wallClock) {
    this.database = Objects.requireNonNull(database, "database");
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
    this.wallClock = Objects.requireNonNull(wallClock, "wallClock");
  }

  /** Idempotently creates the isolated ledger table outside any write transaction. */
  public void ensureSchema() {
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(database))) {
        return;
      }
      try (Connection connection = database.open();
          Statement statement = connection.createStatement()) {
        statement.execute(DDL_LEDGER);
        SCHEMA_READY.put(database, Boolean.TRUE);
      } catch (SQLException failure) {
        throw new IllegalStateException("Failed to initialize l010_connection_time_ledger", failure);
      }
    }
  }

  /** Starts or resets the in-memory monotonic watermark when a character enters a session. */
  public void onSessionLogin(int characterId) {
    validateCharacterId(characterId);
    long nowNano = nanoClock.getAsLong();
    LocalDate businessDay = DailyGrants.businessDay(wallClock.instant());
    sessions.compute(characterId, (unused, existing) -> resetWatermark(existing, nowNano, businessDay));
  }

  /** Flushes remaining monotonic online seconds and clears the active session watermark. */
  public SaveResult onSessionDisconnect(int characterId) {
    validateCharacterId(characterId);
    SessionWatermark watermark = sessions.get(characterId);
    if (watermark == null) {
      LocalDate businessDay = DailyGrants.businessDay(wallClock.instant());
      return readOnlyResult(characterId, businessDay, 0L);
    }
    synchronized (watermark) {
      SaveResult result = settleWatermark(characterId, watermark, OptionalLong.empty());
      sessions.remove(characterId, watermark);
      return result;
    }
  }

  /** Handles C2S 0x28CC (10444) while preserving official disposition=0 no-reply semantics. */
  public SaveResult handleConnectionTimeSave(int characterId, Packet packet) {
    validateCharacterId(characterId);
    Objects.requireNonNull(packet, "packet");
    if (packet.opcode() != OP_REQUEST_CONNECTION_TIME_SAVE) {
      throw new IllegalArgumentException(
          "Unexpected opcode for L010 connection time save: " + packet.opcodeHex());
    }
    OptionalLong clientDelta = parseOptionalClientDelta(packet.body());
    return handleConnectionTimeSave(characterId, clientDelta);
  }

  /** Processes a 0x28CC save with an optional client-reported delta in seconds. */
  public SaveResult handleConnectionTimeSave(int characterId, OptionalLong clientDeltaSeconds) {
    validateCharacterId(characterId);
    Objects.requireNonNull(clientDeltaSeconds, "clientDeltaSeconds");
    SessionWatermark watermark = getOrInitWatermark(characterId);
    synchronized (watermark) {
      return settleWatermark(characterId, watermark, clientDeltaSeconds);
    }
  }

  /** Read-only query of persisted daily online seconds for the current 06:00 CST business day. */
  public long queryDailyOnlineSeconds(int characterId) {
    validateCharacterId(characterId);
    LocalDate businessDay = DailyGrants.businessDay(wallClock.instant());
    return querySnapshot(characterId, businessDay).dailySeconds();
  }

  /** Read-only query of persisted cumulative total online seconds across all business days. */
  public long queryTotalOnlineSeconds(int characterId) {
    validateCharacterId(characterId);
    try (Connection connection = database.open()) {
      if (!tableExists(connection)) {
        return 0L;
      }
      return selectMaxTotalSeconds(connection, characterId);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query total online seconds", failure);
    }
  }

  /** Read-only query of a specific business-day ledger row. */
  public LedgerSnapshot querySnapshot(int characterId, LocalDate businessDayCst) {
    validateCharacterId(characterId);
    Objects.requireNonNull(businessDayCst, "businessDayCst");
    try (Connection connection = database.open()) {
      if (!tableExists(connection)) {
        return new LedgerSnapshot(characterId, businessDayCst, 0L, 0L, 0L);
      }
      return selectSnapshot(connection, characterId, businessDayCst);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to query connection time snapshot", failure);
    }
  }

  static OptionalLong parseOptionalClientDelta(byte[] body) {
    if (body == null || body.length == 0) {
      return OptionalLong.empty();
    }
    if (body.length == Integer.BYTES) {
      int rawInt = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getInt();
      return OptionalLong.of(Integer.toUnsignedLong(rawInt));
    }
    if (body.length == Long.BYTES) {
      long rawLong = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN).getLong();
      return OptionalLong.of(Math.max(0L, rawLong));
    }
    return OptionalLong.empty();
  }

  private SessionWatermark getOrInitWatermark(int characterId) {
    return sessions.computeIfAbsent(
        characterId,
        unused -> new SessionWatermark(
            nanoClock.getAsLong(), DailyGrants.businessDay(wallClock.instant())));
  }

  private static SessionWatermark resetWatermark(
      SessionWatermark existing, long nowNano, LocalDate businessDay) {
    if (existing == null) {
      return new SessionWatermark(nowNano, businessDay);
    }
    synchronized (existing) {
      existing.lastAckNano = nowNano;
      existing.carryNanos = 0L;
      existing.businessDayCst = businessDay;
      return existing;
    }
  }

  private SaveResult settleWatermark(
      int characterId, SessionWatermark watermark, OptionalLong clientDeltaSeconds) {
    long nowNano = nanoClock.getAsLong();
    Instant nowInstant = wallClock.instant();
    LocalDate observedDay = DailyGrants.businessDay(nowInstant);
    long totalNanos = computeElapsedNanos(watermark, nowNano);
    long serverElapsedSec = totalNanos / NANOS_PER_SECOND;

    if (observedDay.isAfter(watermark.businessDayCst)) {
      watermark.businessDayCst = observedDay;
      long secondsIntoNewDay = Math.max(
          0L, nowInstant.getEpochSecond() - DailyGrants.dayStartEpochSecond(observedDay));
      serverElapsedSec = Math.min(serverElapsedSec, secondsIntoNewDay);
      totalNanos = Math.min(totalNanos, saturatingMultiplySeconds(serverElapsedSec));
    }

    long acceptedSec = computeAcceptedSeconds(serverElapsedSec, clientDeltaSeconds);
    if (acceptedSec == 0L) {
      advanceWatermark(watermark, nowNano, totalNanos, 0L, false);
      return readOnlyResult(characterId, watermark.businessDayCst, serverElapsedSec);
    }

    return persistCredit(
        characterId, watermark, nowNano, nowInstant.toEpochMilli(),
        totalNanos, serverElapsedSec, acceptedSec);
  }

  private SaveResult persistCredit(
      int characterId,
      SessionWatermark watermark,
      long nowNano,
      long saveEpochMs,
      long totalNanos,
      long serverElapsedSec,
      long acceptedSec) {
    ensureSchema();
    LocalDate businessDay = watermark.businessDayCst;
    try (Connection connection = database.open();
        WriteTxn transaction = WriteTxn.withFiveSecondWait(connection)) {
      LedgerSnapshot current = selectSnapshot(connection, characterId, businessDay);
      long priorTotal = Math.max(current.totalSeconds(), selectMaxTotalSeconds(connection, characterId));
      long remainingDailyCap = Math.max(0L, MAX_DAILY_SECONDS - current.dailySeconds());
      long creditedSec = Math.min(acceptedSec, remainingDailyCap);
      long nextDaily = Math.addExact(current.dailySeconds(), creditedSec);
      long nextTotal = Math.addExact(priorTotal, creditedSec);

      upsertLedgerRow(connection, characterId, businessDay, nextDaily, nextTotal, saveEpochMs);
      transaction.commit();

      boolean reachedDailyCap = nextDaily >= MAX_DAILY_SECONDS;
      advanceWatermark(watermark, nowNano, totalNanos, creditedSec, reachedDailyCap);
      return new SaveResult(
          characterId, businessDay, serverElapsedSec, creditedSec, nextDaily, nextTotal, true);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to persist L010 connection time ledger", failure);
    }
  }

  private SaveResult readOnlyResult(int characterId, LocalDate businessDay, long serverElapsedSec) {
    LedgerSnapshot snapshot = querySnapshot(characterId, businessDay);
    long totalSeconds = Math.max(snapshot.totalSeconds(), queryTotalOnlineSeconds(characterId));
    return new SaveResult(
        characterId, businessDay, serverElapsedSec, 0L, snapshot.dailySeconds(), totalSeconds, true);
  }

  private static long computeElapsedNanos(SessionWatermark watermark, long nowNano) {
    long deltaNanos = Math.max(0L, nowNano - watermark.lastAckNano);
    return saturatingAdd(deltaNanos, watermark.carryNanos);
  }

  private static long computeAcceptedSeconds(long serverElapsedSec, OptionalLong clientDeltaSeconds) {
    if (clientDeltaSeconds.isEmpty()) {
      return serverElapsedSec;
    }
    long sanitizedClientDelta = Math.max(0L, clientDeltaSeconds.getAsLong());
    return Math.min(sanitizedClientDelta, serverElapsedSec);
  }

  private static void advanceWatermark(
      SessionWatermark watermark,
      long nowNano,
      long totalNanos,
      long creditedSeconds,
      boolean reachedDailyCap) {
    if (reachedDailyCap) {
      watermark.lastAckNano = nowNano;
      watermark.carryNanos = 0L;
      return;
    }
    long consumedNanos = saturatingMultiplySeconds(creditedSeconds);
    long remainingNanos = Math.max(0L, totalNanos - consumedNanos);
    if (remainingNanos < NANOS_PER_SECOND) {
      watermark.lastAckNano = nowNano;
      watermark.carryNanos = remainingNanos;
      return;
    }
    long unconsumedSeconds = remainingNanos / NANOS_PER_SECOND;
    watermark.lastAckNano = nowNano - saturatingMultiplySeconds(unconsumedSeconds);
    watermark.carryNanos = remainingNanos % NANOS_PER_SECOND;
  }

  private static long saturatingAdd(long left, long right) {
    if (right > 0L && left > Long.MAX_VALUE - right) {
      return Long.MAX_VALUE;
    }
    return left + right;
  }

  private static long saturatingMultiplySeconds(long seconds) {
    if (seconds <= 0L) {
      return 0L;
    }
    if (seconds >= Long.MAX_VALUE / NANOS_PER_SECOND) {
      return Long.MAX_VALUE;
    }
    return seconds * NANOS_PER_SECOND;
  }

  private static void validateCharacterId(int characterId) {
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }

  private static boolean tableExists(Connection connection) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SQL_TABLE_EXISTS)) {
      statement.setString(1, TABLE_LEDGER);
      try (ResultSet resultSet = statement.executeQuery()) {
        return resultSet.next();
      }
    }
  }

  private static LedgerSnapshot selectSnapshot(
      Connection connection, int characterId, LocalDate businessDayCst) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SQL_SELECT_DAILY)) {
      statement.setInt(1, characterId);
      statement.setString(2, businessDayCst.toString());
      try (ResultSet resultSet = statement.executeQuery()) {
        if (!resultSet.next()) {
          return new LedgerSnapshot(characterId, businessDayCst, 0L, 0L, 0L);
        }
        return new LedgerSnapshot(
            characterId,
            businessDayCst,
            resultSet.getLong(1),
            resultSet.getLong(2),
            resultSet.getLong(3));
      }
    }
  }

  private static long selectMaxTotalSeconds(Connection connection, int characterId)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SQL_SELECT_MAX_TOTAL)) {
      statement.setInt(1, characterId);
      try (ResultSet resultSet = statement.executeQuery()) {
        return resultSet.next() ? resultSet.getLong(1) : 0L;
      }
    }
  }

  private static void upsertLedgerRow(
      Connection connection,
      int characterId,
      LocalDate businessDayCst,
      long dailySeconds,
      long totalSeconds,
      long lastSaveEpochMs)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(SQL_UPSERT_LEDGER)) {
      statement.setInt(1, characterId);
      statement.setString(2, businessDayCst.toString());
      statement.setLong(3, dailySeconds);
      statement.setLong(4, totalSeconds);
      statement.setLong(5, lastSaveEpochMs);
      statement.executeUpdate();
    }
  }
}
