// 【模块职责】提供受动态容量与分页锁保护的灵魂仓库事务化槽位存取、移动交换、装备与分解服务。
// 【上游入口与下游输出】供 L011 路由接线与离线测试调用；读写 p9_souls、p9_soul_slot、p9_goods 与 l011_soul_slot_meta。
// 【线程模型与不变量】建表 DDL 在业务事务外独立提交；所有写操作在单 WriteTxn 内原子提交或回滚，越界/超容返回状态码 1。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽 unlockedCapacity 校验或覆盖非空/锁定槽位；修改后运行 L011SoulCapacityAndSlotTest。
package org.jfzr.expansion.l011;

import static org.jfzr.expansion.l011.L011SoulCapacityPolicy.BASE_SOUL_CAPACITY;
import static org.jfzr.expansion.l011.L011SoulCapacityPolicy.MAX_SOUL_CAPACITY;
import static org.jfzr.expansion.l011.L011SoulCapacityPolicy.STATUS_OK;
import static org.jfzr.expansion.l011.L011SoulCapacityPolicy.STATUS_REJECTED;
import static org.jfzr.expansion.l011.L011SoulCapacityPolicy.exec;
import static org.jfzr.expansion.l011.L011SoulCapacityPolicy.scalarLong;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.Phase9WireSoulInventory;
import org.jfzr.feature.SoulInventorySlotSupport;
import org.jfzr.feature.WriteTxn;

public final class L011SoulSlotStore {
  public static final int MAX_SOUL_LEVEL = SoulInventorySlotSupport.MAX_SOUL_LEVEL;
  public static final int MAX_BATCH_SIZE = SoulInventorySlotSupport.MAX_BATCH_SIZE;

  public record SlotOpResult(
      int statusCode, long oid, int slotIndex, int pageIndex, int unlockedCapacity, String reason) {
    public boolean ok() {
      return statusCode == STATUS_OK;
    }

    static SlotOpResult ok(long oid, int slotIndex, int pageIndex, int unlockedCapacity) {
      return new SlotOpResult(STATUS_OK, oid, slotIndex, pageIndex, unlockedCapacity, "OK");
    }

    static SlotOpResult rejected(int unlockedCapacity, String reason) {
      return new SlotOpResult(STATUS_REJECTED, 0L, -1, -1, unlockedCapacity, reason);
    }
  }

  public record SlotMeta(int slotIndex, int pageIndex, boolean locked) {}

  @FunctionalInterface
  private interface GuardedWrite {
    SlotOpResult execute(Connection conn, int unlockedCapacity) throws SQLException;
  }

  private L011SoulSlotStore() {}

  public static void ensureSchema(Database db) throws SQLException {
    if (db == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_soul_slot("
              + "owner INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL CHECK(slot_index>=0 AND slot_index<"
              + MAX_SOUL_CAPACITY
              + "),oid INTEGER NOT NULL,PRIMARY KEY(owner,slot_index),UNIQUE(owner,oid))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l011_soul_slot_meta("
              + "owner INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "page_index INTEGER NOT NULL DEFAULT 0,locked INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(owner, slot_index))");
      tx.commit();
    }
  }

  public static SlotOpResult storeAtSlot(
      Database db, long owner, String kind, int level, boolean identified, int targetSlot)
      throws SQLException {
    if (!L011SoulCapacityPolicy.isValidSoulInput(db, owner, kind, level, MAX_SOUL_LEVEL)) {
      return SlotOpResult.rejected(BASE_SOUL_CAPACITY, "INVALID_INPUT");
    }
    return runGuardedWrite(
        db, owner, (conn, unlocked) -> storeInTxn(conn, owner, kind, level, identified, targetSlot, unlocked));
  }

  public static SlotOpResult allocateFirstFreeSlot(
      Database db, long owner, String kind, int level, boolean identified) throws SQLException {
    if (!L011SoulCapacityPolicy.isValidSoulInput(db, owner, kind, level, MAX_SOUL_LEVEL)) {
      return SlotOpResult.rejected(BASE_SOUL_CAPACITY, "INVALID_INPUT");
    }
    return runGuardedWrite(
        db,
        owner,
        (conn, unlocked) -> {
          int freeSlot = findFirstFreeUnlockedSlot(conn, owner, unlocked);
          if (freeSlot < 0) {
            return SlotOpResult.rejected(unlocked, "NO_FREE_SLOT");
          }
          return storeInTxn(conn, owner, kind, level, identified, freeSlot, unlocked);
        });
  }

