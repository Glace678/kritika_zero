// 【模块职责】提供 p3_worn 双入口契约：只读有效穿戴视图（过滤 expire_time）与写事务原始槽位视图（不过滤 expire_time）。
// 【上游入口与下游输出】只读路径调用 activeWorn/filterActiveWorn，写事务 Phase3Gear.change 调用 findRawSlotForMutation/rawWornForMutation。
// 【线程模型与不变量】无状态纯只读查询，绝不写入 p3_worn 或 character_inventory；只读视图 fail-closed，写事务视图严禁过滤过期行。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L070_P3WornAppearanceFuzzTest 核对 V-A3 复现、过期卸下/覆盖回归与缺列兼容。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.Phase3Gear;

/**
 * Stateless dual-contract guard for {@code p3_worn} appearance queries vs. write-transaction slot
 * lookup.
 *
 * <p><b>Read-only active view</b> ({@link #activeWorn}, {@link #filterActiveWorn}, {@link
 * #countExpiredWorn}): strips expired or malformed {@code expire_time} items fail-closed for
 * wardrobe rendering, sync, broadcast, and dye resolution. Never mutates DB state.
 *
 * <p><b>Write-transaction raw view</b> ({@link #rawWornForMutation}, {@link
 * #findRawSlotForMutation}): intentionally does <em>NOT</em> filter {@code expire_time}. Write
 * transactions such as {@code Phase3Gear.change} MUST locate the existing {@code old} slot row from
 * the unfiltered raw worn list; applying {@link #filterActiveWorn} to write-transaction slot lookup
 * welds expired items into {@code p3_worn} (unequip throws {@link IllegalArgumentException}, and
 * overwrite equip hits {@code PRIMARY KEY(character_id, tab, slot)}).
 */
public final class L070_P3WornAppearanceGuard {
  private static final int QUERY_BATCH_SIZE = 400;
  private static final String BLANK_EXPIRE_EXPR =
      "trim(coalesce(expire_time,''), ' ' || char(9) || char(10) || char(13))";
  private static final String ALIASED_BLANK_EXPIRE_EXPR =
      "trim(coalesce(v.expire_time,''), ' ' || char(9) || char(10) || char(13))";
  private static final String RAW_WORN_SQL =
      "SELECT f.tab,f.slot,v.id,i.row_id,i.Id,v.grade,v.durability,v.item_serial,"
          + "v.item_serial_hi,v.enhance_level,coalesce(p.visible,f.visible),"
          + "coalesce(i.EquipInfo_PetInfoId,''),coalesce(i.EquipInfo_EquipmentSetInfoId,''),"
          + "i.EquipInfo_Status_key,i.EquipInfo_Status_value"
          + " FROM p3_worn f JOIN character_inventory v ON v.id=f.instance AND"
          + " v.character_id=f.character_id AND v.equipped=1 JOIN ItemInfo i ON"
          + " i.row_id=v.item_row_id AND i.Id=v.item_id LEFT JOIN p4_avatar_visibility p ON"
          + " p.character_id=f.character_id AND p.tab=f.tab AND p.slot=f.slot WHERE"
          + " f.character_id=? ORDER BY f.tab,f.slot";

  private record InventorySchema(boolean exists, boolean hasExpireTime) {}

  private L070_P3WornAppearanceGuard() {}

  // =========================================================================
  // 1. Read-only active worn view (filters expire_time, fail-closed)
  // =========================================================================

  /**
   * Read-only active worn filter using UTC system clock. Do NOT pass its output to write-txn slot
   * lookup ({@code Phase3Gear.change}); use {@link #findRawSlotForMutation} instead.
   */
  public static List<Phase3Gear.Worn> filterActiveWorn(
      Database db, long characterId, List<Phase3Gear.Worn> rawWorn) {
    return filterActiveWorn(db, characterId, rawWorn, Clock.systemUTC());
  }

  public static List<Phase3Gear.Worn> filterActiveWorn(
      Database db, long characterId, List<Phase3Gear.Worn> rawWorn, Clock clock) {
    if (rawWorn == null || rawWorn.isEmpty()) {
      return List.of();
    }
    requireDatabaseAndInputs(db, characterId, clock);
    try (Connection connection = db.open()) {
      return filterActiveWorn(connection, characterId, rawWorn, clock);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Filter active worn appearance state", sqlFailure);
    }
  }

  public static List<Phase3Gear.Worn> filterActiveWorn(
      Connection connection, long characterId, List<Phase3Gear.Worn> rawWorn, Clock clock)
      throws SQLException {
    if (rawWorn == null || rawWorn.isEmpty()) {
      return List.of();
    }
    requireConnectionAndInputs(connection, characterId, clock);
    List<Long> instanceIds = collectValidInstanceIds(rawWorn);
    if (instanceIds.isEmpty()) {
      return List.of();
    }
    InventorySchema schema = inspectInventorySchema(connection);
    if (!schema.exists()) {
      return copyNonNull(rawWorn);
    }
    Set<Long> activeIds =
        queryActiveInstances(
            connection, characterId, instanceIds, schema.hasExpireTime(), clock.millis());
    return retainActiveInOrder(rawWorn, activeIds);
  }

