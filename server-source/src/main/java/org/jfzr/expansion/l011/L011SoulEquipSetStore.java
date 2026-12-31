// 【模块职责】管理 L011 多槽灵魂装备页持久化、三道唯一性防刷战力守卫与 p9_souls.equipped 状态同步。
// 【上下游】被灵魂穿戴/卸下/切页/强化入口调用；读写 l011_soul_* 与 p9_souls，并通知 L011SoulBonusCache 失效。
// 【线程模型与不变量】所有写操作在单一 SQLite WriteTxn 内原子提交；同页禁重复 oid、禁同系列 series_key、严禁越界槽位或页码。
// 【安全修改指南】不得绕过三道唯一性守卫与 equipped 同步；修改后运行 L011SoulEquipResonanceAndCombatPowerTest。
package org.jfzr.expansion.l011;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.feature.SoulInventorySlotSupport;

public final class L011SoulEquipSetStore {
  public static final int MAX_PAGES = 6;
  public static final int MAX_EQUIP_SLOTS = 6;
  public static final int DEFAULT_UNLOCKED_PAGES = 2;
  public static final int DEFAULT_UNLOCKED_SLOTS = 6;
  private static final int MAX_SOUL_LEVEL = SoulInventorySlotSupport.MAX_SOUL_LEVEL;

  public record EquippedSlot(
      int pageIndex, int equipSlot, long oid, String seriesKey, String kind, int level) {}

  private record SoulMeta(String kind, int level, String seriesKey) {}

  private L011SoulEquipSetStore() {}

