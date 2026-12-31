/* 【模块职责】在 L124 契约矩阵中固化精简 ItemInfo 缺 EquipInfo_MaxDurability 导致的升级诊断断言。
 * 【上游入口与下游输出】独立 main 入口；加载 l124_v02_legacy_inventory_no_tab.sql 到临时 SQLite 库并调用 Database.applySchema() 与 EquipmentMigration.apply()。
 * 【线程模型与不变量】仅操作临时目录中的合成旧库；验证 Pass 1 与 Pass 2 稳定抛出精确缺列诊断，且角色与背包资产 0 丢失。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不修改生产代码；若未来生产侧修复 EquipmentInstances.java，按失败提示切换为全绿 PASS 断言。
 */
package org.jfzr.contract;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;

public final class L124LegacySchemaCompatMatrixTest {
  private static final String FIXTURE_RESOURCE =
      "/contract/legacy_schemas/l124_v02_legacy_inventory_no_tab.sql";
  private static final String EXPECTED_SQL_ERROR = "no such column: i.EquipInfo_MaxDurability";
  private static final long LEGACY_CHARACTER_ID = 101L;
  private static final long LEGACY_EQUIP_ID = 9001L;

  private L124LegacySchemaCompatMatrixTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath()
            : Files.createTempDirectory("l124-legacy-compat-matrix-");
    boolean ownDir = args.length == 0;
    Path fixtureDb = workDir.resolve("l124_v02_legacy_inventory_no_tab.db");
    try {
      verifyV02MissingDurabilityDiagnostic(fixtureDb);
      System.out.println(
          "L124_LEGACY_SCHEMA_COMPAT_MATRIX_OK: l124_v02 pass1-pass2 diagnostic="
              + EXPECTED_SQL_ERROR
              + ", item_detail-synced, assets-zero-loss");
    } finally {
      deleteDbFiles(fixtureDb);
      if (ownDir) {
        Files.deleteIfExists(workDir);
      }
    }
  }

  private static void verifyV02MissingDurabilityDiagnostic(Path fixtureDb) throws Exception {
    String fixtureSql = loadFixtureSql();
    try (Database db = new Database(fixtureDb.toString())) {
      executeSqlScript(db, fixtureSql);
      assertPreMigrationLegacyShape(db);
      assertAssetsIntact(db, "pre-migration");

      db.applySchema();

      assertMissingDurabilityFailure(db, "Pass 1");
      assertPhase1CommittedBeforeSnapshotFailure(db);
      assertAssetsIntact(db, "post-pass-1");

      assertMissingDurabilityFailure(db, "Pass 2");
      assertAssetsIntact(db, "post-pass-2");
    }
  }

  private static void assertPreMigrationLegacyShape(Database db) throws SQLException {
    Set<String> itemInfoCols = tableColumns(db, "ItemInfo");
    require(itemInfoCols.contains("row_id"), "ItemInfo must contain row_id");
    require(itemInfoCols.contains("Id"), "ItemInfo must contain Id");
    require(
        itemInfoCols.contains("EquipInfo_EquipPart"),
        "ItemInfo must contain EquipInfo_EquipPart");
    require(
        !itemInfoCols.contains("EquipInfo_MaxDurability"),
        "l124_v02 ItemInfo fixture must omit EquipInfo_MaxDurability");

    Set<String> invCols = tableColumns(db, "character_inventory");
    require(!invCols.contains("tab"), "l124_v02 character_inventory must omit tab column");
    require(
        !invCols.contains("enhance_level"),
        "l124_v02 character_inventory must omit enhance_level column");

    Set<String> equipCols = tableColumns(db, "character_equipment");
    require(
        !equipCols.contains("instance_id"),
        "l124_v02 character_equipment must omit instance_id column");
  }

  private static void assertMissingDurabilityFailure(Database db, String passLabel) {
    IllegalStateException caught = null;
    try {
      EquipmentMigration.apply(db);
    } catch (IllegalStateException expected) {
      caught = expected;
    }

    if (caught == null) {
      throw new AssertionError(
          passLabel
              + ": EquipmentMigration.apply() unexpectedly succeeded on minimal ItemInfo without"
              + " EquipInfo_MaxDurability. If EquipmentInstances.java has been fixed in production"
              + " to probe EquipInfo_MaxDurability with a fallback, switch"
              + " L124LegacySchemaCompatMatrixTest to full green PASS assertions.");
    }

    String outerMessage = caught.getMessage() == null ? "" : caught.getMessage();
    require(
        outerMessage.contains("Read equipment snapshot failed: " + LEGACY_CHARACTER_ID),
        passLabel
            + ": expected EquipmentDao.snapshot failure for character "
            + LEGACY_CHARACTER_ID
            + ", got: "
            + outerMessage);

    SQLException sqlCause = findSqlCause(caught);
    require(
        sqlCause != null,
        passLabel + ": expected SQLException in cause chain, got: " + caught.getCause());
    String sqlMessage = sqlCause.getMessage() == null ? "" : sqlCause.getMessage();
    require(
        sqlMessage.contains(EXPECTED_SQL_ERROR),
        passLabel
            + ": expected diagnostic '"
            + EXPECTED_SQL_ERROR
            + "', got: "
            + sqlMessage);
  }

  private static void assertPhase1CommittedBeforeSnapshotFailure(Database db) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT item_def_id, equip_part, grade FROM item_detail WHERE equip_id = ?")) {
      ps.setLong(1, LEGACY_EQUIP_ID);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "Phase 1 synchronizeItemDefinitions must populate item_detail");
        require("LEGACY_SWORD_V02".equals(rs.getString(1)), "item_detail.item_def_id mismatch");
        require("MAIN_WEAPON".equals(rs.getString(2)), "item_detail.equip_part mismatch");
        require("RARE".equals(rs.getString(3)), "item_detail.grade mismatch");
      }
    }

    Set<String> equipCols = tableColumns(db, "character_equipment");
    require(
        equipCols.contains("instance_id"),
        "Phase 1 prepareEquipmentSchema must add character_equipment.instance_id");

    Set<String> invCols = tableColumns(db, "character_inventory");
    require(
        invCols.contains("enhance_level"),
        "Phase 1 prepareEquipmentSchema must add character_inventory.enhance_level");
    require(
        !invCols.contains("tab"),
        "Phase 1 prepareEquipmentSchema must not invent character_inventory.tab");
  }

  private static void assertAssetsIntact(Database db, String stage) throws SQLException {
    try (Connection conn = db.open()) {
      assertAccountIntact(conn, stage);
      assertCharacterIntact(conn, stage);
      assertInventoryIntact(conn, stage);
      assertEquipmentRowIntact(conn, stage);
    }
  }

  private static void assertAccountIntact(Connection conn, String stage) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT login, cash_point FROM account WHERE id = 1");
        ResultSet rs = ps.executeQuery()) {
      require(rs.next(), stage + ": legacy account row must exist");
      require("l124_v02_legacy_acc".equals(rs.getString(1)), stage + ": account login changed");
      require(rs.getInt(2) == 1200, stage + ": account cash_point changed");
    }
  }

  private static void assertCharacterIntact(Connection conn, String stage) throws SQLException {
    String sql =
        "SELECT name, class_id, level, exp, gold, dia FROM game_character WHERE id = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, LEGACY_CHARACTER_ID);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), stage + ": legacy character row must exist");
        require("L124V02Hero".equals(rs.getString(1)), stage + ": character name changed");
        require(rs.getInt(2) == 1, stage + ": character class_id changed");
        require(rs.getInt(3) == 35, stage + ": character level changed");
        require(rs.getLong(4) == 98765L, stage + ": character exp changed");
        require(rs.getLong(5) == 54321L, stage + ": character gold changed");
        require(rs.getLong(6) == 88L, stage + ": character dia changed");
      }
    }
  }

  private static void assertInventoryIntact(Connection conn, String stage) throws SQLException {
    Map<String, Integer> stacksByItem = new LinkedHashMap<>();
    String sql =
        "SELECT item_id, stack_count FROM character_inventory WHERE character_id = ? ORDER BY id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, LEGACY_CHARACTER_ID);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          stacksByItem.put(rs.getString(1), rs.getInt(2));
        }
      }
    }
    require(stacksByItem.size() == 2, stage + ": expected 2 inventory rows, got " + stacksByItem);
    require(
        Integer.valueOf(15).equals(stacksByItem.get("LEGACY_POTION_HP")),
        stage + ": LEGACY_POTION_HP stack mismatch");
    require(
        Integer.valueOf(1).equals(stacksByItem.get("LEGACY_RING_01")),
        stage + ": LEGACY_RING_01 stack mismatch");
  }

  private static void assertEquipmentRowIntact(Connection conn, String stage) throws SQLException {
    String sql =
        "SELECT equip_id, source FROM character_equipment WHERE character_id = ? AND slot = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, LEGACY_CHARACTER_ID);
      ps.setString(2, "MAIN_WEAPON");
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), stage + ": MAIN_WEAPON equipment row must exist");
        require(rs.getLong(1) == LEGACY_EQUIP_ID, stage + ": equip_id changed");
        require("legacy_v02".equals(rs.getString(2)), stage + ": equipment source changed");
      }
    }
  }

  private static String loadFixtureSql() throws IOException {
    try (InputStream stream =
        L124LegacySchemaCompatMatrixTest.class.getResourceAsStream(FIXTURE_RESOURCE)) {
      if (stream != null) {
        return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
    List<Path> candidates =
        List.of(
            Path.of("src/test/resources" + FIXTURE_RESOURCE),
            Path.of("server-source/src/test/resources" + FIXTURE_RESOURCE));
    for (Path candidate : candidates) {
      if (Files.isRegularFile(candidate)) {
        return Files.readString(candidate, StandardCharsets.UTF_8);
      }
    }
    throw new IllegalStateException("Cannot locate fixture resource: " + FIXTURE_RESOURCE);
  }

  private static void executeSqlScript(Database db, String script) throws SQLException {
    List<String> statements = splitSimpleSql(script);
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      for (String sql : statements) {
        stmt.execute(sql);
      }
    }
  }

  private static List<String> splitSimpleSql(String script) {
    StringBuilder cleaned = new StringBuilder();
    for (String line : script.split("\\R")) {
      String trimmed = line.trim();
      if (!trimmed.startsWith("--")) {
        cleaned.append(line).append('\n');
      }
    }
    List<String> statements = new ArrayList<>();
    for (String raw : cleaned.toString().split(";")) {
      String sql = raw.trim();
      if (!sql.isEmpty()) {
        statements.add(sql);
      }
    }
    return statements;
  }

  private static Set<String> tableColumns(Database db, String tableName) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + tableName + ")")) {
      while (rs.next()) {
        cols.add(rs.getString("name"));
      }
    }
    return cols;
  }

  private static SQLException findSqlCause(Throwable failure) {
    Throwable current = failure;
    while (current != null) {
      if (current instanceof SQLException sqlException) {
        return sqlException;
      }
      current = current.getCause();
    }
    return null;
  }

  private static void deleteDbFiles(Path dbFile) throws IOException {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