  public static List<Phase3Gear.Worn> activeWorn(Database db, long characterId) {
    return activeWorn(db, characterId, Clock.systemUTC());
  }

  public static List<Phase3Gear.Worn> activeWorn(Database db, long characterId, Clock clock) {
    requireDatabaseAndInputs(db, characterId, clock);
    List<Phase3Gear.Worn> rawWorn = Phase3Gear.worn(db, characterId);
    return filterActiveWorn(db, characterId, rawWorn, clock);
  }

  public static int countExpiredWorn(Database db, long characterId) {
    return countExpiredWorn(db, characterId, Clock.systemUTC());
  }

  public static int countExpiredWorn(Database db, long characterId, Clock clock) {
    requireDatabaseAndInputs(db, characterId, clock);
    try (Connection connection = db.open()) {
      return countExpiredWorn(connection, characterId, clock);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Count expired worn appearance rows", sqlFailure);
    }
  }

  // =========================================================================
  // 2. Write-transaction raw slot view (does NOT filter expire_time)
  // =========================================================================

  /**
   * Returns all {@code p3_worn} rows for {@code characterId} joined with {@code
   * character_inventory} ({@code equipped=1}) WITHOUT filtering {@code expire_time}.
   *
   * <p>Contract: strictly for write transactions (e.g. {@code Phase3Gear.change}) that must locate
   * an existing slot row—including expired items—before unequipping or overwriting. Do NOT return
   * this unfiltered list to rendering, sync, broadcast, or dye consumers; use {@link #activeWorn}
   * instead.
   */
  public static List<Phase3Gear.Worn> rawWornForMutation(Database db, long characterId) {
    requireDatabaseAndCharacter(db, characterId);
    try (Connection connection = db.open()) {
      return rawWornForMutation(connection, characterId);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read raw worn state for mutation", sqlFailure);
    }
  }

