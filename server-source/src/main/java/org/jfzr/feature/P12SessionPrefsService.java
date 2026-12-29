/* 【模块职责】无损持久化 HUD 偏移与玩家选项原始载荷，并提供只读疲劳活动窗口判定。
 * 【上游入口与下游输出】供 P12EventSessionService 处理 0xDEDD/0x5C9F/0x0F7C；读写 p12_player_preferences 与 p12_event_config。
 * 【线程模型与不变量】建表在独立事务外幂等提交；空载荷绝不覆盖已有配置；0x0F7C 保持严格只读不写计数器。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更编码前缀或时间窗逻辑后运行 P12SessionPrefsAndMiscEventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Base64;
import java.util.Optional;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;

/**
 * Lossless session preference storage (0xDEDD/0x5C9F) and configurable event window lookup
 * (0x0F7C) backed by SQLite WAL.
 */
public final class P12SessionPrefsService {
  public static final String EVENT_KEY_FATIGUE = "fatigue_event";
  private static final String B64_PREFIX = "b64:";
  private static final String LEGACY_SENTINEL = "SAVED";
  private static final int MAX_RAW_PREF_BYTES = 65536;

  private static final String CONFIG_SCHEMA_SQL =
      "CREATE TABLE IF NOT EXISTS p12_event_config ("
          + "event_key TEXT PRIMARY KEY,"
          + "enabled INTEGER NOT NULL DEFAULT 0 CHECK(enabled IN (0, 1)),"
          + "start_epoch_ms INTEGER NOT NULL DEFAULT 0,"
          + "end_epoch_ms INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL)";

  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  private P12SessionPrefsService() {}

  private static final class SchemaGate {
    private volatile boolean committed;

    void ensure(P12WaveStateDao dao) {
      if (!committed) {
        initOnce(dao);
      }
    }

    private synchronized void initOnce(P12WaveStateDao dao) {
      if (committed) {
        return;
      }
      dao.runAtomic(true, connection -> {
        try (Statement statement = connection.createStatement()) {
          statement.execute(CONFIG_SCHEMA_SQL);
        }
        return true;
      });
      committed = true;
    }
  }

  private static synchronized SchemaGate gateFor(Database database) {
    return SCHEMA_GATES.computeIfAbsent(database, ignored -> new SchemaGate());
  }

  /** Idempotently ensures p12_event_config exists outside any business transaction. */
  public static void ensureConfigSchema(P12WaveStateDao dao) {
    if (dao == null || dao.database() == null) {
      return;
    }
    gateFor(dao.database()).ensure(dao);
  }

  public static String preferenceKey(int opcode) {
    return "session_pref_" + Integer.toHexString(opcode);
  }

  /**
   * Persists raw client preference bytes for 0xDEDD or 0x5C9F. Rejects empty or oversized payloads
   * without overwriting any previously saved valid configuration.
   */
  public static boolean saveRawPreference(
      P12WaveStateDao stateDao, int characterId, int opcode, byte[] body) {
    if (stateDao == null || characterId <= 0 || body == null || body.length == 0) {
      return false;
    }
    if (body.length > MAX_RAW_PREF_BYTES) {
      return false;
    }
    String encoded = B64_PREFIX + Base64.getEncoder().encodeToString(body);
    stateDao.putPreference(characterId, preferenceKey(opcode), encoded);
    return true;
  }

  /** Restores previously persisted raw preference bytes for relogin or verification. */
  public static Optional<byte[]> loadRawPreference(
      P12WaveStateDao stateDao, int characterId, int opcode) {
    if (stateDao == null || characterId <= 0) {
      return Optional.empty();
    }
    String stored = stateDao.getPreference(characterId, preferenceKey(opcode), "");
    if (stored.isEmpty() || LEGACY_SENTINEL.equals(stored) || !stored.startsWith(B64_PREFIX)) {
      return Optional.empty();
    }
    try {
      byte[] decoded = Base64.getDecoder().decode(stored.substring(B64_PREFIX.length()));
      return decoded.length == 0 ? Optional.empty() : Optional.of(decoded);
    } catch (IllegalArgumentException malformed) {
      return Optional.empty();
    }
  }

  public static Optional<byte[]> loadCustomHudOffset(P12WaveStateDao stateDao, int characterId) {
    return loadRawPreference(stateDao, characterId, P12EventSessionService.OP_UPDATE_CUSTOM_HUD_OFFSET);
  }

  public static Optional<byte[]> loadPlayerOption(P12WaveStateDao stateDao, int characterId) {
    return loadRawPreference(stateDao, characterId, P12EventSessionService.OP_UPDATE_PLAYER_OPTION);
  }

  /** Upserts a configurable event active window into p12_event_config. */
  public static void upsertEventWindow(
      P12WaveStateDao dao, String eventKey, boolean enabled, long startEpochMs, long endEpochMs) {
    if (dao == null || eventKey == null || eventKey.isBlank()) {
      throw new IllegalArgumentException("Invalid event window configuration");
    }
    ensureConfigSchema(dao);
    String sql =
        "INSERT INTO p12_event_config(event_key, enabled, start_epoch_ms, end_epoch_ms, updated_at) "
            + "VALUES(?, ?, ?, ?, ?) "
            + "ON CONFLICT(event_key) DO UPDATE SET "
            + "enabled = excluded.enabled, start_epoch_ms = excluded.start_epoch_ms, "
            + "end_epoch_ms = excluded.end_epoch_ms, updated_at = excluded.updated_at";
    dao.runAtomic(true, connection -> {
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setString(1, eventKey.trim());
        statement.setInt(2, enabled ? 1 : 0);
        statement.setLong(3, startEpochMs);
        statement.setLong(4, endEpochMs);
        statement.setLong(5, System.currentTimeMillis());
        statement.executeUpdate();
      }
      return true;
    });
  }

  /** Read-only fatigue event active check for 0x0F7C at current system time. */
  public static boolean isFatigueEventActive(P12WaveStateDao dao) {
    return isEventActive(dao, EVENT_KEY_FATIGUE, System.currentTimeMillis());
  }

  /** Read-only event window evaluation against p12_event_config; never mutates counters. */
  public static boolean isEventActive(P12WaveStateDao dao, String eventKey, long nowEpochMs) {
    if (dao == null || dao.database() == null || eventKey == null || eventKey.isBlank()) {
      return false;
    }
    try (Connection connection = dao.database().open()) {
      if (!TradeModels.tableExists(connection, "p12_event_config")) {
        return false;
      }
      return queryWindowActive(connection, eventKey.trim(), nowEpochMs);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to evaluate event config: " + eventKey, failure);
    }
  }

  private static boolean queryWindowActive(
      Connection connection, String eventKey, long nowEpochMs) throws SQLException {
    String sql =
        "SELECT enabled, start_epoch_ms, end_epoch_ms FROM p12_event_config WHERE event_key = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, eventKey);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next() || rows.getInt(1) != 1) {
          return false;
        }
        long start = rows.getLong(2);
        long end = rows.getLong(3);
        boolean afterStart = start <= 0L || nowEpochMs >= start;
        boolean beforeEnd = end <= 0L || nowEpochMs <= end;
        return afterStart && beforeEnd;
      }
    }
  }
}
