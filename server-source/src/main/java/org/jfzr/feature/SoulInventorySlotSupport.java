// 【模块职责】管理灵魂独立背包容量、槽位分配/移动互换以及装备/分解事务完整性。
// 【上下游】由 Phase9WireSoulInventory 调用；读写 p9_souls、p9_soul_slot 与 p9_goods。
// 【线程模型与不变量】独立容量上限 256，槽位范围 [0,256)，单槽单魂、单魂单槽；全部写操作在单一 WriteTxn 内原子提交或回滚。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止跳过装备态与重复 OID 校验；改写后运行 LoopG07CollectionSoulRegression。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.exec;
import static org.jfzr.feature.Phase9Endgame.one;
import static org.jfzr.feature.Phase9Endgame.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.Database;

public final class SoulInventorySlotSupport {
  public static final int MAX_SOUL_CAPACITY = 256;
  public static final int MAX_SOUL_LEVEL = 15;
  public static final int MAX_BATCH_SIZE = 64;

  private SoulInventorySlotSupport() {}

  static void ensureSlotSchema(Connection connection) throws SQLException {
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_soul_slot("
            + "owner INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL CHECK(slot_index>=0 AND slot_index<"
            + MAX_SOUL_CAPACITY
            + "),"
            + "oid INTEGER NOT NULL,"
            + "PRIMARY KEY(owner,slot_index),"
            + "UNIQUE(owner,oid))");
  }

  static void deleteSlotIfTracked(Connection connection, long owner, long oid) throws SQLException {
    if (CardDeckSupport.tableExists(connection, "p9_soul_slot")) {
      exec(connection, "DELETE FROM p9_soul_slot WHERE owner=? AND oid=?", owner, oid);
    }
  }

  static void syncMissingSlotsInTxn(Connection connection, long owner) throws SQLException {
    ensureSlotSchema(connection);
    List<Long> missing = findUntrackedSoulOids(connection, owner);
    if (missing.isEmpty()) {
      return;
    }
    Set<Integer> used = readUsedSlots(connection, owner);
    int nextSlot = 0;
    for (long oid : missing) {
      while (nextSlot < MAX_SOUL_CAPACITY && used.contains(nextSlot)) {
        nextSlot++;
      }
      require(nextSlot < MAX_SOUL_CAPACITY);
      require(
          exec(
                  connection,
                  "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)",
                  owner,
                  nextSlot,
                  oid)
              == 1);
      used.add(nextSlot);
      nextSlot++;
    }
  }

  static void assignFirstFreeSlotIfTracked(Connection connection, long owner, long oid)
      throws SQLException {
    ensureSlotSchema(connection);
    int slot = findFirstFreeSlot(connection, owner);
    require(slot >= 0 && slot < MAX_SOUL_CAPACITY);
    require(
        exec(
                connection,
                "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)",
                owner,
                slot,
                oid)
            == 1);
  }