  /**
   * Connection-scoped variant of {@link #rawWornForMutation(Database, long)} for reuse inside an
   * active write transaction ({@code WriteTxn}). Intentionally does NOT filter {@code expire_time}.
   */
  public static List<Phase3Gear.Worn> rawWornForMutation(Connection connection, long characterId)
      throws SQLException {
    requireConnectionAndCharacter(connection, characterId);
    var wornList = new ArrayList<Phase3Gear.Worn>();
    try (PreparedStatement statement = connection.prepareStatement(RAW_WORN_SQL)) {
      statement.setLong(1, characterId);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          long serial = (rows.getLong(8) & 0xffffffffL) | (rows.getLong(9) << 32);
          wornList.add(
              new Phase3Gear.Worn(
                  rows.getInt(1),
                  rows.getInt(2),
                  rows.getLong(3),
                  rows.getLong(4),
                  rows.getString(5),
                  rows.getString(6),
                  rows.getFloat(7),
                  serial,
                  rows.getInt(10),
                  rows.getInt(11) != 0,
                  rows.getString(12),
                  rows.getString(13),
                  rows.getString(14),
                  rows.getString(15)));
        }
      }
    }
    return List.copyOf(wornList);
  }

  /**
   * Locates the existing {@code old} worn entry for {@code (tab, slot)} from an UNFILTERED raw
   * worn list (e.g. {@link #rawWornForMutation} or private {@code Phase3Gear.worn(Connection, long)}
   * ).
   *
   * <p>Contract: callers MUST NEVER pass the output of {@link #filterActiveWorn} or {@link
   * #activeWorn} here. Filtering out expired items makes {@code old == null} during {@code
   * Phase3Gear.change}, causing unequip to throw {@link IllegalArgumentException} and overwrite
   * equip to violate {@code PRIMARY KEY(character_id, tab, slot)}.
   */
  public static Phase3Gear.Worn findRawSlotForMutation(
      List<Phase3Gear.Worn> rawWorn, int tab, int slot) {
    if (rawWorn == null || rawWorn.isEmpty()) {
      return null;
    }
    for (Phase3Gear.Worn worn : rawWorn) {
      if (worn != null && worn.tab() == tab && worn.slot() == slot) {
        return worn;
      }
    }
    return null;
  }

  /**
   * Connection-scoped helper that reads unfiltered {@link #rawWornForMutation(Connection, long)}
   * and locates {@code (tab, slot)} for a write transaction.
   */
  public static Phase3Gear.Worn findRawSlotForMutation(
      Connection connection, long characterId, int tab, int slot) throws SQLException {
    return findRawSlotForMutation(rawWornForMutation(connection, characterId), tab, slot);
  }

  private static int countExpiredWorn(Connection connection, long characterId, Clock clock)
      throws SQLException {
    if (!tableExists(connection, "p3_worn")) {
      return 0;
    }
    InventorySchema schema = inspectInventorySchema(connection);
    if (!schema.exists() || !schema.hasExpireTime()) {
      return 0;
    }
    String sql =
        "SELECT COUNT(*) FROM p3_worn f JOIN character_inventory v"
            + " ON v.id=f.instance AND v.character_id=f.character_id AND v.equipped=1"
            + " WHERE f.character_id=?"
            + " AND "
            + ALIASED_BLANK_EXPIRE_EXPR
            + "<>''"
            + " AND (julianday(v.expire_time) IS NULL"
            + " OR julianday(v.expire_time) <= julianday(?, 'unixepoch'))";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setLong(1, characterId);
      statement.setDouble(2, toEpochSeconds(clock.millis()));
      try (var rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void requireDatabaseAndCharacter(Database db, long characterId) {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }

  private static void requireDatabaseAndInputs(Database db, long characterId, Clock clock) {
    requireDatabaseAndCharacter(db, characterId);
    if (clock == null) {
      throw new IllegalArgumentException("Clock must not be null");
    }
  }

  private static void requireConnectionAndCharacter(Connection connection, long characterId) {
    if (connection == null) {
      throw new IllegalArgumentException("Connection must not be null");
    }
    if (characterId <= 0) {
      throw new IllegalArgumentException("characterId must be positive: " + characterId);
    }
  }

  private static void requireConnectionAndInputs(
      Connection connection, long characterId, Clock clock) {
    requireConnectionAndCharacter(connection, characterId);
    if (clock == null) {
      throw new IllegalArgumentException("Clock must not be null");
    }
  }

  private static List<Long> collectValidInstanceIds(List<Phase3Gear.Worn> rawWorn) {
    var ids = new LinkedHashSet<Long>(rawWorn.size());
    for (Phase3Gear.Worn worn : rawWorn) {
      if (worn != null && worn.instance() > 0) {
        ids.add(worn.instance());
      }
    }
    return List.copyOf(ids);
  }

  private static List<Phase3Gear.Worn> copyNonNull(List<Phase3Gear.Worn> rawWorn) {
    var result = new ArrayList<Phase3Gear.Worn>(rawWorn.size());
    for (Phase3Gear.Worn worn : rawWorn) {
      if (worn != null) {
        result.add(worn);
      }
    }
    return List.copyOf(result);
  }

  private static List<Phase3Gear.Worn> retainActiveInOrder(
      List<Phase3Gear.Worn> rawWorn, Set<Long> activeIds) {
    var filtered = new ArrayList<Phase3Gear.Worn>(rawWorn.size());
    for (Phase3Gear.Worn worn : rawWorn) {
      if (worn != null && activeIds.contains(worn.instance())) {
        filtered.add(worn);
      }
    }
    return List.copyOf(filtered);
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      statement.setString(1, tableName);
      try (var rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static InventorySchema inspectInventorySchema(Connection connection) throws SQLException {
    boolean exists = false;
    boolean hasExpireTime = false;
    try (PreparedStatement statement =
            connection.prepareStatement("PRAGMA table_info(character_inventory)");
        var rows = statement.executeQuery()) {
      while (rows.next()) {
        exists = true;
        if ("expire_time".equalsIgnoreCase(rows.getString("name"))) {
          hasExpireTime = true;
        }
      }
    }
    return new InventorySchema(exists, hasExpireTime);
  }

  private static Set<Long> queryActiveInstances(
      Connection connection,
      long characterId,
      List<Long> instanceIds,
      boolean hasExpireTime,
      long nowMillis)
      throws SQLException {
    var active = new HashSet<Long>(instanceIds.size());
    for (int start = 0; start < instanceIds.size(); start += QUERY_BATCH_SIZE) {
      int end = Math.min(start + QUERY_BATCH_SIZE, instanceIds.size());
      queryActiveBatch(
          connection, characterId, instanceIds.subList(start, end), hasExpireTime, nowMillis, active);
    }
    return active;
  }

  private static void queryActiveBatch(
      Connection connection,
      long characterId,
      List<Long> batch,
      boolean hasExpireTime,
      long nowMillis,
      Set<Long> active)
      throws SQLException {
    String placeholders = String.join(",", Collections.nCopies(batch.size(), "?"));
    String expireClause =
        hasExpireTime
            ? " AND (" + BLANK_EXPIRE_EXPR + "='' OR julianday(expire_time) > julianday(?, 'unixepoch'))"
            : "";
    String sql =
        "SELECT id FROM character_inventory WHERE character_id=? AND equipped=1"
            + expireClause
            + " AND id IN ("
            + placeholders
            + ")";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      int paramIndex = 1;
      statement.setLong(paramIndex++, characterId);
      if (hasExpireTime) {
        statement.setDouble(paramIndex++, toEpochSeconds(nowMillis));
      }
      for (Long id : batch) {
        statement.setLong(paramIndex++, id);
      }
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          active.add(rows.getLong(1));
        }
      }
    }
  }

  private static double toEpochSeconds(long epochMillis) {
    return epochMillis / 1000.0d;
  }
}
