/* 【模块职责】无状态核验在线会话持有的 EquipmentSnapshot 中是否存在已过期或已脱卸装备实例，提供最早到期毫秒快筛并在失效时回源刷新。
 * 【上游入口与下游输出】供 ActorEquipmentStatusSync、ConsumableResourceSync、EquipmentSync 与 WornOptionAudit 调用；只读查询 character_inventory 并委托 EquipmentDao.snapshot 刷新。
 * 【线程模型与不变量】无状态纯静态方法且可注入 Clock，线程安全；仅执行只读点查，未过期或快筛未到期时原样返回原快照引用，损坏时间戳 fail-closed，缺失表/列时安全回退不抛错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整时间戳解析、快筛或失效判据后运行 L070_SessionSnapshotExpiryFuzzTest 与 server-source/test.py。
 */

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
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.economy.TradeModels;

public final class L070_SessionSnapshotExpiryGuard {
  private static final DateTimeFormatter SQLITE_SPACE_UTC =
      new DateTimeFormatterBuilder()
          .appendPattern("yyyy-MM-dd HH:mm:ss")
          .optionalStart()
          .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
          .optionalEnd()
          .toFormatter();

  private L070_SessionSnapshotExpiryGuard() {}

  public static Set<Long> expiredInstanceIds(Database db, EquipmentSnapshot snapshot) {
    return expiredInstanceIds(db, snapshot, Clock.systemUTC());
  }

  public static Set<Long> expiredInstanceIds(
      Database db, EquipmentSnapshot snapshot, Clock clock) {
    if (db == null || snapshot == null || snapshot.items().isEmpty()) {
      return Set.of();
    }
    Set<Long> instanceIds = collectInstanceIds(snapshot);
    if (instanceIds.isEmpty()) {
      return Set.of();
    }
    long nowMs = effectiveClock(clock).millis();
    try (Connection conn = db.open()) {
      return queryExpiredInstanceIds(conn, snapshot.characterId(), instanceIds, nowMs);
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed to verify equipment snapshot expiry for character " + snapshot.characterId(), ex);
    }
  }

  public static boolean isSnapshotStaleForExpiry(Database db, EquipmentSnapshot snapshot) {
    return isSnapshotStaleForExpiry(db, snapshot, Clock.systemUTC());
  }

  public static boolean isSnapshotStaleForExpiry(
      Database db, EquipmentSnapshot snapshot, Clock clock) {
    return !expiredInstanceIds(db, snapshot, clock).isEmpty();
  }

  public static EquipmentSnapshot resolveFreshSnapshot(
      Database db, EquipmentDao dao, EquipmentSnapshot current) {
    return resolveFreshSnapshot(db, dao, current, Clock.systemUTC());
  }

  public static EquipmentSnapshot resolveFreshSnapshot(
      Database db, EquipmentDao dao, EquipmentSnapshot current, Clock clock) {
    if (current == null) {
      return null;
    }
    if (!isSnapshotStaleForExpiry(db, current, clock)) {
      return current;
    }
    Objects.requireNonNull(dao, "EquipmentDao is required to refresh stale snapshot");
    return dao.snapshot(current.characterId());
  }

  public static long earliestSnapshotExpiryMs(Database db, EquipmentSnapshot snapshot) {
    return earliestSnapshotExpiryMs(db, snapshot, Clock.systemUTC());
  }