  public static void ensureSchema(Database db) throws SQLException {
    require(db != null, "database must not be null");
    try (Connection connection = db.open()) {
      ensureSchema(connection);
    }
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    require(connection != null, "connection must not be null");
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS l011_soul_equip_slot("
              + "owner INTEGER NOT NULL,"
              + "page_index INTEGER NOT NULL CHECK(page_index>=0),"
              + "equip_slot INTEGER NOT NULL CHECK(equip_slot>=0),"
              + "oid INTEGER NOT NULL,"
              + "series_key TEXT NOT NULL,"
              + "PRIMARY KEY(owner,page_index,equip_slot),"
              + "UNIQUE(owner,page_index,oid),"
              + "UNIQUE(owner,page_index,series_key))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l011_soul_active_page("
              + "owner INTEGER PRIMARY KEY,"
              + "active_page INTEGER NOT NULL DEFAULT 0 CHECK(active_page>=0))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l011_soul_options("
              + "owner INTEGER NOT NULL,"
              + "oid INTEGER NOT NULL,"
              + "option_index INTEGER NOT NULL CHECK(option_index>=0),"
              + "stat_key TEXT NOT NULL,"
              + "stat_value REAL NOT NULL,"
              + "active INTEGER NOT NULL DEFAULT 1 CHECK(active IN (0,1)),"
              + "PRIMARY KEY(owner,oid,option_index))");
      installRevisionTriggers(connection, st);
    }
  }

  private static void installRevisionTriggers(Connection connection, Statement st)
      throws SQLException {
    if (!L011SoulBonusCache.tableExists(connection, "p3_status_revision")
        || !L011SoulBonusCache.tableExists(connection, "game_character")) {
      return;
    }
    for (String table :
        List.of("l011_soul_equip_slot", "l011_soul_active_page", "l011_soul_options")) {
      installOwnerTriggers(st, table);
    }
  }

  private static void installOwnerTriggers(Statement st, String table) throws SQLException {
    for (String op : List.of("INSERT", "UPDATE", "DELETE")) {
      String ref = op.equals("DELETE") ? "OLD" : "NEW";
      st.execute(
          "CREATE TRIGGER IF NOT EXISTS l011_rev_" + table + "_" + op
              + " AFTER " + op + " ON " + table
              + " BEGIN INSERT INTO p3_status_revision(character_id,revision)"
              + " SELECT " + ref + ".owner,1 WHERE EXISTS(SELECT 1 FROM game_character WHERE id="
              + ref + ".owner) ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
    }
  }

  public static void equipSoul(
      Database db, long owner, int pageIndex, int equipSlot, long oid,
      int unlockedPages, int unlockedEquipSlots) throws SQLException {
    validatePageAndSlot(owner, pageIndex, equipSlot, unlockedPages, unlockedEquipSlots);
    require(db != null && oid > 0, "invalid db or oid");
    L011SoulLifecycleCoordinator.inCharacterWriteTxn(
        db,
        owner,
        true,
        connection -> {
          SoulMeta meta = loadIdentifiedSoul(connection, owner, oid);
          verifyUniquenessGuards(connection, owner, pageIndex, equipSlot, oid, meta.seriesKey());
          exec(connection,
              "DELETE FROM l011_soul_equip_slot WHERE owner=? AND page_index=? AND equip_slot=?",
              owner, pageIndex, equipSlot);
          int inserted = exec(connection,
              "INSERT INTO l011_soul_equip_slot(owner,page_index,equip_slot,oid,series_key)"
                  + " VALUES(?,?,?,?,?)",
              owner, pageIndex, equipSlot, oid, meta.seriesKey());
          require(inserted == 1, "failed inserting soul equip slot");
          syncEquippedAndBumpRevision(connection, owner);
          return null;
        });
  }

  public static void unequipSlot(
      Database db, long owner, int pageIndex, int equipSlot,
      int unlockedPages, int unlockedEquipSlots) throws SQLException {
    validatePageAndSlot(owner, pageIndex, equipSlot, unlockedPages, unlockedEquipSlots);
    require(db != null, "database must not be null");
    L011SoulLifecycleCoordinator.inCharacterWriteTxn(
        db,
        owner,
        true,
        connection -> {
          int removed = exec(connection,
              "DELETE FROM l011_soul_equip_slot WHERE owner=? AND page_index=? AND equip_slot=?",
              owner, pageIndex, equipSlot);
          require(removed == 1, "no equipped soul at target slot");
          syncEquippedAndBumpRevision(connection, owner);
          return null;
        });
  }

  public static int unequipSoul(Database db, long owner, long oid) throws SQLException {
    require(db != null && owner > 0 && oid > 0, "invalid unequipSoul arguments");
    return L011SoulLifecycleCoordinator.inCharacterWriteTxn(
        db,
        owner,
        true,
        connection -> {
          int removed = exec(connection,
              "DELETE FROM l011_soul_equip_slot WHERE owner=? AND oid=?", owner, oid);
          require(removed > 0, "soul is not equipped in any page");
          syncEquippedAndBumpRevision(connection, owner);
          return removed;
        });
  }

  public static void switchActivePage(
      Database db, long owner, int targetPage, int unlockedPages) throws SQLException {
    require(db != null && owner > 0, "invalid db or owner");
    require(unlockedPages >= 1 && unlockedPages <= MAX_PAGES, "invalid unlockedPages");
    require(targetPage >= 0 && targetPage < unlockedPages, "targetPage out of unlocked bounds");
    L011SoulLifecycleCoordinator.inCharacterWriteTxn(
        db,
        owner,
        true,
        connection -> {
          exec(connection,
              "INSERT INTO l011_soul_active_page(owner,active_page) VALUES(?,?)"
                  + " ON CONFLICT(owner) DO UPDATE SET active_page=excluded.active_page",
              owner, targetPage);
          syncEquippedAndBumpRevision(connection, owner);
          return null;
        });
  }

  public static int enhanceSoul(Database db, long owner, long oid, int deltaLevels)
      throws SQLException {
    require(db != null && owner > 0 && oid > 0, "invalid enhanceSoul arguments");
    require(deltaLevels >= 1 && deltaLevels <= MAX_SOUL_LEVEL, "deltaLevels out of range");
    return L011SoulLifecycleCoordinator.inCharacterWriteTxn(
        db,
        owner,
        true,
        connection -> {
          SoulMeta meta = loadIdentifiedSoul(connection, owner, oid);
          int nextLevel = meta.level() + deltaLevels;
          require(nextLevel <= MAX_SOUL_LEVEL, "soul level exceeds max " + MAX_SOUL_LEVEL);
          int updated = exec(connection,
              "UPDATE p9_souls SET lvl=? WHERE owner=? AND oid=? AND identified=1",
              nextLevel, owner, oid);
          require(updated == 1, "enhance soul update failed");
          bumpStatusRevision(connection, owner);
          return nextLevel;
        });
  }

  public static void upsertSoulOption(
      Database db, long owner, long oid, int optionIndex,
      String statKey, double statValue, boolean active) throws SQLException {
    require(db != null && owner > 0 && oid > 0, "invalid owner or oid");
    require(optionIndex >= 0 && optionIndex < 16, "optionIndex out of range");
    require(statKey != null && !statKey.isBlank(), "statKey must not be blank");
    require(Double.isFinite(statValue), "statValue must be finite");
    L011SoulLifecycleCoordinator.inCharacterWriteTxn(
        db,
        owner,
        true,
        connection -> {
          loadIdentifiedSoul(connection, owner, oid);
          exec(connection,
              "INSERT INTO l011_soul_options(owner,oid,option_index,stat_key,stat_value,active)"
                  + " VALUES(?,?,?,?,?,?)"
                  + " ON CONFLICT(owner,oid,option_index) DO UPDATE SET"
                  + " stat_key=excluded.stat_key, stat_value=excluded.stat_value,"
                  + " active=excluded.active",
              owner, oid, optionIndex, statKey, statValue, active ? 1 : 0);
          bumpStatusRevision(connection, owner);
          return null;
        });
  }

  static int equipSoulAutoSlotInTxn(
      Connection connection, long owner, long oid, int unlockedEquipSlots) throws SQLException {
    require(owner > 0 && oid > 0, "invalid owner or oid");
    int slotLimit = Math.max(1, Math.min(MAX_EQUIP_SLOTS, unlockedEquipSlots));
    int page = activePage(connection, owner);
    SoulMeta meta = loadIdentifiedSoul(connection, owner, oid);
    int freeSlot = findFirstFreeEquipSlot(connection, owner, page, slotLimit);
    require(freeSlot >= 0, "no free equip slot on active page " + page);
    verifyUniquenessGuards(connection, owner, page, freeSlot, oid, meta.seriesKey());
    int inserted = exec(connection,
        "INSERT INTO l011_soul_equip_slot(owner,page_index,equip_slot,oid,series_key)"
            + " VALUES(?,?,?,?,?)",
        owner, page, freeSlot, oid, meta.seriesKey());
    require(inserted == 1, "failed inserting soul equip slot");
    syncEquippedAndBumpRevision(connection, owner);
    return freeSlot;
  }

  static boolean unequipSoulWithLegacyFallbackInTxn(Connection connection, long owner, long oid)
      throws SQLException {
    require(owner > 0 && oid > 0, "invalid owner or oid");
    if (L011SoulBonusCache.tableExists(connection, "l011_soul_equip_slot")) {
      int removed = exec(connection,
          "DELETE FROM l011_soul_equip_slot WHERE owner=? AND oid=?", owner, oid);
      if (removed > 0) {
        syncEquippedAndBumpRevision(connection, owner);
        return true;
      }
    }
    int updated = exec(connection,
        "UPDATE p9_souls SET equipped=0 WHERE owner=? AND oid=? AND identified=1 AND equipped=1",
        owner, oid);
    if (updated == 1) {
      bumpStatusRevision(connection, owner);
      return true;
    }
    return false;
  }

  static void bumpStatusRevisionInTxn(Connection connection, long owner) throws SQLException {
    bumpStatusRevision(connection, owner);
  }

  public static int activePage(Database db, long owner) throws SQLException {
    require(db != null && owner > 0, "invalid db or owner");
    try (Connection connection = db.open()) {
      return activePage(connection, owner);
    }
  }

  static int activePage(Connection connection, long owner) throws SQLException {
    if (!L011SoulBonusCache.tableExists(connection, "l011_soul_active_page")) {
      return 0;
    }
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT active_page FROM l011_soul_active_page WHERE owner=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  public static List<EquippedSlot> listEquippedSlots(Database db, long owner, int pageIndex)
      throws SQLException {
    require(db != null && owner > 0 && pageIndex >= 0, "invalid query parameters");
    try (Connection connection = db.open()) {
      if (!L011SoulBonusCache.tableExists(connection, "l011_soul_equip_slot")
          || !L011SoulBonusCache.tableExists(connection, "p9_souls")) {
        return List.of();
      }
      List<EquippedSlot> out = new ArrayList<>();
      String sql =
          "SELECT sl.page_index, sl.equip_slot, sl.oid, sl.series_key, s.kind, s.lvl"
              + " FROM l011_soul_equip_slot sl"
              + " JOIN p9_souls s ON s.owner = sl.owner AND s.oid = sl.oid"
              + " WHERE sl.owner = ? AND sl.page_index = ? ORDER BY sl.equip_slot ASC";
      try (PreparedStatement ps = connection.prepareStatement(sql)) {
        ps.setLong(1, owner);
        ps.setInt(2, pageIndex);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            out.add(new EquippedSlot(
                rs.getInt(1), rs.getInt(2), rs.getLong(3),
                rs.getString(4), rs.getString(5), rs.getInt(6)));
          }
        }
      }
      return Collections.unmodifiableList(out);
    }
  }

  private static void validatePageAndSlot(
      long owner, int pageIndex, int equipSlot, int unlockedPages, int unlockedEquipSlots) {
    require(owner > 0, "owner must be positive");
    require(unlockedPages >= 1 && unlockedPages <= MAX_PAGES, "unlockedPages out of range");
    require(
        unlockedEquipSlots >= 1 && unlockedEquipSlots <= MAX_EQUIP_SLOTS,
        "unlockedEquipSlots out of range");
    require(pageIndex >= 0 && pageIndex < unlockedPages, "pageIndex out of unlocked bounds");
    require(equipSlot >= 0 && equipSlot < unlockedEquipSlots, "equipSlot out of unlocked bounds");
  }

  private static SoulMeta loadIdentifiedSoul(Connection connection, long owner, long oid)
      throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT kind, identified, lvl FROM p9_souls WHERE owner=? AND oid=?")) {
      ps.setLong(1, owner);
      ps.setLong(2, oid);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "soul not found for owner=" + owner + " oid=" + oid);
        String kind = rs.getString(1);
        require(rs.getInt(2) == 1, "unidentified soul cannot be equipped or enhanced");
        return new SoulMeta(kind, rs.getInt(3), resolveSeriesKey(connection, kind));
      }
    }
  }

  private static int findFirstFreeEquipSlot(
      Connection connection, long owner, int pageIndex, int unlockedEquipSlots)
      throws SQLException {
    Set<Integer> used = new HashSet<>();
    String sql = "SELECT equip_slot FROM l011_soul_equip_slot WHERE owner=? AND page_index=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, pageIndex);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          used.add(rs.getInt(1));
        }
      }
    }
    for (int slot = 0; slot < unlockedEquipSlots; slot++) {
      if (!used.contains(slot)) {
        return slot;
      }
    }
    return -1;
  }

  private static void verifyUniquenessGuards(
      Connection connection, long owner, int pageIndex, int equipSlot, long oid, String seriesKey)
      throws SQLException {
    long duplicateOid = count(connection,
        "SELECT count(*) FROM l011_soul_equip_slot WHERE owner=? AND page_index=? AND oid=?",
        owner, pageIndex, oid);
    require(duplicateOid == 0, "duplicate oid on same equip page rejected: " + oid);
    long duplicateSeries = count(connection,
        "SELECT count(*) FROM l011_soul_equip_slot"
            + " WHERE owner=? AND page_index=? AND series_key=? AND equip_slot<>?",
        owner, pageIndex, seriesKey, equipSlot);
    require(duplicateSeries == 0, "duplicate series_key on same equip page rejected: " + seriesKey);
  }

  static String resolveSeriesKey(Connection connection, String kind) throws SQLException {
    require(kind != null && !kind.isBlank(), "soul kind must not be blank");
    if (L011SoulBonusCache.tableExists(connection, "SoulInfo")) {
      Set<String> cols = readColumns(connection, "SoulInfo");
      String seriesCol = pickColumn(cols, "SeriesKey", "Category", "SoulCategory");
      if (seriesCol != null) {
        String value = queryText(
            connection, "SELECT " + seriesCol + " FROM SoulInfo WHERE Id=? LIMIT 1", kind);
        if (value != null && !value.isBlank()) {
          return value.trim();
        }
      }
    }
    return kind.trim();
  }

  private static void syncEquippedAndBumpRevision(Connection connection, long owner)
      throws SQLException {
    int page = activePage(connection, owner);
    exec(connection,
        "UPDATE p9_souls SET equipped = CASE WHEN oid IN ("
            + "SELECT oid FROM l011_soul_equip_slot WHERE owner=? AND page_index=?"
            + ") THEN 1 ELSE 0 END WHERE owner=?",
        owner, page, owner);
    bumpStatusRevision(connection, owner);
  }

  private static void bumpStatusRevision(Connection connection, long owner) throws SQLException {
    if (!L011SoulBonusCache.tableExists(connection, "p3_status_revision")
        || !L011SoulBonusCache.tableExists(connection, "game_character")) {
      return;
    }
    exec(connection,
        "INSERT INTO p3_status_revision(character_id,revision)"
            + " SELECT ?,1 WHERE EXISTS(SELECT 1 FROM game_character WHERE id=?)"
            + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1",
        owner, owner);
  }

  static Set<String> readColumns(Connection connection, String table) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement st = connection.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        cols.add(rs.getString(2));
      }
    }
    return cols;
  }

  static String pickColumn(Set<String> cols, String... candidates) {
    for (String candidate : candidates) {
      for (String actual : cols) {
        if (actual.equalsIgnoreCase(candidate)) {
          return actual;
        }
      }
    }
    return null;
  }

  static String queryText(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static long count(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
