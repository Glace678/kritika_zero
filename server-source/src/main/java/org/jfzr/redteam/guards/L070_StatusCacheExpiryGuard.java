// 【职责】独立无状态守卫：只读汇总 p3_worn 穿戴表的最早到期毫秒并检测已过期驻留项，收紧角色状态缓存 TTL。
// 【上下游】供 StatusItemProjection.nextExpiryEpochMs 接线调用；读取 p3_worn 与 character_inventory，复用 TradeModels 元数据校验。
// 【线程/不变量】完全无状态、线程安全、只读不改库；时间解析统一按 UTC/ISO-8601 对齐 SQLite julianday，损坏日期按 fail-closed 保守即时失效。
// 【验证入口】编译 server.jar 后运行 org.jfzr.redteam.fuzz.L070_StatusCacheExpiryFuzzTest。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L070_StatusCacheExpiryGuard {
  private static final Logger LOG = LoggerFactory.getLogger(L070_StatusCacheExpiryGuard.class);
  private static final String P3_WORN_EXPIRY_SQL =
      "SELECT v.expire_time FROM p3_worn f JOIN character_inventory v ON"
          + " v.id=f.instance AND v.character_id=f.character_id WHERE f.character_id=? AND"
          + " f.tab IN (1, 3) AND v.equipped=1 AND"
          + " trim(coalesce(v.expire_time,''), ' ' || char(9) || char(10) || char(13))<>''";

  private L070_StatusCacheExpiryGuard() {}

  public static long earliestP3WornExpiryMs(Database db, long characterId) throws SQLException {
    return earliestP3WornExpiryMs(db, characterId, Clock.systemUTC());
  }

  public static long earliestP3WornExpiryMs(Database db, long characterId, Clock clock)
      throws SQLException {
    Objects.requireNonNull(clock, "clock");
    if (db == null || characterId <= 0L) {
      return Long.MAX_VALUE;
    }
    long nowMs = clock.millis();
    long earliest = Long.MAX_VALUE;
    try (Connection conn = db.open()) {
      if (!hasRequiredSchema(conn)) {
        return Long.MAX_VALUE;
      }
      earliest = scanEarliestFutureExpiryMs(conn, characterId, nowMs);
    }
    return earliest;
  }

  public static long tightenNextExpiryEpochMs(Database db, long characterId, long baseExpiryMs)
      throws SQLException {
    return tightenNextExpiryEpochMs(db, characterId, baseExpiryMs, Clock.systemUTC());
  }

  public static long tightenNextExpiryEpochMs(
      Database db, long characterId, long baseExpiryMs, Clock clock) throws SQLException {
    long p3Earliest = earliestP3WornExpiryMs(db, characterId, clock);
    return Math.min(baseExpiryMs, p3Earliest);
  }

  public static boolean hasExpiredActiveP3Worn(Database db, long characterId) throws SQLException {
    return hasExpiredActiveP3Worn(db, characterId, Clock.systemUTC());
  }

  public static boolean hasExpiredActiveP3Worn(Database db, long characterId, Clock clock)
      throws SQLException {
    Objects.requireNonNull(clock, "clock");
    if (db == null || characterId <= 0L) {
      return false;
    }
    long nowMs = clock.millis();
    try (Connection conn = db.open()) {
      if (!hasRequiredSchema(conn)) {
        return false;
      }
      return detectExpiredActiveRow(conn, characterId, nowMs);
    }
  }

  private static boolean hasRequiredSchema(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, "p3_worn")
        && TradeModels.tableExists(conn, "character_inventory")
        && TradeModels.columnExists(conn, "character_inventory", "expire_time");
  }

  private static long scanEarliestFutureExpiryMs(
      Connection conn, long characterId, long nowMs) throws SQLException {
    long earliest = Long.MAX_VALUE;
    try (PreparedStatement ps = conn.prepareStatement(P3_WORN_EXPIRY_SQL)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          earliest = mergeFutureExpiry(characterId, rows.getString(1), nowMs, earliest);
        }
      }
    }
    return earliest;
  }

  private static long mergeFutureExpiry(
      long characterId, String rawExpire, long nowMs, long currentEarliest) {
    if (rawExpire == null || rawExpire.isBlank()) {
      return currentEarliest;
    }
    Long parsedMs = parseExpireEpochMs(characterId, rawExpire);
    if (parsedMs == null) {
      return Math.min(currentEarliest, nowMs);
    }
    if (parsedMs > nowMs) {
      return Math.min(currentEarliest, parsedMs);
    }
    return currentEarliest;
  }

  private static boolean detectExpiredActiveRow(
      Connection conn, long characterId, long nowMs) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(P3_WORN_EXPIRY_SQL)) {
      ps.setLong(1, characterId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          if (isExpiredOrCorrupt(characterId, rows.getString(1), nowMs)) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static boolean isExpiredOrCorrupt(long characterId, String rawExpire, long nowMs) {
    if (rawExpire == null || rawExpire.isBlank()) {
      return false;
    }
    Long parsedMs = parseExpireEpochMs(characterId, rawExpire);
    return parsedMs == null || parsedMs <= nowMs;
  }

  private static Long parseExpireEpochMs(long characterId, String rawExpire) {
    String normalized = normalizeIsoText(rawExpire);
    try {
      if (normalized.endsWith("Z") || normalized.endsWith("z")) {
        String utcText = normalized.substring(0, normalized.length() - 1) + "Z";
        return Instant.parse(utcText).toEpochMilli();
      }
      if (hasTimezoneOffset(normalized)) {
        return OffsetDateTime.parse(normalized).toInstant().toEpochMilli();
      }
      if (normalized.length() == 10) {
        return LocalDate.parse(normalized).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
      }
      return LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC).toEpochMilli();
    } catch (DateTimeParseException failure) {
      LOG.warn(
          "[L070_StatusCacheExpiryGuard] Unparseable p3_worn expire_time='{}' for characterId={};"
              + " applying fail-closed expiry",
          rawExpire,
          characterId,
          failure);
      return null;
    }
  }

  private static String normalizeIsoText(String rawExpire) {
    String trimmed = rawExpire.trim();
    if (trimmed.length() > 10 && trimmed.charAt(10) == ' ') {
      return trimmed.substring(0, 10) + "T" + trimmed.substring(11);
    }
    return trimmed;
  }

  private static boolean hasTimezoneOffset(String isoText) {
    if (isoText.length() <= 10) {
      return false;
    }
    String timePart = isoText.substring(10);
    return timePart.indexOf('+') >= 0 || timePart.indexOf('-') >= 0;
  }
}