  static long storeSoulAtSlot(
      Database db, long owner, String kind, int level, boolean identified, int targetSlot)
      throws SQLException {
    require(owner > 0 && kind != null && !kind.isBlank());
    require(level >= 0 && level <= MAX_SOUL_LEVEL);
    require(targetSlot >= 0 && targetSlot < MAX_SOUL_CAPACITY);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      requireActiveOwner(connection, owner);
      ensureSlotSchema(connection);
      syncMissingSlotsInTxn(connection, owner);
      require(one(connection, "SELECT count(*) FROM SoulInfo WHERE Id=?", kind) > 0);
      require(
          one(connection, "SELECT count(*) FROM p9_souls WHERE owner=?", owner)
              < MAX_SOUL_CAPACITY);
      require(
          one(
                  connection,
                  "SELECT count(*) FROM p9_soul_slot WHERE owner=? AND slot_index=?",
                  owner,
                  targetSlot)
              == 0);
      exec(
          connection,
          "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES(?,?,?,0,?)",
          owner,
          kind,
          identified ? 1 : 0,
          level);
      long oid = one(connection, "SELECT last_insert_rowid()");
      require(
          exec(
                  connection,
                  "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)",
                  owner,
                  targetSlot,
                  oid)
              == 1);
      tx.commit();
      return oid;
    }
  }

  static void moveOrSwapSlot(Database db, long owner, int fromSlot, int toSlot)
      throws SQLException {
    require(owner > 0);
    require(fromSlot >= 0 && fromSlot < MAX_SOUL_CAPACITY);
    require(toSlot >= 0 && toSlot < MAX_SOUL_CAPACITY);
    require(fromSlot != toSlot);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      requireActiveOwner(connection, owner);
      ensureSlotSchema(connection);
      syncMissingSlotsInTxn(connection, owner);
      long sourceOid = readSlotOid(connection, owner, fromSlot);
      require(sourceOid > 0);
      require(
          one(connection, "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=?", owner, sourceOid)
              == 1);
      long targetOid = readSlotOid(connection, owner, toSlot);
      if (targetOid == 0) {
        require(
            exec(
                    connection,
                    "UPDATE p9_soul_slot SET slot_index=? WHERE owner=? AND slot_index=? AND oid=?",
                    toSlot,
                    owner,
                    fromSlot,
                    sourceOid)
                == 1);
      } else {
        require(
            one(
                    connection,
                    "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=?",
                    owner,
                    targetOid)
                == 1);
        require(
            exec(
                    connection,
                    "DELETE FROM p9_soul_slot WHERE owner=? AND slot_index IN (?,?)",
                    owner,
                    fromSlot,
                    toSlot)
                == 2);
        require(
            exec(
                    connection,
                    "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)",
                    owner,
                    toSlot,
                    sourceOid)
                == 1);
        require(
            exec(
                    connection,
                    "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)",
                    owner,
                    fromSlot,
                    targetOid)
                == 1);
      }
      tx.commit();
    }
  }

  static void setEquipped(Database db, long owner, long oid, boolean equip) throws SQLException {
    require(owner > 0 && oid > 0);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      requireActiveOwner(connection, owner);
      if (equip) {
        require(
            one(
                    connection,
                    "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=?"
                        + " AND identified=1 AND equipped=0",
                    owner,
                    oid)
                == 1);
        exec(connection, "UPDATE p9_souls SET equipped=0 WHERE owner=?", owner);
        require(
            exec(
                    connection,
                    "UPDATE p9_souls SET equipped=1 WHERE owner=? AND oid=? AND identified=1",
                    owner,
                    oid)
                == 1);
      } else {
        require(
            exec(
                    connection,
                    "UPDATE p9_souls SET equipped=0 WHERE owner=? AND oid=?"
                        + " AND identified=1 AND equipped=1",
                    owner,
                    oid)
                == 1);
      }
      tx.commit();
    }
  }

  static int disassembleSouls(Database db, long owner, List<Long> oids) throws SQLException {
    require(owner > 0 && oids != null && !oids.isEmpty() && oids.size() <= MAX_BATCH_SIZE);
    Set<Long> unique = new HashSet<>();
    for (Long oid : oids) {
      require(oid != null && oid > 0 && unique.add(oid));
    }
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      requireActiveOwner(connection, owner);
      for (long oid : oids) {
        require(
            exec(
                    connection,
                    "DELETE FROM p9_souls WHERE owner=? AND oid=? AND equipped=0",
                    owner,
                    oid)
                == 1);
        deleteSlotIfTracked(connection, owner, oid);
      }
      if (one(connection, "SELECT count(*) FROM p9_souls WHERE owner=?", owner)
          <= MAX_SOUL_CAPACITY) {
        syncMissingSlotsInTxn(connection, owner);
      }
      creditEssenceInTxn(connection, owner, oids.size());
      tx.commit();
      return oids.size();
    }
  }

  static Map<Integer, Long> listSlots(Database db, long owner) throws SQLException {
    if (owner <= 0) {
      return Map.of();
    }
    try (Connection connection = db.open()) {
      Map<Integer, Long> out = new TreeMap<>();
      Set<Long> trackedOids = new HashSet<>();
      if (CardDeckSupport.tableExists(connection, "p9_soul_slot")) {
        loadTrackedSlots(connection, owner, out, trackedOids);
      }
      if (CardDeckSupport.tableExists(connection, "p9_souls")) {
        projectUntrackedSouls(connection, owner, out, trackedOids);
      }
      return Collections.unmodifiableMap(out);
    }
  }

  private static void loadTrackedSlots(
      Connection connection, long owner, Map<Integer, Long> out, Set<Long> trackedOids)
      throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT slot_index, oid FROM p9_soul_slot WHERE owner=? ORDER BY slot_index")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int slot = rs.getInt(1);
          long oid = rs.getLong(2);
          out.put(slot, oid);
          trackedOids.add(oid);
        }
      }
    }
  }

  private static void projectUntrackedSouls(
      Connection connection, long owner, Map<Integer, Long> out, Set<Long> trackedOids)
      throws SQLException {
    int nextSlot = 0;
    for (long oid : readSoulOids(connection, owner)) {
      if (trackedOids.contains(oid)) {
        continue;
      }
      while (nextSlot < MAX_SOUL_CAPACITY && out.containsKey(nextSlot)) {
        nextSlot++;
      }
      if (nextSlot >= MAX_SOUL_CAPACITY) {
        return;
      }
      out.put(nextSlot, oid);
      nextSlot++;
    }
  }

  private static List<Long> readSoulOids(Connection connection, long owner) throws SQLException {
    List<Long> oids = new ArrayList<>();
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT oid FROM p9_souls WHERE owner=? ORDER BY oid ASC")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          oids.add(rs.getLong(1));
        }
      }
    }
    return oids;
  }

  private static List<Long> findUntrackedSoulOids(Connection connection, long owner)
      throws SQLException {
    List<Long> oids = new ArrayList<>();
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT s.oid FROM p9_souls s LEFT JOIN p9_soul_slot sl"
                + " ON sl.owner=s.owner AND sl.oid=s.oid"
                + " WHERE s.owner=? AND sl.oid IS NULL ORDER BY s.oid ASC")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          oids.add(rs.getLong(1));
        }
      }
    }
    return oids;
  }

  private static Set<Integer> readUsedSlots(Connection connection, long owner) throws SQLException {
    Set<Integer> used = new HashSet<>();
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT slot_index FROM p9_soul_slot WHERE owner=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          used.add(rs.getInt(1));
        }
      }
    }
    return used;
  }

  private static long readSlotOid(Connection connection, long owner, int slot) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT oid FROM p9_soul_slot WHERE owner=? AND slot_index=?")) {
      ps.setLong(1, owner);
      ps.setInt(2, slot);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int findFirstFreeSlot(Connection connection, long owner) throws SQLException {
    Set<Integer> used = readUsedSlots(connection, owner);
    for (int slot = 0; slot < MAX_SOUL_CAPACITY; slot++) {
      if (!used.contains(slot)) {
        return slot;
      }
    }
    return -1;
  }

  private static void requireActiveOwner(Connection connection, long owner) throws SQLException {
    if (owner <= 0L) {
      throw new IllegalArgumentException("Invalid soul owner");
    }
    Boolean hasDeleteAt = inspectCharacterDeleteAtColumn(connection);
    if (hasDeleteAt == null) {
      return;
    }
    String sql =
        hasDeleteAt
            ? "SELECT 1 FROM game_character WHERE id=? AND COALESCE(delete_at,'')='' LIMIT 1"
            : "SELECT 1 FROM game_character WHERE id=? LIMIT 1";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Unknown soul owner");
        }
      }
    }
  }

  private static Boolean inspectCharacterDeleteAtColumn(Connection connection) throws SQLException {
    boolean tableExists = false;
    boolean hasDeleteAt = false;
    try (PreparedStatement ps = connection.prepareStatement("PRAGMA table_info(game_character)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        tableExists = true;
        if ("delete_at".equalsIgnoreCase(rs.getString("name"))) {
          hasDeleteAt = true;
        }
      }
    }
    return tableExists ? hasDeleteAt : null;
  }

  private static void creditEssenceInTxn(Connection connection, long owner, int delta)
      throws SQLException {
    long current = readEssenceCount(connection, owner);
    if (current < 0L || current > (long) Integer.MAX_VALUE - delta) {
      throw new IllegalArgumentException("P9_Essence exceeded int32 limit");
    }
    exec(
        connection,
        "INSERT INTO p9_goods(owner,item,n) VALUES(?,'P9_Essence',?)"
            + " ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
        owner,
        delta);
  }

  private static long readEssenceCount(Connection connection, long owner) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT n FROM p9_goods WHERE owner=? AND item='P9_Essence'")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }
}