  public static long earliestSnapshotExpiryMs(
      Database db, EquipmentSnapshot snapshot, Clock clock) {
    if (db == null || snapshot == null || snapshot.items().isEmpty()) {
      return Long.MAX_VALUE;
    }
    Set<Long> instanceIds = collectInstanceIds(snapshot);
    if (instanceIds.isEmpty()) {
      return Long.MAX_VALUE;
    }
    long nowMs = effectiveClock(clock).millis();
    try (Connection conn = db.open()) {
      return queryEarliestExpiryMs(conn, snapshot.characterId(), instanceIds, nowMs);
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed to compute earliest equipment snapshot expiry for character "
              + snapshot.characterId(),
          ex);
    }
  }

  public static EquipmentSnapshot resolveFreshSnapshotIfDue(
      Database db, EquipmentDao dao, EquipmentSnapshot current, long knownEarliestExpiryMs) {
    return resolveFreshSnapshotIfDue(db, dao, current, knownEarliestExpiryMs, Clock.systemUTC());
  }

  public static EquipmentSnapshot resolveFreshSnapshotIfDue(
      Database db,
      EquipmentDao dao,
      EquipmentSnapshot current,
      long knownEarliestExpiryMs,
      Clock clock) {
    if (current == null) {
      return null;
    }
    Clock activeClock = effectiveClock(clock);
    if (activeClock.millis() < knownEarliestExpiryMs) {
      return current;
    }
    return resolveFreshSnapshot(db, dao, current, activeClock);
  }

  public static boolean hasExpiredAuditTarget(
      Database db, long characterId, long instanceId) {
    return hasExpiredAuditTarget(db, characterId, instanceId, Clock.systemUTC());
  }

  public static boolean hasExpiredAuditTarget(
      Database db, long characterId, long instanceId, Clock clock) {
    if (db == null || characterId <= 0L || instanceId <= 0L) {
      return false;
    }
    long nowMs = effectiveClock(clock).millis();
    try (Connection conn = db.open()) {
      return isAuditTargetExpired(conn, characterId, instanceId, nowMs);
    } catch (SQLException ex) {
      throw new IllegalStateException(
          "Failed to audit equipment expiry for character " + characterId + " instance " + instanceId,
          ex);
    }
  }

  private static Clock effectiveClock(Clock clock) {
    return clock == null ? Clock.systemUTC() : clock;
  }

  private static Set<Long> collectInstanceIds(EquipmentSnapshot snapshot) {
    Set<Long> ids = new LinkedHashSet<>();
    for (EquipmentSnapshot.Item item : snapshot.items()) {
      if (item.inventoryId() > 0L) {
        ids.add(item.inventoryId());
      }
    }
    return ids;
  }

  private static Set<Long> queryExpiredInstanceIds(
      Connection conn, long characterId, Set<Long> instanceIds, long nowMs) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      return Set.of();
    }
    boolean hasExpireTime = TradeModels.columnExists(conn, "character_inventory", "expire_time");
    String sql = buildBatchQuery(instanceIds.size(), hasExpireTime);
    Set<Long> expired = new LinkedHashSet<>();
    Set<Long> found = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindBatchParameters(ps, characterId, instanceIds);
      try (ResultSet rs = ps.executeQuery()) {
        collectExpiredRows(rs, hasExpireTime, nowMs, found, expired);
      }
    }
    for (Long id : instanceIds) {
      if (!found.contains(id)) {
        expired.add(id);
      }
    }
    return Collections.unmodifiableSet(expired);
  }

  private static String buildBatchQuery(int count, boolean hasExpireTime) {
    StringBuilder sql = new StringBuilder("SELECT id, equipped");
    sql.append(hasExpireTime ? ", expire_time" : ", NULL AS expire_time");
    sql.append(" FROM character_inventory WHERE character_id=? AND id IN (");
    for (int i = 0; i < count; i++) {
      if (i > 0) {
        sql.append(',');
      }
      sql.append('?');
    }
    sql.append(')');
    return sql.toString();
  }

  private static void bindBatchParameters(
      PreparedStatement ps, long characterId, Set<Long> instanceIds) throws SQLException {
    ps.setLong(1, characterId);
    int index = 2;
    for (Long id : instanceIds) {
      ps.setLong(index++, id);
    }
  }

  private static void collectExpiredRows(
      ResultSet rs, boolean hasExpireTime, long nowMs, Set<Long> found, Set<Long> expired)
      throws SQLException {
    while (rs.next()) {
      long id = rs.getLong(1);
      found.add(id);
      int equipped = rs.getInt(2);
      String expireTime = hasExpireTime ? rs.getString(3) : null;
      if (isRowInvalidOrExpired(equipped, hasExpireTime, expireTime, nowMs)) {
        expired.add(id);
      }
    }
  }

  private static long queryEarliestExpiryMs(
      Connection conn, long characterId, Set<Long> instanceIds, long nowMs) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      return Long.MAX_VALUE;
    }
    boolean hasExpireTime = TradeModels.columnExists(conn, "character_inventory", "expire_time");
    String sql = buildBatchQuery(instanceIds.size(), hasExpireTime);
    Set<Long> found = new HashSet<>();
    long earliest = Long.MAX_VALUE;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bindBatchParameters(ps, characterId, instanceIds);
      try (ResultSet rs = ps.executeQuery()) {
        earliest = scanEarliestExpiryRows(rs, hasExpireTime, nowMs, found);
      }
    }
    if (found.size() < instanceIds.size()) {
      earliest = Math.min(earliest, nowMs);
    }
    return earliest;
  }

  private static long scanEarliestExpiryRows(
      ResultSet rs, boolean hasExpireTime, long nowMs, Set<Long> found) throws SQLException {
    long earliest = Long.MAX_VALUE;
    while (rs.next()) {
      found.add(rs.getLong(1));
      int equipped = rs.getInt(2);
      String expireTime = hasExpireTime ? rs.getString(3) : null;
      long rowExpiry = resolveRowExpiryMs(equipped, hasExpireTime, expireTime, nowMs);
      if (rowExpiry < earliest) {
        earliest = rowExpiry;
      }
    }
    return earliest;
  }

  private static long resolveRowExpiryMs(
      int equipped, boolean hasExpireTime, String rawExpireTime, long nowMs) {
    if (equipped != 1) {
      return nowMs;
    }
    if (!hasExpireTime || rawExpireTime == null || rawExpireTime.isBlank()) {
      return Long.MAX_VALUE;
    }
    Long epochMs = parseExpireEpochMs(rawExpireTime.trim());
    if (epochMs == null) {
      return nowMs;
    }
    return epochMs;
  }

  private static boolean isAuditTargetExpired(
      Connection conn, long characterId, long instanceId, long nowMs) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      return false;
    }
    boolean hasExpireTime = TradeModels.columnExists(conn, "character_inventory", "expire_time");
    String selectColumn = hasExpireTime ? "equipped, expire_time" : "equipped, NULL AS expire_time";
    String sql =
        "SELECT "
            + selectColumn
            + " FROM character_inventory WHERE character_id=? AND id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return true;
        }
        int equipped = rs.getInt(1);
        String expireTime = hasExpireTime ? rs.getString(2) : null;
        return isRowInvalidOrExpired(equipped, hasExpireTime, expireTime, nowMs);
      }
    }
  }

  private static boolean isRowInvalidOrExpired(
      int equipped, boolean hasExpireTime, String rawExpireTime, long nowMs) {
    if (equipped != 1) {
      return true;
    }
    if (!hasExpireTime) {
      return false;
    }
    return isExpiredTimestamp(rawExpireTime, nowMs);
  }

  static boolean isExpiredTimestamp(String rawExpireTime, long nowMs) {
    if (rawExpireTime == null || rawExpireTime.isBlank()) {
      return false;
    }
    Long epochMs = parseExpireEpochMs(rawExpireTime.trim());
    if (epochMs == null) {
      return true;
    }
    return epochMs <= nowMs;
  }

  private static Long parseExpireEpochMs(String text) {
    Long instantMs = tryParseInstant(text);
    if (instantMs != null) {
      return instantMs;
    }
    Long localMs = tryParseLocalDateTime(text);
    if (localMs != null) {
      return localMs;
    }
    return tryParseLocalDate(text);
  }

  private static Long tryParseInstant(String text) {
    try {
      return Instant.parse(text).toEpochMilli();
    } catch (DateTimeParseException notInstant) {
      try {
        return OffsetDateTime.parse(text).toInstant().toEpochMilli();
      } catch (DateTimeParseException notOffset) {
        return null;
      }
    }
  }

  private static Long tryParseLocalDateTime(String text) {
    try {
      return LocalDateTime.parse(text, SQLITE_SPACE_UTC).toInstant(ZoneOffset.UTC).toEpochMilli();
    } catch (DateTimeParseException notSqliteSpace) {
      try {
        return LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            .toInstant(ZoneOffset.UTC)
            .toEpochMilli();
      } catch (DateTimeParseException notIsoLocal) {
        return null;
      }
    }
  }

  private static Long tryParseLocalDate(String text) {
    try {
      return LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE)
          .atStartOfDay(ZoneOffset.UTC)
          .toInstant()
          .toEpochMilli();
    } catch (DateTimeParseException notDate) {
      return null;
    }
  }
}
