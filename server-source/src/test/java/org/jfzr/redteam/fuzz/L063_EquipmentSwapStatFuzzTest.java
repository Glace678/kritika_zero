/* 【模块职责】红队实弹回归验证 L063 未鉴定装备穿戴拦截与快照防御性过滤胶囊。
 * 【上游入口与下游输出】直接驱动 L063_EquipmentIdentificationGuard 与独立临时 SQLite 数据库夹具。
 * 【线程模型与不变量】覆盖 UnidLegendSword(+5000.0) 未鉴定硬拒、鉴定后放行、无需鉴定放行、缺列兼容与随机 Fuzz 矩阵。
 * 【修改后的验证入口】以 java -ea org.jfzr.redteam.fuzz.L063_EquipmentSwapStatFuzzTest 运行。
 */
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L063_EquipmentIdentificationGuard;

public final class L063_EquipmentSwapStatFuzzTest {
  private static final String MARKER = L063_EquipmentIdentificationGuard.IDENTIFIED_MARKER;
  private static final String EXPECTED_MSG =
      L063_EquipmentIdentificationGuard.UNIDENTIFIED_ERROR_MESSAGE;

  private L063_EquipmentSwapStatFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l063-equip-id-fuzz-");
    try {
      verifyPurePredicateMatrix();
      verifyFullSchemaGuard(tempDir.resolve("full.db"));
      verifyMinimalSchemaCompatibility(tempDir.resolve("minimal_no_flag.db"), false);
      verifyMinimalSchemaCompatibility(tempDir.resolve("minimal_no_option.db"), true);
      verifyDeterministicFuzzMatrix(tempDir.resolve("fuzz.db"));
      System.out.println("PASS L063_EquipmentSwapStatFuzzTest");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyPurePredicateMatrix() {
    require(!L063_EquipmentIdentificationGuard.isIdentified("False", ""), "False+empty must reject");
    require(!L063_EquipmentIdentificationGuard.isIdentified("false", null), "false+null must reject");
    require(!L063_EquipmentIdentificationGuard.isIdentified(" FALSE ", "   "), "FALSE+blank must reject");
    require(!L063_EquipmentIdentificationGuard.isIdentified("False", "p3:SDB-identif"), "prefix spoof must reject");
    require(!L063_EquipmentIdentificationGuard.isIdentified("False", "other"), "unrelated option must reject");
    require(L063_EquipmentIdentificationGuard.isIdentified("False", MARKER), "False+marker must pass");
    require(L063_EquipmentIdentificationGuard.isIdentified("false", "tag|" + MARKER), "False+compound marker must pass");
    require(L063_EquipmentIdentificationGuard.isIdentified("True", ""), "True+empty must pass");
    require(L063_EquipmentIdentificationGuard.isIdentified("true", null), "true+null must pass");
    require(L063_EquipmentIdentificationGuard.isIdentified("", ""), "blank flag must pass");
    require(L063_EquipmentIdentificationGuard.isIdentified(null, null), "null flag must pass");
  }

  private static void verifyFullSchemaGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      seedFullSchema(conn);
      verifyUnidentifiedLegendSwordBlocked(conn);
      verifyIdentifiedAndExemptAllowed(conn);
      verifyMissingOrForeignInventoryRejected(conn);
    }
  }

  private static void seedFullSchema(Connection conn) throws Exception {
    exec(conn,
        "CREATE TABLE ItemInfo("
            + "row_id INTEGER PRIMARY KEY,"
            + "Id TEXT NOT NULL,"
            + "EquipInfo_EquipPart TEXT,"
            + "EquipInfo_Identified TEXT,"
            + "attack_power REAL DEFAULT 0.0)",
        "CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY,"
            + "character_id INTEGER NOT NULL,"
            + "item_row_id INTEGER NOT NULL,"
            + "item_id TEXT NOT NULL,"
            + "equipped INTEGER NOT NULL DEFAULT 0,"
            + "option_choice TEXT)",
        "INSERT INTO ItemInfo VALUES(101,'UnidLegendSword','MAIN_WEAPON','False',5000.0)",
        "INSERT INTO ItemInfo VALUES(102,'IdedLegendSword','MAIN_WEAPON','True',1200.0)",
        "INSERT INTO ItemInfo VALUES(103,'StarterBlade','MAIN_WEAPON','',150.0)",
        "INSERT INTO ItemInfo VALUES(104,'NullFlagBlade','MAIN_WEAPON',NULL,150.0)",
        "INSERT INTO character_inventory VALUES(1001,1,101,'UnidLegendSword',0,'')",
        "INSERT INTO character_inventory VALUES(1002,1,101,'UnidLegendSword',0,NULL)",
        "INSERT INTO character_inventory VALUES(1003,1,102,'IdedLegendSword',0,'')",
        "INSERT INTO character_inventory VALUES(1004,1,103,'StarterBlade',0,'')",
        "INSERT INTO character_inventory VALUES(1005,1,104,'NullFlagBlade',0,NULL)");
  }

  private static void verifyUnidentifiedLegendSwordBlocked(Connection conn) throws Exception {
    assertEquipRejected(conn, 1L, 1001L, "UnidLegendSword empty option_choice");
    assertEquipRejected(conn, 1L, 1002L, "UnidLegendSword NULL option_choice");
    require(
        !L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1001L),
        "snapshot must filter unidentified UnidLegendSword (empty option_choice)");
    require(
        !L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1002L),
        "snapshot must filter unidentified UnidLegendSword (NULL option_choice)");
  }

  private static void verifyIdentifiedAndExemptAllowed(Connection conn) throws Exception {
    exec(conn, "UPDATE character_inventory SET option_choice='" + MARKER + "' WHERE id=1001");
    L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 1L, 1001L);
    require(
        L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1001L),
        "identified UnidLegendSword must pass snapshot filter");

    L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 1L, 1003L);
    require(
        L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1003L),
        "EquipInfo_Identified=True must pass snapshot filter");

    L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 1L, 1004L);
    L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 1L, 1005L);
    require(
        L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1004L),
        "blank EquipInfo_Identified must pass snapshot filter");
    require(
        L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 1005L),
        "NULL EquipInfo_Identified must pass snapshot filter");
  }

  private static void verifyMissingOrForeignInventoryRejected(Connection conn) throws Exception {
    assertEquipRejected(conn, 2L, 1001L, "foreign character_id must fail closed");
    assertEquipRejected(conn, 1L, 9999L, "non-existent inventory_id must fail closed");
    require(
        !L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 9999L),
        "non-existent snapshot inventory_id must fail closed");
  }

  private static void verifyMinimalSchemaCompatibility(Path dbPath, boolean includeFlagColumn)
      throws Exception {
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      String itemTable = includeFlagColumn
          ? "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipInfo_Identified TEXT)"
          : "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT)";
      String invTable = includeFlagColumn
          ? "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,item_id TEXT)"
          : "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,item_id TEXT,option_choice TEXT)";
      exec(conn, itemTable, invTable);
      if (includeFlagColumn) {
        exec(conn,
            "INSERT INTO ItemInfo VALUES(1,'LegacySword','False')",
            "INSERT INTO character_inventory VALUES(10,1,1,'LegacySword')");
      } else {
        exec(conn,
            "INSERT INTO ItemInfo VALUES(1,'LegacySword')",
            "INSERT INTO character_inventory VALUES(10,1,1,'LegacySword','')");
      }
      L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 1L, 10L);
      require(
          L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, 10L),
          "minimal test schema missing identification columns must default-allow");
    }
  }

  private static void verifyDeterministicFuzzMatrix(Path dbPath) throws Exception {
    String[] flags = {"False", "false", "FALSE", " fAlSe ", "True", "true", "", null};
    String[] choices = {"", null, "   ", "p3:SDB-identif", "junk", MARKER, "k=1|" + MARKER};
    Random rng = new Random(63063L);
    int totalUnidentified = 0;
    int blockedUnidentified = 0;
    int totalAllowed = 0;

    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      exec(conn,
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,EquipInfo_Identified TEXT)",
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,item_row_id INTEGER,item_id TEXT,option_choice TEXT)");
      for (int i = 1; i <= 200; i++) {
        String flag = flags[rng.nextInt(flags.length)];
        String choice = choices[rng.nextInt(choices.length)];
        insertFuzzRow(conn, i, flag, choice);
        boolean shouldPass = isExpectedPass(flag, choice);
        if (shouldPass) {
          L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, 7L, i);
          require(
              L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, i),
              "fuzz allowed case rejected by snapshot: id=" + i);
          totalAllowed++;
        } else {
          totalUnidentified++;
          assertEquipRejected(conn, 7L, i, "fuzz unidentified case id=" + i);
          require(
              !L063_EquipmentIdentificationGuard.isSnapshotItemIdentified(conn, i),
              "fuzz unidentified case leaked into snapshot: id=" + i);
          blockedUnidentified++;
        }
      }
    }
    require(totalUnidentified > 0 && blockedUnidentified == totalUnidentified,
        "fuzz matrix must block 100% of unidentified items");
    require(totalAllowed > 0, "fuzz matrix must cover allowed cases");
  }

  private static void insertFuzzRow(Connection conn, int id, String flag, String choice)
      throws Exception {
    try (PreparedStatement itemStmt =
            conn.prepareStatement("INSERT INTO ItemInfo VALUES(?,?,?)");
        PreparedStatement invStmt =
            conn.prepareStatement("INSERT INTO character_inventory VALUES(?,?,?,?,?)")) {
      itemStmt.setInt(1, id);
      itemStmt.setString(2, "FuzzWeapon_" + id);
      itemStmt.setString(3, flag);
      itemStmt.executeUpdate();
      invStmt.setInt(1, id);
      invStmt.setLong(2, 7L);
      invStmt.setInt(3, id);
      invStmt.setString(4, "FuzzWeapon_" + id);
      invStmt.setString(5, choice);
      invStmt.executeUpdate();
    }
  }

  private static boolean isExpectedPass(String flag, String choice) {
    if (flag == null || !"false".equalsIgnoreCase(flag.trim())) {
      return true;
    }
    return choice != null && choice.contains(MARKER);
  }

  private static void assertEquipRejected(
      Connection conn, long characterId, long inventoryId, String label) throws Exception {
    try {
      L063_EquipmentIdentificationGuard.requireIdentifiedForEquip(conn, characterId, inventoryId);
    } catch (IllegalArgumentException expected) {
      require(
          EXPECTED_MSG.equals(expected.getMessage()),
          label + " wrong error message: " + expected.getMessage());
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for: " + label);
  }

  private static void exec(Connection conn, String... statements) throws Exception {
    try (Statement stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          throw new IllegalStateException("Failed to delete temp path: " + path, ignored);
        }
      });
    }
  }
}
