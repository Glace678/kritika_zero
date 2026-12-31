/* 【模块职责】回归验证 L062_BankSnapshotContractGuard 非同步跳过快照、未绑定异常分级与绑定态入参校验契约。
 * 【上游入口与下游输出】独立运行于临时 SQLite 数据库，覆盖未绑定态、绑定态、非法入参边界及 BankSync 异常分流语义。
 * 【线程模型与不变量】每次运行使用独立临时库并在 finally 中清理；先测未绑定态再绑定 InventoryItemBusiness，确保无跨用例状态污染。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L062_BankSnapshotContractGuard 或 InventoryItemBusiness 契约后编译并运行本测试。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L062_BankSnapshotContractGuard;

public final class L062_BankSnapshotContractTest {
  private static int assertions;

  private L062_BankSnapshotContractTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l062-bank-snapshot-contract-");
    Path dbPath = tempDir.resolve("l062_bank_snapshot.db");
    try (Database db = new Database(dbPath.toString())) {
      seedSchemaAndFixtures(db);

      // 1. Unbound InventoryItemBusiness phase: verify non-sync skip and exception classification.
      testNonSyncSkipsWithoutBoundBusiness(db);
      testRequireBoundBusinessThrowsIllegalState();
      testRequireValidSnapshotInputRejectsInvalidArgs(db);

      // 2. Bound InventoryItemBusiness phase: verify sync pass-through and input validation.
      InventoryItemBusiness.bind(db, new EquipmentDao(db));
      testBoundSyncBuildsSnapshotAndValidatesInputs(db);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tempDir);
    }
    System.out.println("L062_BANK_SNAPSHOT_CONTRACT_PASS assertions=" + assertions);
  }

  private static void seedSchemaAndFixtures(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createTestTables(st);
      insertTestFixtures(st);
    }
  }

  private static void createTestTables(Statement st) throws Exception {
    st.execute(
        "CREATE TABLE ItemInfo ("
            + "row_id INTEGER PRIMARY KEY,"
            + "Id TEXT NOT NULL,"
            + "Grade TEXT NOT NULL DEFAULT 'COMMON',"
            + "ItemLevel INTEGER NOT NULL DEFAULT 1,"
            + "EquipInfo_EquipPart TEXT NOT NULL DEFAULT 'NONE',"
            + "EquipInfo_MaxDurability TEXT NOT NULL DEFAULT '0',"
            + "src_file TEXT NOT NULL DEFAULT '',"
            + "EquipInfo_Status_key TEXT NOT NULL DEFAULT '',"
            + "EquipInfo_Status_value TEXT NOT NULL DEFAULT '')");
    st.execute(
        "CREATE TABLE item_detail ("
            + "equip_id INTEGER PRIMARY KEY,"
            + "attack_power REAL NOT NULL DEFAULT 0.0)");
    st.execute(
        "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY,"
            + "character_id INTEGER NOT NULL,"
            + "item_id TEXT NOT NULL,"
            + "tab INTEGER NOT NULL,"
            + "equipped INTEGER NOT NULL DEFAULT 0,"
            + "grade TEXT NOT NULL DEFAULT 'COMMON',"
            + "durability REAL NOT NULL DEFAULT 0.0,"
            + "enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "expire_time TEXT DEFAULT '')");
    st.execute(
        "CREATE TABLE equipment_instance_status ("
            + "instance_id INTEGER NOT NULL,"
            + "kind TEXT NOT NULL,"
            + "status_key TEXT NOT NULL,"
            + "value REAL NOT NULL)");
    st.execute(
        "CREATE TABLE character_item_enchants ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,"
            + "inventory_id INTEGER NOT NULL,"
            + "slot_index INTEGER NOT NULL,"
            + "enchant_id TEXT NOT NULL,"
            + "scroll_item_id TEXT NOT NULL,"
            + "grade TEXT NOT NULL DEFAULT '',"
            + "stat_key TEXT NOT NULL DEFAULT '',"
            + "increase_type TEXT NOT NULL DEFAULT 'PLUS',"
            + "stat_value REAL NOT NULL DEFAULT 0.0,"
            + "relative_rate REAL NOT NULL DEFAULT 0.0,"
            + "market_product_id INTEGER NOT NULL DEFAULT 0,"
            + "applied_at INTEGER NOT NULL)");
  }

  private static void insertTestFixtures(Statement st) throws Exception {
    st.execute(
        "INSERT INTO ItemInfo(row_id,Id,Grade,EquipInfo_EquipPart,EquipInfo_MaxDurability) "
            + "VALUES(2001,'Potion_HP_Small','COMMON','NONE','0')");
    st.execute(
        "INSERT INTO character_inventory("
            + "id,character_id,item_id,tab,grade,durability,enhance_level,expire_time) "
            + "VALUES(101,71,'Potion_HP_Small',3,'COMMON',0.0,0,'')");
  }

  private static void testNonSyncSkipsWithoutBoundBusiness(Database db) throws Exception {
    FeatureDb.InvRow validRow = sampleRow(101L, "Potion_HP_Small", 5);
    assertNull(
        L062_BankSnapshotContractGuard.buildOptionalBagDefinition(false, null, validRow),
        "buildBagDefinition=false with null connection must return null without binding");
    assertNull(
        L062_BankSnapshotContractGuard.buildOptionalBagDefinition(false, null, null),
        "buildBagDefinition=false with null row must return null");

    try (Connection conn = db.open()) {
      assertNull(
          L062_BankSnapshotContractGuard.buildOptionalBagDefinition(false, conn, validRow),
          "buildBagDefinition=false inside active connection must return null without binding");
      assertNull(
          L062_BankSnapshotContractGuard.buildOptionalBagDefinition(true, conn, null),
          "buildBagDefinition=true with null bagAfter (full stack deposit) must return null");
    }
  }

  private static void testRequireBoundBusinessThrowsIllegalState() {
    IllegalStateException failure =
        expectThrows(
            IllegalStateException.class,
            () -> L062_BankSnapshotContractGuard.requireBoundBusiness(null),
            "null boundInstance must throw IllegalStateException, not IllegalArgumentException");
    assertEquals(
        L062_BankSnapshotContractGuard.UNBOUND_PROVIDER_MESSAGE,
        failure.getMessage(),
        "unbound provider exception message must match InventoryItemBusiness contract");

    Object sentinel = new Object();
    Object returned = L062_BankSnapshotContractGuard.requireBoundBusiness(sentinel);
    assertTrue(returned == sentinel, "non-null boundInstance must be returned as-is");
  }

  private static void testRequireValidSnapshotInputRejectsInvalidArgs(Database db) throws Exception {
    FeatureDb.InvRow validRow = sampleRow(101L, "Potion_HP_Small", 3);
    expectInvalidInput(
        () -> L062_BankSnapshotContractGuard.requireValidSnapshotInput(null, validRow, 3),
        "null connection");
    try (Connection conn = db.open()) {
      expectInvalidInput(
          () -> L062_BankSnapshotContractGuard.requireValidSnapshotInput(conn, null, 3),
          "null invRow");
      expectInvalidInput(
          () -> L062_BankSnapshotContractGuard.requireValidSnapshotInput(conn, validRow, -1),
          "negative count");
      expectInvalidInput(
          () ->
              L062_BankSnapshotContractGuard.requireValidSnapshotInput(
                  conn, sampleRow(0L, "Potion_HP_Small", 1), 1),
          "non-positive invRow id");
      expectInvalidInput(
          () ->
              L062_BankSnapshotContractGuard.requireValidSnapshotInput(
                  conn, sampleRow(101L, "   ", 1), 1),
          "blank itemId");
      L062_BankSnapshotContractGuard.requireValidSnapshotInput(conn, validRow, 0);
      assertions++;
    }
  }

  private static void testBoundSyncBuildsSnapshotAndValidatesInputs(Database db) throws Exception {
    FeatureDb.InvRow validRow = sampleRow(101L, "Potion_HP_Small", 5);
    try (Connection conn = db.open()) {
      byte[] encoded =
          L062_BankSnapshotContractGuard.buildOptionalBagDefinition(true, conn, validRow);
      assertTrue(
          encoded != null && encoded.length > 0,
          "bound buildBagDefinition=true with valid row must produce non-empty protocol snapshot");

      assertNull(
          L062_BankSnapshotContractGuard.buildOptionalBagDefinition(false, conn, validRow),
          "bound buildBagDefinition=false must still return null");
      assertNull(
          L062_BankSnapshotContractGuard.buildOptionalBagDefinition(true, conn, null),
          "bound buildBagDefinition=true with null bagAfter must return null");

      expectInvalidInput(
          () -> L062_BankSnapshotContractGuard.buildOptionalBagDefinition(true, null, validRow),
          "bound buildOptionalBagDefinition with null connection");
      expectInvalidInput(
          () ->
              L062_BankSnapshotContractGuard.buildOptionalBagDefinition(
                  true, conn, sampleRow(101L, "Potion_HP_Small", -2)),
          "bound buildOptionalBagDefinition with negative count");
      expectInvalidInput(
          () ->
              L062_BankSnapshotContractGuard.buildOptionalBagDefinition(
                  true, conn, sampleRow(0L, "Potion_HP_Small", 1)),
          "bound buildOptionalBagDefinition with non-positive row id");
      expectInvalidInput(
          () ->
              L062_BankSnapshotContractGuard.buildOptionalBagDefinition(
                  true, conn, sampleRow(101L, "", 1)),
          "bound buildOptionalBagDefinition with blank itemId");
    }
  }

  private static FeatureDb.InvRow sampleRow(long id, String itemId, int count) {
    return new FeatureDb.InvRow(id, 0, 3, 2001L, itemId, count, false, "");
  }

  private static void expectInvalidInput(Runnable action, String label) {
    IllegalArgumentException failure =
        expectThrows(
            IllegalArgumentException.class,
            action,
            label + " must throw IllegalArgumentException");
    assertEquals(
        L062_BankSnapshotContractGuard.INVALID_SNAPSHOT_INPUT_MESSAGE,
        failure.getMessage(),
        label + " exception message");
  }

  private static <E extends Throwable> E expectThrows(
      Class<E> expectedType, Runnable action, String message) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expectedType.isInstance(thrown)) {
        assertions++;
        return expectedType.cast(thrown);
      }
      throw new AssertionError(
          message + ": expected " + expectedType.getName() + " but got " + thrown, thrown);
    }
    throw new AssertionError(message + ": expected " + expectedType.getName() + " but none thrown");
  }

  private static void assertNull(Object actual, String message) {
    if (actual != null) {
      throw new AssertionError(message + ": expected null but got " + actual);
    }
    assertions++;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (expected == null ? actual != null : !expected.equals(actual)) {
      throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
    }
    assertions++;
  }
}
