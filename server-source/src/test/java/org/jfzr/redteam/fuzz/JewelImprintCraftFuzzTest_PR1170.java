// 【模块职责】固化 L065 Probe 1 实弹复现靶场与 L065_ImprintingEquipGuard 守卫胶囊单元测试。
// 【上游入口与下游输出】独立运行于临时 SQLite 测试库，覆盖 EquipmentDao.snapshot() 归一化与 Phase8GameplayRouter 印记操作。
// 【线程模型与不变量】单线程隔离库执行；不修改任何存量业务源码与真实存档，验证“无守卫必现双用锁槽、接入守卫 100% 拦截”。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py，再编译运行本类确认全部断言通过。
package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.redteam.guards.L065_ImprintingEquipGuard;
import org.jfzr.util.SlotKey;

public final class JewelImprintCraftFuzzTest_PR1170 {
  private static final long CHAR_A = 101L;
  private static final long CHAR_B = 202L;

  private JewelImprintCraftFuzzTest_PR1170() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l065-imprint-guard-fuzz-");
    try {
      verifyProbe1UnguardedDisassembleExploitAndSlotLock(tempDir.resolve("probe1-disasm.db"));
      verifyProbe1UnguardedComposeExploitAndSlotLock(tempDir.resolve("probe1-compose.db"));
      verifyGuardUnitTestsAndEdgeCases(tempDir.resolve("guard-unit.db"));
      verifyGuardMinimalDbWithoutImprintingTable(tempDir.resolve("guard-minimal.db"));
      verifyGuardedNormalizationPreservesEquippedAndUnequipClosure(
          tempDir.resolve("guarded-e2e.db"));
      System.out.println("PASS: JewelImprintCraftFuzzTest (Probe 1 repro + L065_ImprintingEquipGuard all passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  /**
   * Probe 1 (Unguarded Baseline - 0x1C9A Disassemble):
   * Proves that when EquipmentDao.snapshot() enters clearStaleEquipped() (e.g., triggered by any
   * orphan equipped=1 row or pending equipment normalization), an equipped imprinting row gets
   * flipped to equipped=0, can then be unlawfully disassembled for coins, and permanently locks
   * unequipImprinting() with SQLException.
   */
  private static void verifyProbe1UnguardedDisassembleExploitAndSlotLock(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedImprintingSchema(db);
      insertImprintBagRow(db, 1L, CHAR_A, 0, "Imp_Small_A", 1, 0);
      insertOrphanEquippedRow(db, 900L, CHAR_A, "Stale_Orphan_Weapon");

      int slot = Phase8GameplayRouter.equipImprinting(db, CHAR_A, 0, "Imp_Small_A", 0);
      require(slot == 0, "equip Imprinting into slot 0");
      long boundId = queryBoundInstanceId(db, CHAR_A, 0);
      require(queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId) == 1,
          "equipped must be 1 before snapshot");
      require(queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=" + boundId) == -1,
          "slot_index must be -1 before snapshot");

      // Trigger real production normalizeIfNeeded() -> clearStaleEquipped().
      new EquipmentDao(db, "").snapshot(CHAR_A);

      int equippedAfter =
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId);
      require(equippedAfter == 0,
          "Probe 1 baseline: unguarded clearStaleEquipped must corrupt equipped 1->0");
      require(queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=" + boundId) == -1,
          "Probe 1 baseline: slot_index stays -1 after corruption");

      // Guard capsule MUST already detect and block this corrupted instance before consumption!
      try (Connection conn = db.open()) {
        require(!L065_ImprintingEquipGuard.isConsumableUnequippedInstance(conn, CHAR_A, boundId),
            "Guard must block post-normalization corrupted equipped imprinting");
        expectIllegalArgument(
            () -> L065_ImprintingEquipGuard.requireConsumableUnequippedInstance(
                conn, CHAR_A, boundId),
            "Guard requireConsumableUnequippedInstance must reject bound instance");
      }

      // Without guard wired, 0x1C9A disassemble unlawfully consumes the equipped imprinting!
      int coinsAfter = Phase8GameplayRouter.disassembleImprinting(db, CHAR_A, "Imp_Small_A", 0, 1);
      require(coinsAfter == 1, "Probe 1 baseline: unguarded disassemble farmed 1 coin");
      require(queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE id=" + boundId) == 0,
          "Probe 1 baseline: equipped inventory row was deleted");
      require(queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=" + CHAR_A)
          == 1, "Probe 1 baseline: p8_imprinting_slot still holds dangling binding");

      // Subsequent 0xD823 unequip permanently locks with SQLException.
      expectSqlException(
          () -> Phase8GameplayRouter.unequipImprinting(db, CHAR_A, 0),
          "Imprinting equipped instance was not found");
      System.out.println("PASS Probe 1 unguarded 0x1C9A disassemble double-use & SQLException slot-lock reproduced");
    }
  }

  /**
   * Probe 1 (Unguarded Baseline - 0xDE4F Compose):
   * Proves that after normalization corrupts equipped 1->0, 0xDE4F compose consumes the equipped
   * imprinting alongside 1 unequipped bag copy, minting a grade+1 imprinting while locking the slot.
   */
  private static void verifyProbe1UnguardedComposeExploitAndSlotLock(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedImprintingSchema(db);
      Phase8GameplayRouter.updateImprintingCoins(db, CHAR_A, 100);
      insertImprintBagRow(db, 1L, CHAR_A, 0, "Imp_Small_A", 2, 0);
      insertOrphanEquippedRow(db, 901L, CHAR_A, "Stale_Orphan_Armor");

      Phase8GameplayRouter.equipImprinting(db, CHAR_A, 0, "Imp_Small_A", 0);
      long boundId = queryBoundInstanceId(db, CHAR_A, 0);
      new EquipmentDao(db, "").snapshot(CHAR_A);
      require(queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId) == 0,
          "Probe 1 compose baseline: clearStaleEquipped corrupted equipped=0");

      // Unguarded compose consumes BOTH bag copy and equipped copy (2 -> 1 grade-1).
      Phase8GameplayRouter.composeImprinting(db, CHAR_A, "Imp_Small_A", 1, 1);
      require(
          queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE id=" + boundId) == 0,
          "Probe 1 compose baseline: equipped instance was consumed into grade-1 compose");
      expectSqlException(
          () -> Phase8GameplayRouter.unequipImprinting(db, CHAR_A, 0),
          "Imprinting equipped instance was not found");
      System.out.println("PASS Probe 1 unguarded 0xDE4F compose double-use & SQLException slot-lock reproduced");
    }
  }

  /**
   * Unit tests for L065_ImprintingEquipGuard covering:
   * - Normal unequipped bag item allowed
   * - Equipped / bound / slot_index<0 items rejected
   * - filterClearStaleCandidates excludes bound IDs, retains orphans, handles legacy NULL rows
   * - Cross-character isolation
   * - SQL filter clauses (staleEquippedExclusionSql & unequippedConsumeSqlFilter)
   */
  private static void verifyGuardUnitTestsAndEdgeCases(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedImprintingSchema(db);
      insertImprintBagRow(db, 10L, CHAR_A, 0, "Imp_Small_A", 3, 0);
      insertImprintBagRow(db, 20L, CHAR_A, 1, "Imp_Small_B", 1, 0);
      insertImprintBagRow(db, 30L, CHAR_B, 0, "Imp_Small_A", 1, 0);
      insertOrphanEquippedRow(db, 40L, CHAR_A, "Orphan_Equip_Row");

      Phase8GameplayRouter.equipImprinting(db, CHAR_A, 0, "Imp_Small_A", 0);
      long boundA = queryBoundInstanceId(db, CHAR_A, 0);
      Phase8GameplayRouter.equipImprinting(db, CHAR_B, 0, "Imp_Small_A", 0);
      long boundB = queryBoundInstanceId(db, CHAR_B, 0);

      // Insert legacy NULL instance_id row to verify immunity against SQL NOT IN (NULL) trap.
      execSql(
          db,
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,"
              + "instance_id) VALUES(" + CHAR_A + ",1,'Imp_Legacy',0,NULL)");
      // Insert detached slot_index=-1 unbound row to verify slot_index>=0 check.
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES(50," + CHAR_A + ",0,-1,5001,0,'Imp_Small_A',0,'LOW',"
              + "100.0,1,0,3,0)");

      try (Connection conn = db.open()) {
        require(L065_ImprintingEquipGuard.hasImprintingSlotTable(conn),
            "p8_imprinting_slot table should be detected");
        Set<Long> boundIdsA = L065_ImprintingEquipGuard.findBoundImprintingInstanceIds(conn, CHAR_A);
        require(boundIdsA.equals(Set.of(boundA)),
            "findBoundImprintingInstanceIds must return only CHAR_A non-null bound IDs");
        require(L065_ImprintingEquipGuard.isBoundToImprintingSlot(conn, CHAR_A, boundA),
            "boundA must be detected as bound for CHAR_A");
        require(!L065_ImprintingEquipGuard.isBoundToImprintingSlot(conn, CHAR_A, boundB),
            "boundB must not bleed across character_id boundary");

        // Candidate filter test (Object-typed list compatible with EquipmentInstances.java:75).
        List<Object> rawCandidates = new ArrayList<>();
        rawCandidates.add(boundA);
        rawCandidates.add(40L);
        List<Long> filtered =
            L065_ImprintingEquipGuard.filterClearStaleCandidates(conn, CHAR_A, rawCandidates);
        require(filtered.equals(List.of(40L)),
            "filterClearStaleCandidates must exclude boundA and retain orphan 40");

        // SQL exclusion clause test with legacy NULL row present.
        String staleSql =
            "SELECT id FROM character_inventory WHERE character_id=? AND equipped<>0"
                + L065_ImprintingEquipGuard.staleEquippedExclusionSql(conn)
                + " ORDER BY id ASC";
        List<Long> sqlStaleIds = queryLongList(conn, staleSql, CHAR_A);
        require(sqlStaleIds.equals(List.of(40L)),
            "staleEquippedExclusionSql must exclude boundA and keep orphan 40 despite NULL legacy");

        // Consumable check: normal bag items allowed, equipped/detached/cross-char rejected.
        require(L065_ImprintingEquipGuard.isConsumableUnequippedInstance(conn, CHAR_A, 10L),
            "normal unequipped bag stack 10 must be consumable");
        L065_ImprintingEquipGuard.requireConsumableUnequippedInstance(conn, CHAR_A, 20L);
        require(!L065_ImprintingEquipGuard.isConsumableUnequippedInstance(conn, CHAR_A, boundA),
            "equipped imprinting boundA must not be consumable");
        require(!L065_ImprintingEquipGuard.isConsumableUnequippedInstance(conn, CHAR_A, 50L),
            "slot_index=-1 row 50 must not be consumable");
        require(!L065_ImprintingEquipGuard.isConsumableUnequippedInstance(conn, CHAR_A, boundB),
            "other character instance must not be consumable");

        // SQL consume filter test even if boundA were corrupted to equipped=0.
        String consumeSql =
            "SELECT id FROM character_inventory WHERE character_id=? AND item_id='Imp_Small_A'"
                + " AND tab=3 AND equipped=0 AND stack_count>0"
                + L065_ImprintingEquipGuard.unequippedConsumeSqlFilter(conn)
                + " ORDER BY id ASC";
        List<Long> consumableIds = queryLongList(conn, consumeSql, CHAR_A);
        require(consumableIds.equals(List.of(10L)),
            "unequippedConsumeSqlFilter must select only slot_index>=0 unbound bag row 10");
      }
      System.out.println("PASS L065_ImprintingEquipGuard unit tests & edge cases");
    }
  }

  /** Verifies guard degrades gracefully on minimal DBs without p8_imprinting_slot. */
  private static void verifyGuardMinimalDbWithoutImprintingTable(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER,"
                + " slot_index INTEGER, stack_count INTEGER, equipped INTEGER)");
        st.execute("INSERT INTO character_inventory VALUES(1,101,0,2,0),(2,101,-1,1,0),(3,101,-1,1,1)");
        require(!L065_ImprintingEquipGuard.hasImprintingSlotTable(conn),
            "minimal DB should report no p8_imprinting_slot table");
        require("".equals(L065_ImprintingEquipGuard.staleEquippedExclusionSql(conn)),
            "staleEquippedExclusionSql must be empty without table");
        require(" AND slot_index>=0".equals(L065_ImprintingEquipGuard.unequippedConsumeSqlFilter(conn)),
            "unequippedConsumeSqlFilter must still enforce slot_index>=0 without table");
        require(L065_ImprintingEquipGuard.isConsumableUnequippedInstance(conn, 101L, 1L),
            "bag row 1 must be consumable");
        require(!L065_ImprintingEquipGuard.isConsumableUnequippedInstance(conn, 101L, 2L),
            "slot_index=-1 row 2 must be rejected even without table");
        require(!L065_ImprintingEquipGuard.isConsumableUnequippedInstance(conn, 101L, 3L),
            "equipped=1 row 3 must be rejected even without table");
      }
      System.out.println("PASS L065_ImprintingEquipGuard minimal-DB compatibility");
    }
  }

  /**
   * End-to-End Guarded Lifecycle Closure:
   * Simulates EquipmentInstances.clearStaleEquipped() wired with L065_ImprintingEquipGuard,
   * proving equipped=1 is preserved, orphan equipped=1 is cleared, 0x1C9A & 0xDE4F refuse to
   * consume the equipped imprinting, and 0xD823 unequip succeeds cleanly.
   */
  private static void verifyGuardedNormalizationPreservesEquippedAndUnequipClosure(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedImprintingSchema(db);
      Phase8GameplayRouter.updateImprintingCoins(db, CHAR_A, 100);
      insertImprintBagRow(db, 1L, CHAR_A, 0, "Imp_Small_A", 2, 0);
      insertOrphanEquippedRow(db, 902L, CHAR_A, "Stale_Orphan_Ring");

      Phase8GameplayRouter.equipImprinting(db, CHAR_A, 0, "Imp_Small_A", 0);
      long boundId = queryBoundInstanceId(db, CHAR_A, 0);

      // Simulate wired EquipmentInstances.clearStaleEquipped() using L065_ImprintingEquipGuard.
      runGuardedClearStaleEquipped(db, CHAR_A);

      require(queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId) == 1,
          "Guarded normalization must preserve equipped=1 on bound imprinting");
      require(queryInt(db, "SELECT equipped FROM character_inventory WHERE id=902") == 0,
          "Guarded normalization must still clear true orphan equipped=1 to 0");

      // Bag has 1 unequipped copy; 0xDE4F compose (needs 2) MUST be rejected!
      expectIllegalArgument(
          () -> Phase8GameplayRouter.composeImprinting(db, CHAR_A, "Imp_Small_A", 1, 1),
          "Guarded state: compose must not consume equipped copy as 2nd material");

      // 0x1C9A disassemble of the 1 unequipped bag copy succeeds; 2nd disassemble MUST be rejected!
      int coinsAfterFirst =
          Phase8GameplayRouter.disassembleImprinting(db, CHAR_A, "Imp_Small_A", 0, 1);
      require(coinsAfterFirst == 101, "Disassembling genuine unequipped copy grants 1 coin");
      expectIllegalArgument(
          () -> Phase8GameplayRouter.disassembleImprinting(db, CHAR_A, "Imp_Small_A", 0, 1),
          "Guarded state: sole equipped imprinting must not be disassembled");
      require(queryInt(db, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=" + CHAR_A)
          == 101, "Rejected disassemble must conserve imprinting coins");

      // 0xD823 unequip succeeds cleanly and returns imprinting to bag!
      Phase8GameplayRouter.unequipImprinting(db, CHAR_A, 0);
      require(queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=" + CHAR_A)
          == 0, "Unequip must clear p8_imprinting_slot");
      require(queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId) == 0,
          "Unequip must restore equipped=0");
      require(queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=" + boundId) >= 0,
          "Unequip must return imprinting to a valid bag slot_index>=0");
      System.out.println("PASS Guarded normalization + 0x1C9A/0xDE4F block + 0xD823 unequip closure");
    }
  }

  private static void runGuardedClearStaleEquipped(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open()) {
      List<Long> candidates = new ArrayList<>();
      String sql =
          "SELECT id FROM character_inventory WHERE character_id=? AND equipped<>0 AND id NOT IN"
              + " (SELECT instance_id FROM character_equipment WHERE character_id=? AND"
              + " instance_id IS NOT NULL)";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        ps.setLong(2, characterId);
        try (ResultSet rows = ps.executeQuery()) {
          while (rows.next()) {
            candidates.add(rows.getLong(1));
          }
        }
      }
      List<Long> filtered =
          L065_ImprintingEquipGuard.filterClearStaleCandidates(conn, characterId, candidates);
      for (long id : filtered) {
        try (PreparedStatement upd =
            conn.prepareStatement("UPDATE character_inventory SET equipped=0 WHERE id=?")) {
          upd.setLong(1, id);
          upd.executeUpdate();
        }
      }
    }
  }

  private static void seedImprintingSchema(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, delete_at INTEGER)");
      st.execute("INSERT INTO game_character VALUES(" + CHAR_A + ",NULL),(" + CHAR_B + ",NULL)");
      st.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
      st.execute("INSERT INTO ImprintingInfo VALUES('Imp_Small_A',''),('Imp_Small_B','')");
      st.execute(
          "CREATE TABLE character_equipment("
              + "character_id INTEGER NOT NULL, slot TEXT NOT NULL,"
              + " equip_id INTEGER NOT NULL, instance_id INTEGER,"
              + " PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
              + " grade TEXT NOT NULL DEFAULT 'LOW', durability REAL NOT NULL DEFAULT 100.0,"
              + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
              + " tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static void insertImprintBagRow(
      Database db, long id, long charId, int slotIndex, String itemId, int stackCount, int grade)
      throws SQLException {
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "enhance_level) VALUES("
            + id + "," + charId + "," + SlotKey.of(slotIndex) + "," + slotIndex + ","
            + (1000L + id) + ",0,'" + itemId + "',0,'LOW',100.0," + stackCount + ",0,3,"
            + grade + ")");
  }

  private static void insertOrphanEquippedRow(Database db, long id, long charId, String itemId)
      throws SQLException {
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "enhance_level) VALUES("
            + id + "," + charId + ",0,-1," + (2000L + id) + ",0,'" + itemId
            + "',0,'LOW',100.0,1,1,0,0)");
  }

  private static long queryBoundInstanceId(Database db, long charId, int slotType)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=? AND slot_type=?")) {
      ps.setLong(1, charId);
      ps.setInt(2, slotType);
      try (ResultSet rows = ps.executeQuery()) {
        require(rows.next(), "Expected bound row in p8_imprinting_slot");
        return rows.getLong(1);
      }
    }
  }

  private static List<Long> queryLongList(Connection conn, String sql, long charId)
      throws SQLException {
    List<Long> result = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      try (ResultSet rows = ps.executeQuery()) {
        while (rows.next()) {
          result.add(rows.getLong(1));
        }
      }
    }
    return result;
  }

  private static int queryInt(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rows = st.executeQuery(sql)) {
      require(rows.next(), "Expected row for query: " + sql);
      return rows.getInt(1);
    }
  }

  private static void execSql(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingAction action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void expectSqlException(ThrowingAction action, String expectedSubstring)
      throws Exception {
    try {
      action.run();
    } catch (SQLException expected) {
      require(
          expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          "Unexpected SQLException message: " + expected.getMessage());
      return;
    }
    throw new AssertionError("Expected SQLException containing: " + expectedSubstring);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException ignored) {
          throw new RuntimeException("Failed to delete temp path: " + path, ignored);
        }
      });
    }
  }
}