  public static SlotOpResult moveOrSwap(Database db, long owner, int fromSlot, int toSlot)
      throws SQLException {
    if (db == null || owner <= 0 || fromSlot == toSlot) {
      return SlotOpResult.rejected(BASE_SOUL_CAPACITY, "INVALID_INPUT");
    }
    if (fromSlot < 0 || fromSlot >= MAX_SOUL_CAPACITY || toSlot < 0 || toSlot >= MAX_SOUL_CAPACITY) {
      return SlotOpResult.rejected(BASE_SOUL_CAPACITY, "SLOT_OUT_OF_RANGE");
    }
    return runGuardedWrite(
        db, owner, (conn, unlocked) -> executeMoveOrSwapInTxn(conn, owner, fromSlot, toSlot, unlocked));
  }

  public static SlotOpResult disassembleSouls(Database db, long owner, List<Long> oids)
      throws SQLException {
    if (!L011SoulCapacityPolicy.isValidDisassembleBatch(db, owner, oids, MAX_BATCH_SIZE)) {
      return SlotOpResult.rejected(BASE_SOUL_CAPACITY, "INVALID_BATCH");
    }
    return runGuardedWrite(
        db,
        owner,
        (conn, unlocked) -> {
          for (long oid : oids) {
            if (!deleteSingleSoulForDisassemble(conn, owner, oid)) {
              return SlotOpResult.rejected(unlocked, "SOUL_NOT_DISASSEMBLABLE");
            }
          }
          if (TradeModels.tableExists(conn, "p9_goods")) {
            exec(
                conn,
                "INSERT INTO p9_goods(owner,item,n) VALUES(?,'P9_Essence',?)"
                    + " ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
                owner,
                oids.size());
          }
          return SlotOpResult.ok(0L, oids.size(), 0, unlocked);
        });
  }

  public static SlotOpResult setEquipped(Database db, long owner, long oid, boolean equip)
      throws SQLException {
    if (db == null || owner <= 0 || oid <= 0) {
      return SlotOpResult.rejected(BASE_SOUL_CAPACITY, "INVALID_INPUT");
    }
    return runGuardedWrite(
        db,
        owner,
        (conn, unlocked) ->
            updateEquippedInTxn(conn, owner, oid, equip)
                ? SlotOpResult.ok(oid, -1, 0, unlocked)
                : SlotOpResult.rejected(unlocked, "EQUIP_STATE_INVALID"));
  }

  public static SlotOpResult setSlotLocked(Database db, long owner, int slotIndex, boolean locked)
      throws SQLException {
    if (db == null || owner <= 0 || slotIndex < 0 || slotIndex >= MAX_SOUL_CAPACITY) {
      return SlotOpResult.rejected(BASE_SOUL_CAPACITY, "INVALID_INPUT");
    }
    return runGuardedWrite(
        db,
        owner,
        (conn, unlocked) -> {
          if (!L011SoulCapacityPolicy.canWriteToSlot(slotIndex, unlocked)) {
            return SlotOpResult.rejected(unlocked, "SLOT_EXCEEDS_UNLOCKED_CAPACITY");
          }
          long oid = readSlotOid(conn, owner, slotIndex);
          if (oid <= 0L) {
            return SlotOpResult.rejected(unlocked, "EMPTY_SLOT");
          }
          int page = L011SoulCapacityPolicy.pageOfSlot(slotIndex);
          upsertSlotMeta(conn, owner, slotIndex, page, locked ? 1 : 0);
          return SlotOpResult.ok(oid, slotIndex, page, unlocked);
        });
  }

  public static Map<Integer, Long> listSlots(Database db, long owner) throws SQLException {
    if (db == null || owner <= 0) {
      return Map.of();
    }
    return Phase9WireSoulInventory.listSlots(db, owner);
  }

