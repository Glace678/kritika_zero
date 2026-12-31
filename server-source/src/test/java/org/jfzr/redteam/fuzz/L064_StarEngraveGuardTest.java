/* 【模块职责】隔离 SQLite 靶场回归，验证 L064_StarEngraveGuard 的严格装备资格校验与等值材料删行防线。
 * 【上游入口与下游输出】独立创建临时目录与 SQLite 库驱动 L064_StarEngraveGuard，输出 JSON 断言统计并退出。
 * 【线程模型与不变量】单进程独占临时目录，不触碰生产数据库或现役业务文件；覆盖正例、资格反例、并发合堆防误删与精简表兼容。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 L064_StarEngraveGuard 或 L065_StarEngraveEquipmentGuard 后重跑本测试。
 */

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.redteam.guards.L064_StarEngraveGuard;

/** L064 星刻资格与等值材料删行守卫靶场单测。 */
public final class L064_StarEngraveGuardTest {
  private static final int CHAR_ID = 1001;
  private static final String PAST_EXPIRE = "2000-01-01 00:00:00";
  private static final String FUTURE_EXPIRE = "2099-12-31 23:59:59";

  private static int passedAssertions;

  private L064_StarEngraveGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l064-star-engrave-guard-");
    try {
      verifyEquipmentEligibilityPositiveAndNegative(tempDir.resolve("equipment.db"));
      verifyMaterialDeductionAndConcurrencyGuards(tempDir.resolve("material.db"));
      verifyLegacySchemaWithoutExpireTime(tempDir.resolve("legacy.db"));
      verifyInvalidArgumentsRejected(tempDir.resolve("args.db"));
      System.out.println(
          "{\"suite\":\"L064_StarEngraveGuardTest\",\"status\":\"PASS\",\"assertionsPassed\":"
              + passedAssertions
              + "}");
    } finally {
      cleanupDir(tempDir);
    }
  }

  private static void verifyEquipmentEligibilityPositiveAndNegative(Path dbPath)
      throws SQLException {
    try (Connection conn = openSqlite(dbPath)) {
      createFullSchema(conn);
      seedCatalog(conn);
      seedInventoryRow(conn, 101L, CHAR_ID, "EQ_SWORD_VALID", 0, 0, 1, null);
      seedInventoryRow(conn, 102L, CHAR_ID, "EQ_SWORD_VALID", 0, 1, 1, FUTURE_EXPIRE);
      seedInventoryRow(conn, 201L, CHAR_ID, "AVATAR_COAT_WITH_PART", 4, 1, 1, "");
      seedInventoryRow(conn, 202L, CHAR_ID, "PET_WOLF_WITH_PART", 3, 1, 1, null);
      seedInventoryRow(conn, 203L, CHAR_ID, "ITEM_NO_EQUIP_PART", 0, 0, 1, null);
      seedInventoryRow(conn, 204L, CHAR_ID, "ITEM_WRONG_INV_TAB", 0, 0, 1, null);
      seedInventoryRow(conn, 205L, CHAR_ID, "EQ_SWORD_VALID", 0, 0, 1, PAST_EXPIRE);
      seedInventoryRow(conn, 206L, CHAR_ID, "EQ_SWORD_VALID", 0, 0, 2, null);

      String bagItem = L064_StarEngraveGuard.assertOwnsStrictEquipmentInTx(conn, CHAR_ID, 101L);
      require("EQ_SWORD_VALID".equals(bagItem), "bag equipment (tab=0, equipped=0) must pass");
      String wornItem = L064_StarEngraveGuard.assertOwnsStrictEquipmentInTx(conn, CHAR_ID, 102L);
      require("EQ_SWORD_VALID".equals(wornItem), "worn equipment (tab=0, equipped=1) must pass");

      expectRejection(
          () -> L064_StarEngraveGuard.assertOwnsStrictEquipmentInTx(conn, CHAR_ID, 201L),
          "worn avatar (tab=4, equipped=1) must be rejected");
      expectRejection(
          () -> L064_StarEngraveGuard.assertOwnsStrictEquipmentInTx(conn, CHAR_ID, 202L),
          "worn pet (tab=3, equipped=1) must be rejected");
      expectRejection(
          () -> L064_StarEngraveGuard.assertOwnsStrictEquipmentInTx(conn, CHAR_ID, 203L),
          "catalog item without EquipInfo_EquipPart must be rejected");
      expectRejection(
          () -> L064_StarEngraveGuard.assertOwnsStrictEquipmentInTx(conn, CHAR_ID, 204L),
          "catalog item with non-EQUIPMENT_TAB must be rejected");
      expectRejection(
          () -> L064_StarEngraveGuard.assertOwnsStrictEquipmentInTx(conn, CHAR_ID, 205L),
          "expired equipment row must be rejected");
      expectRejection(
          () -> L064_StarEngraveGuard.assertOwnsStrictEquipmentInTx(conn, CHAR_ID, 206L),
          "stacked equipment row (stack_count=2) must be rejected");
    }
  }

  private static void verifyMaterialDeductionAndConcurrencyGuards(Path dbPath)
      throws SQLException {
    try (Connection conn = openSqlite(dbPath)) {
      createFullSchema(conn);
      seedInventoryRow(conn, 301L, CHAR_ID, "MAT_STAR_STONE", 1, 0, 10, null);
      seedInventoryRow(conn, 302L, CHAR_ID, "MAT_STAR_STONE", 1, 0, 5, FUTURE_EXPIRE);
      seedInventoryRow(conn, 303L, CHAR_ID, "MAT_STAR_STONE", 1, 0, 5, "");
      seedInventoryRow(conn, 304L, CHAR_ID, "MAT_STAR_STONE", 1, 1, 5, null);
      seedInventoryRow(conn, 305L, CHAR_ID, "MAT_STAR_STONE", 1, 0, 5, PAST_EXPIRE);

      String clause = L064_StarEngraveGuard.unexpiredClause(conn);
      require(
          clause.contains("datetime(expire_time) > datetime('now')"),
          "full schema must include unexpired expire_time filter");

      L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 301L, 10, 4);
      require(queryStackCount(conn, 301L) == 6, "partial deduction must reduce 10 -> 6");

      L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 302L, 5, 5);
      require(queryRowCount(conn, 302L) == 0, "exact full deduction must delete row");

      // Simulate concurrent merge: row 303 was read as stack_count=5, then merged to 8 before delete.
      execUpdate(conn, "UPDATE character_inventory SET stack_count = 8 WHERE id = 303");
      expectRejection(
          () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 303L, 5, 5),
          "concurrent stack merge (5 -> 8) must reject exact full delete");
      require(
          queryStackCount(conn, 303L) == 8,
          "rejected concurrent delete must preserve stack_count=8");

      verifyEquippedAndExpiredMaterialRejected(conn);
    }
  }

  private static void verifyEquippedAndExpiredMaterialRejected(Connection conn)
      throws SQLException {
    expectRejection(
        () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 304L, 5, 2),
        "equipped material must reject partial deduction");
    expectRejection(
        () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 304L, 5, 5),
        "equipped material must reject full deletion");
    require(queryStackCount(conn, 304L) == 5, "equipped material row must stay untouched");

    expectRejection(
        () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 305L, 5, 2),
        "expired material must reject partial deduction");
    expectRejection(
        () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 305L, 5, 5),
        "expired material must reject full deletion");
    require(queryStackCount(conn, 305L) == 5, "expired material row must stay untouched");
  }

  private static void verifyLegacySchemaWithoutExpireTime(Path dbPath) throws SQLException {
    try (Connection conn = openSqlite(dbPath)) {
      execUpdate(
          conn,
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY, "
              + "character_id INTEGER NOT NULL, "
              + "item_id TEXT NOT NULL, "
              + "tab INTEGER NOT NULL DEFAULT 0, "
              + "equipped INTEGER NOT NULL DEFAULT 0, "
              + "stack_count INTEGER NOT NULL DEFAULT 1)");
      execUpdate(
          conn,
          "INSERT INTO character_inventory(id, character_id, item_id, tab, equipped, stack_count) "
              + "VALUES (401, 1001, 'MAT_STAR_STONE', 1, 0, 7)");
      execUpdate(
          conn,
          "INSERT INTO character_inventory(id, character_id, item_id, tab, equipped, stack_count) "
              + "VALUES (402, 1001, 'MAT_STAR_STONE', 1, 0, 3)");

      require(
          L064_StarEngraveGuard.unexpiredClause(conn).isEmpty(),
          "legacy schema without expire_time must return empty unexpiredClause");
      L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 401L, 7, 2);
      require(queryStackCount(conn, 401L) == 5, "legacy partial deduction must update 7 -> 5");
      L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 402L, 3, 3);
      require(queryRowCount(conn, 402L) == 0, "legacy exact full deduction must delete row");
    }
  }

  private static void verifyInvalidArgumentsRejected(Path dbPath) throws SQLException {
    try (Connection conn = openSqlite(dbPath)) {
      createFullSchema(conn);
      expectRejection(
          () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(null, CHAR_ID, 1L, 5, 1),
          "null connection must be rejected");
      expectRejection(
          () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, 0, 1L, 5, 1),
          "non-positive characterId must be rejected");
      expectRejection(
          () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 0L, 5, 1),
          "non-positive rowId must be rejected");
      expectRejection(
          () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 1L, 0, 1),
          "non-positive currentStack must be rejected");
      expectRejection(
          () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 1L, 5, 0),
          "non-positive take must be rejected");
      expectRejection(
          () -> L064_StarEngraveGuard.deductMaterialRowExactInTx(conn, CHAR_ID, 1L, 5, 6),
          "take > currentStack must be rejected");
    }
  }

  private static Connection openSqlite(Path dbPath) throws SQLException {
    return DriverManager.getConnection("jdbc:sqlite:" + dbPath.toAbsolutePath());
  }

  private static void createFullSchema(Connection conn) throws SQLException {
    execUpdate(
        conn,
        "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY, "
            + "character_id INTEGER NOT NULL, "
            + "item_id TEXT NOT NULL, "
            + "tab INTEGER NOT NULL DEFAULT 0, "
            + "equipped INTEGER NOT NULL DEFAULT 0, "
            + "stack_count INTEGER NOT NULL DEFAULT 1, "
            + "expire_time TEXT)");
    execUpdate(
        conn,
        "CREATE TABLE ItemInfo ("
            + "Id TEXT PRIMARY KEY, "
            + "InventoryTab TEXT, "
            + "EquipInfo_EquipPart TEXT)");
  }

  private static void seedCatalog(Connection conn) throws SQLException {
    insertCatalogRow(conn, "EQ_SWORD_VALID", "EQUIPMENT_TAB", "MAIN_WEAPON");
    insertCatalogRow(conn, "AVATAR_COAT_WITH_PART", "AVATAR_TAB", "AVATAR_UPPER");
    insertCatalogRow(conn, "PET_WOLF_WITH_PART", "PET_TAB", "PET_SLOT");
    insertCatalogRow(conn, "ITEM_NO_EQUIP_PART", "EQUIPMENT_TAB", "");
    insertCatalogRow(conn, "ITEM_WRONG_INV_TAB", "MATERIAL_TAB", "MAIN_WEAPON");
  }

  private static void insertCatalogRow(
      Connection conn, String id, String inventoryTab, String equipPart) throws SQLException {
    String sql = "INSERT INTO ItemInfo(Id, InventoryTab, EquipInfo_EquipPart) VALUES (?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, id);
      ps.setString(2, inventoryTab);
      ps.setString(3, equipPart);
      ps.executeUpdate();
    }
  }

  private static void seedInventoryRow(
      Connection conn,
      long id,
      int charId,
      String itemId,
      int tab,
      int equipped,
      int stackCount,
      String expireTime)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory"
            + "(id, character_id, item_id, tab, equipped, stack_count, expire_time) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setInt(2, charId);
      ps.setString(3, itemId);
      ps.setInt(4, tab);
      ps.setInt(5, equipped);
      ps.setInt(6, stackCount);
      ps.setString(7, expireTime);
      ps.executeUpdate();
    }
  }

  private static int queryStackCount(Connection conn, long rowId) throws SQLException {
    String sql = "SELECT stack_count FROM character_inventory WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new AssertionError("Expected inventory row to exist: id=" + rowId);
        }
        return rs.getInt(1);
      }
    }
  }

  private static int queryRowCount(Connection conn, long rowId) throws SQLException {
    String sql = "SELECT COUNT(*) FROM character_inventory WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void execUpdate(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.executeUpdate(sql);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    passedAssertions++;
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }

  private static void expectRejection(SqlAction action, String message) throws SQLException {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      passedAssertions++;
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static void cleanupDir(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(L064_StarEngraveGuardTest::deleteQuietly);
    } catch (IOException ignored) {
      // Best-effort temp cleanup.
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException ignored) {
      // Best-effort temp cleanup.
    }
  }
}