  public static Map<Integer, Long> listSlotsByPage(Database db, long owner, int pageIndex)
      throws SQLException {
    if (db == null || owner <= 0 || pageIndex < 0) {
      return Map.of();
    }
    int unlocked = L011SoulCapacityPolicy.resolveUnlockedCapacity(db, owner);
    if (!L011SoulCapacityPolicy.isPageUnlocked(pageIndex, unlocked)) {
      return Map.of();
    }
    Map<Integer, Long> pageOut = new TreeMap<>();
    for (Map.Entry<Integer, Long> entry : listSlots(db, owner).entrySet()) {
      int slot = entry.getKey();
      if (L011SoulCapacityPolicy.canWriteToSlot(slot, unlocked)
          && L011SoulCapacityPolicy.pageOfSlot(slot) == pageIndex) {
        pageOut.put(slot, entry.getValue());
      }
    }
    return Collections.unmodifiableMap(pageOut);
  }

  public static int countSouls(Database db, long owner) throws SQLException {
    if (db == null || owner <= 0) {
      return 0;
    }
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "p9_souls")) {
        return 0;
      }
      return (int) scalarLong(conn, "SELECT count(*) FROM p9_souls WHERE owner=?", owner);
    }
  }

  public static SlotMeta slotMeta(Database db, long owner, int slotIndex) throws SQLException {
    if (db == null || owner <= 0 || slotIndex < 0 || slotIndex >= MAX_SOUL_CAPACITY) {
      return null;
    }
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "l011_soul_slot_meta")) {
        return null;
      }
      String sql = "SELECT page_index, locked FROM l011_soul_slot_meta WHERE owner=? AND slot_index=?";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, owner);
        ps.setInt(2, slotIndex);
        try (ResultSet rs = ps.executeQuery()) {
          return rs.next() ? new SlotMeta(slotIndex, rs.getInt(1), rs.getInt(2) != 0) : null;
        }
      }
    }
  }

  private static SlotOpResult runGuardedWrite(Database db, long owner, GuardedWrite op)
      throws SQLException {
    ensureSchema(db);
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      int unlocked = L011SoulCapacityPolicy.resolveUnlockedCapacity(conn, owner);
      syncMissingSlotsInTxn(conn, owner, unlocked);
      SlotOpResult result = op.execute(conn, unlocked);
      if (result.ok()) {
        tx.commit();
      }
      return result;
    }
  }

  private static SlotOpResult storeInTxn(
      Connection conn, long owner, String kind, int level, boolean identified, int targetSlot, int unlocked)
      throws SQLException {
    int targetPage = L011SoulCapacityPolicy.pageOfSlot(targetSlot);
    if (!L011SoulCapacityPolicy.canWriteToSlot(targetSlot, unlocked)
        || !L011SoulCapacityPolicy.isPageUnlocked(targetPage, unlocked)) {
      return SlotOpResult.rejected(unlocked, "SLOT_EXCEEDS_UNLOCKED_CAPACITY");
    }
    if (scalarLong(conn, "SELECT count(*) FROM SoulInfo WHERE Id=?", kind) <= 0L) {
      return SlotOpResult.rejected(unlocked, "UNKNOWN_SOUL_KIND");
    }
    int currentCount = (int) scalarLong(conn, "SELECT count(*) FROM p9_souls WHERE owner=?", owner);
    if (!L011SoulCapacityPolicy.canAddSouls(currentCount, 1, unlocked)) {
      return SlotOpResult.rejected(unlocked, "CAPACITY_EXCEEDED");
    }
    if (readSlotOid(conn, owner, targetSlot) > 0L) {
      return SlotOpResult.rejected(unlocked, "TARGET_SLOT_OCCUPIED");
    }
    if (isSlotLocked(conn, owner, targetSlot)) {
      return SlotOpResult.rejected(unlocked, "TARGET_SLOT_LOCKED");
    }
    exec(
        conn,
        "INSERT INTO p9_souls(owner,kind,identified,equipped,lvl) VALUES(?,?,?,0,?)",
        owner,
        kind,
        identified ? 1 : 0,
        level);
    long oid = scalarLong(conn, "SELECT last_insert_rowid()");
    exec(conn, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)", owner, targetSlot, oid);
    upsertSlotMeta(conn, owner, targetSlot, targetPage, 0);
    return SlotOpResult.ok(oid, targetSlot, targetPage, unlocked);
  }

  private static SlotOpResult executeMoveOrSwapInTxn(
      Connection conn, long owner, int fromSlot, int toSlot, int unlocked) throws SQLException {
    int toPage = L011SoulCapacityPolicy.pageOfSlot(toSlot);
    if (!L011SoulCapacityPolicy.canWriteToSlot(toSlot, unlocked)
        || !L011SoulCapacityPolicy.isPageUnlocked(toPage, unlocked)) {
      return SlotOpResult.rejected(unlocked, "TARGET_SLOT_EXCEEDS_UNLOCKED_CAPACITY");
    }
    if (isSlotLocked(conn, owner, fromSlot) || isSlotLocked(conn, owner, toSlot)) {
      return SlotOpResult.rejected(unlocked, "SLOT_LOCKED");
    }
    long sourceOid = readSlotOid(conn, owner, fromSlot);
    if (sourceOid <= 0L
        || scalarLong(conn, "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=?", owner, sourceOid)
            != 1L) {
      return SlotOpResult.rejected(unlocked, "SOURCE_SLOT_EMPTY");
    }
    long targetOid = readSlotOid(conn, owner, toSlot);
    if (targetOid == 0L) {
      return moveToEmptySlot(conn, owner, fromSlot, toSlot, sourceOid, toPage, unlocked);
    }
    return swapOccupiedSlots(conn, owner, fromSlot, toSlot, sourceOid, targetOid, toPage, unlocked);
  }

  private static SlotOpResult moveToEmptySlot(
      Connection conn, long owner, int fromSlot, int toSlot, long sourceOid, int toPage, int unlocked)
      throws SQLException {
    int updated =
        exec(
            conn,
            "UPDATE p9_soul_slot SET slot_index=? WHERE owner=? AND slot_index=? AND oid=?",
            toSlot,
            owner,
            fromSlot,
            sourceOid);
    if (updated != 1) {
      return SlotOpResult.rejected(unlocked, "MOVE_FAILED");
    }
    exec(conn, "DELETE FROM l011_soul_slot_meta WHERE owner=? AND slot_index=?", owner, fromSlot);
    upsertSlotMeta(conn, owner, toSlot, toPage, 0);
    return SlotOpResult.ok(sourceOid, toSlot, toPage, unlocked);
  }

  private static SlotOpResult swapOccupiedSlots(
      Connection conn,
      long owner,
      int fromSlot,
      int toSlot,
      long sourceOid,
      long targetOid,
      int toPage,
      int unlocked)
      throws SQLException {
    int fromPage = L011SoulCapacityPolicy.pageOfSlot(fromSlot);
    if (!L011SoulCapacityPolicy.canWriteToSlot(fromSlot, unlocked)
        || !L011SoulCapacityPolicy.isPageUnlocked(fromPage, unlocked)) {
      return SlotOpResult.rejected(unlocked, "SWAP_SOURCE_EXCEEDS_UNLOCKED_CAPACITY");
    }
    if (scalarLong(conn, "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=?", owner, targetOid)
        != 1L) {
      return SlotOpResult.rejected(unlocked, "TARGET_SOUL_MISSING");
    }
    if (exec(conn, "DELETE FROM p9_soul_slot WHERE owner=? AND slot_index IN (?,?)", owner, fromSlot, toSlot)
        != 2) {
      return SlotOpResult.rejected(unlocked, "SWAP_FAILED");
    }
    exec(conn, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)", owner, toSlot, sourceOid);
    exec(conn, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)", owner, fromSlot, targetOid);
    upsertSlotMeta(conn, owner, toSlot, toPage, 0);
    upsertSlotMeta(conn, owner, fromSlot, fromPage, 0);
    return SlotOpResult.ok(sourceOid, toSlot, toPage, unlocked);
  }

  private static boolean deleteSingleSoulForDisassemble(Connection conn, long owner, long oid)
      throws SQLException {
    int slot =
        (int)
            scalarLong(
                conn,
                "SELECT COALESCE(MIN(slot_index), -1) FROM p9_soul_slot WHERE owner=? AND oid=?",
                owner,
                oid);
    if (slot >= 0 && isSlotLocked(conn, owner, slot)) {
      return false;
    }
    if (exec(conn, "DELETE FROM p9_souls WHERE owner=? AND oid=? AND equipped=0", owner, oid) != 1) {
      return false;
    }
    exec(conn, "DELETE FROM p9_soul_slot WHERE owner=? AND oid=?", owner, oid);
    if (slot >= 0) {
      exec(conn, "DELETE FROM l011_soul_slot_meta WHERE owner=? AND slot_index=?", owner, slot);
    }
    return true;
  }

  private static boolean updateEquippedInTxn(Connection conn, long owner, long oid, boolean equip)
      throws SQLException {
    if (!equip) {
      return exec(
              conn,
              "UPDATE p9_souls SET equipped=0 WHERE owner=? AND oid=? AND identified=1 AND equipped=1",
              owner,
              oid)
          == 1;
    }
    long ready =
        scalarLong(
            conn,
            "SELECT count(*) FROM p9_souls WHERE owner=? AND oid=? AND identified=1 AND equipped=0",
            owner,
            oid);
    if (ready != 1L) {
      return false;
    }
    exec(conn, "UPDATE p9_souls SET equipped=0 WHERE owner=?", owner);
    return exec(conn, "UPDATE p9_souls SET equipped=1 WHERE owner=? AND oid=? AND identified=1", owner, oid)
        == 1;
  }

  private static void syncMissingSlotsInTxn(Connection conn, long owner, int unlockedCapacity)
      throws SQLException {
    List<Long> missing = findUntrackedSoulOids(conn, owner);
    if (missing.isEmpty()) {
      return;
    }
    int limit = L011SoulCapacityPolicy.clampCapacity(unlockedCapacity);
    Set<Integer> used = readUsedSlots(conn, owner);
    int nextSlot = 0;
    for (long oid : missing) {
      while (nextSlot < MAX_SOUL_CAPACITY
          && (used.contains(nextSlot) || isSlotLocked(conn, owner, nextSlot))) {
        nextSlot++;
      }
      if (nextSlot >= MAX_SOUL_CAPACITY) {
        return;
      }
      exec(conn, "INSERT INTO p9_soul_slot(owner,slot_index,oid) VALUES(?,?,?)", owner, nextSlot, oid);
      if (L011SoulCapacityPolicy.canWriteToSlot(nextSlot, limit)) {
        exec(
            conn,
            "INSERT OR IGNORE INTO l011_soul_slot_meta(owner,slot_index,page_index,locked)"
                + " VALUES(?,?,?,0)",
            owner,
            nextSlot,
            L011SoulCapacityPolicy.pageOfSlot(nextSlot));
      }
      used.add(nextSlot);
      nextSlot++;
    }
  }

  private static int findFirstFreeUnlockedSlot(Connection conn, long owner, int unlocked)
      throws SQLException {
    Set<Integer> used = readUsedSlots(conn, owner);
    for (int slot = 0; slot < unlocked; slot++) {
      if (!used.contains(slot) && !isSlotLocked(conn, owner, slot)) {
        return slot;
      }
    }
    return -1;
  }

  private static void upsertSlotMeta(Connection conn, long owner, int slotIndex, int pageIndex, int locked)
      throws SQLException {
    exec(
        conn,
        "INSERT INTO l011_soul_slot_meta(owner,slot_index,page_index,locked) VALUES(?,?,?,?)"
            + " ON CONFLICT(owner,slot_index) DO UPDATE SET"
            + " page_index=excluded.page_index, locked=excluded.locked",
        owner,
        slotIndex,
        pageIndex,
        locked);
  }

  private static boolean isSlotLocked(Connection conn, long owner, int slotIndex) throws SQLException {
    return scalarLong(
            conn,
            "SELECT count(*) FROM l011_soul_slot_meta WHERE owner=? AND slot_index=? AND locked<>0",
            owner,
            slotIndex)
        > 0L;
  }

  private static long readSlotOid(Connection conn, long owner, int slot) throws SQLException {
    return scalarLong(conn, "SELECT oid FROM p9_soul_slot WHERE owner=? AND slot_index=?", owner, slot);
  }

  private static Set<Integer> readUsedSlots(Connection conn, long owner) throws SQLException {
    Set<Integer> used = new HashSet<>();
    try (PreparedStatement ps = conn.prepareStatement("SELECT slot_index FROM p9_soul_slot WHERE owner=?")) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          used.add(rs.getInt(1));
        }
      }
    }
    return used;
  }

  private static List<Long> findUntrackedSoulOids(Connection conn, long owner) throws SQLException {
    List<Long> oids = new ArrayList<>();
    String sql =
        "SELECT s.oid FROM p9_souls s LEFT JOIN p9_soul_slot sl"
            + " ON sl.owner=s.owner AND sl.oid=s.oid"
            + " WHERE s.owner=? AND sl.oid IS NULL ORDER BY s.oid ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          oids.add(rs.getLong(1));
        }
      }
    }
    return oids;
  }
}
