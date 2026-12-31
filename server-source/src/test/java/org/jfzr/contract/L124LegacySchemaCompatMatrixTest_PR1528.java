/* 【模块职责】在 L124 历史库兼容契约矩阵中固化 idx_inventory_bag_slots 一二次启动索引漂移诊断断言。
 * 【上游入口与下游输出】独立 main 入口；在临时 SQLite 库中加载 l124_v02/v10 夹具并按启动顺序执行两轮迁移与诊断输出。
 * 【线程模型与不变量】每组夹具使用独立临时库并跨 Pass 关闭重开；绝不修改 src/main/ 生产代码或任何真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 javac --release 21 编译后运行 main 入口，核对 v02 漂移与 v10 稳定两组诊断断言。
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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloQuality;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.feature.FeatureSchema;

public final class L124LegacySchemaCompatMatrixTest_PR1528 {
  private static final String FIXTURE_DIR_RESOURCE = "/contract/legacy_schemas/";
  private static final String FIXTURE_V02 = "l124_v02_legacy_inventory_no_tab_pr1528.sql";
  private static final String FIXTURE_V10 = "l124_v10_modern_inventory_with_tab.sql";
  private static final String INDEX_BAG_SLOTS = "idx_inventory_bag_slots";
  private static final String INDEX_ITEM_SERIAL = "idx_inventory_item_serial";
  private static final String INDEX_EQUIP_DEF = "idx_inventory_equipment_definition";
  private static final String DRIFT_PASS1_VS_PASS2 = "INDEX_DRIFT_PASS1_VS_PASS2";
  private static final String STABLE_PASS1_AND_PASS2 = "INDEX_STABLE_PASS1_AND_PASS2";
  private static final String UNEXPECTED_MISSING = "INDEX_MISSING_BOTH_PASSES";

  private record PassSnapshot(
      Set<String> columns,
      Map<String, String> indexSqlByName,
      int rowCount,
      int nonZeroTabCount) {
    boolean hasColumn(String name) {
      return columns.contains(name.toLowerCase(Locale.ROOT));
    }

    boolean hasBagSlotsIndex() {
      return indexSqlByName.containsKey(INDEX_BAG_SLOTS);
    }

    String bagSlotsIndexSql() {
      return indexSqlByName.getOrDefault(INDEX_BAG_SLOTS, "<absent>");
    }
  }

  private record FixtureDiagnostic(
      String fixtureId,
      PassSnapshot pre,
      PassSnapshot pass1,
      PassSnapshot pass2,
      String driftStatus) {}

  private L124LegacySchemaCompatMatrixTest_PR1528() {}

  public static void main(String[] args) throws Exception {
    Path workDir =
        args.length > 0
            ? Path.of(args[0]).toAbsolutePath()
            : Files.createTempDirectory("l124-legacy-schema-matrix-");
    boolean ownDir = args.length == 0;
    Path v02Db = workDir.resolve("l124_v02_legacy_inventory_no_tab_pr1528.db");
    Path v10Db = workDir.resolve("l124_v10_modern_inventory_with_tab.db");
    try {
      FixtureDiagnostic v02 = runTwoPassDiagnostic("l124_v02", FIXTURE_V02, v02Db);
      FixtureDiagnostic v10 = runTwoPassDiagnostic("l124_v10", FIXTURE_V10, v10Db);
      printDiagnosticReport(List.of(v02, v10));
      assertV02LegacyNoTabDrift(v02);
      assertV10ModernWithTabStable(v10);
      System.out.println(
          "L124_LEGACY_SCHEMA_COMPAT_MATRIX_OK: v02=" + v02.driftStatus()
              + ", v10=" + v10.driftStatus());
    } finally {
      deleteDbFiles(v02Db);
      deleteDbFiles(v10Db);
      if (ownDir) {
        Files.deleteIfExists(workDir);
      }
    }
  }

  private static FixtureDiagnostic runTwoPassDiagnostic(
      String fixtureId, String sqlFile, Path dbFile) throws Exception {
    String sql = loadFixtureSql(sqlFile);
    PassSnapshot pre;
    try (Database db = new Database(dbFile.toString())) {
      applyRawSql(db, sql);
      pre = inspectInventory(db);
    }
    PassSnapshot pass1 = executeStartupPass(dbFile);
    PassSnapshot pass2 = executeStartupPass(dbFile);
    String driftStatus = classifyDrift(pass1, pass2);
    return new FixtureDiagnostic(fixtureId, pre, pass1, pass2, driftStatus);
  }

  private static PassSnapshot executeStartupPass(Path dbFile) throws SQLException {
    // 严格按 GameStartupData.java:L61-L65 启动顺序执行：
    // Database.applySchema -> SoloQuality.activate -> EquipmentMigration -> (GameplayMigration 前置表) -> FeatureSchema
    try (Database db = new Database(dbFile.toString())) {
      db.applySchema();
      SoloQuality.activate(db);
      EquipmentMigration.apply(db, null);
      ensureGameplayPrerequisiteTables(db);
      FeatureSchema.apply(db, null);
      return inspectInventory(db);
    }
  }

  private static void ensureGameplayPrerequisiteTables(Database db) throws SQLException {
    // 独立契约测试无完整客户端 XML，仅补齐 FeatureSchema 触发器依赖的 GameplayMigration 前置表。
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,"
              + "business_day TEXT NOT NULL,base_spent INTEGER NOT NULL DEFAULT 0"
              + " CHECK(base_spent>=0),membership_spent INTEGER NOT NULL DEFAULT 0"
              + " CHECK(membership_spent>=0))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER NOT NULL,"
              + "quest_id TEXT NOT NULL,status_key TEXT NOT NULL,value REAL NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(character_id,quest_id,status_key))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "name TEXT NOT NULL UNIQUE,level INTEGER NOT NULL DEFAULT 1,"
              + "novice INTEGER NOT NULL DEFAULT 0)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS guild_member(guild_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,PRIMARY KEY(guild_id,character_id))");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS CashOptionTable(row_id INTEGER PRIMARY KEY,"
              + "Id TEXT,CashOptionId TEXT,Item_row_id INTEGER)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,"
              + "Id TEXT,Name_cn TEXT,Grade TEXT,EquipInfo_EquipPart TEXT,src_file TEXT)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS ItemPackageInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
    }
  }

  private static void assertV02LegacyNoTabDrift(FixtureDiagnostic diag) {
    PassSnapshot pre = diag.pre();
    require(!pre.hasColumn("tab"), "v02 预置夹具必须不含 tab 列");
    require(!pre.hasColumn("enhance_level"), "v02 预置夹具必须不含 enhance_level 列");
    require(!pre.hasColumn("option_choice"), "v02 预置夹具必须不含 option_choice 列");
    require(!pre.hasColumn("expire_time"), "v02 预置夹具必须不含 expire_time 列");
    require(!pre.hasBagSlotsIndex(), "v02 预置夹具必须不含 idx_inventory_bag_slots");
    require(pre.rowCount() == 26, "v02 预置夹具应包含 26 条满载背包行，实际=" + pre.rowCount());

    PassSnapshot p1 = diag.pass1();
    require(p1.hasColumn("enhance_level"), "v02 Pass 1 后 EquipmentMigration 必须补齐 enhance_level");
    require(p1.hasColumn("option_choice"), "v02 Pass 1 后 FeatureStorageLayout 必须补齐 option_choice");
    require(p1.hasColumn("expire_time"), "v02 Pass 1 后 FeatureStorageLayout 必须补齐 expire_time");
    require(p1.hasColumn("tab"), "v02 Pass 1 后 FeatureStorageLayout 必须补齐 tab 列");
    require(
        !p1.hasBagSlotsIndex(),
        "v02 Pass 1 应精准复现 idx_inventory_bag_slots 漏建缺陷，但实际已存在: " + p1.bagSlotsIndexSql());
    require(
        p1.indexSqlByName().containsKey(INDEX_ITEM_SERIAL),
        "v02 Pass 1 后 FeatureSchema 应已创建 idx_inventory_item_serial");
    require(
        p1.indexSqlByName().containsKey(INDEX_EQUIP_DEF),
        "v02 Pass 1 后 EquipmentMigration 应已创建 idx_inventory_equipment_definition");

    PassSnapshot p2 = diag.pass2();
    require(p2.hasColumn("tab"), "v02 Pass 2 后 tab 列必须保留");
    require(p2.hasBagSlotsIndex(), "v02 Pass 2 重启后 EquipmentMigration 应补建 idx_inventory_bag_slots");
    require(
        p2.bagSlotsIndexSql().contains("character_id,tab,equipped,slot_index"),
        "v02 Pass 2 补建索引定义应覆盖 (character_id,tab,equipped,slot_index)，实际="
            + p2.bagSlotsIndexSql());
    require(p2.rowCount() == pre.rowCount(), "v02 两次启动后满载背包行数必须无损保留");
    require(p2.nonZeroTabCount() == 0, "v02 历史行补齐 tab 后默认值应全为 0");
    require(
        DRIFT_PASS1_VS_PASS2.equals(diag.driftStatus()),
        "v02 诊断状态必须为 " + DRIFT_PASS1_VS_PASS2 + "，实际=" + diag.driftStatus());
  }

  private static void assertV10ModernWithTabStable(FixtureDiagnostic diag) {
    PassSnapshot pre = diag.pre();
    require(pre.hasColumn("tab"), "v10 对照夹具必须预先包含 tab 列");
    require(pre.hasColumn("enhance_level"), "v10 对照夹具必须预先包含 enhance_level 列");
    require(!pre.hasBagSlotsIndex(), "v10 对照夹具初始不应预建 idx_inventory_bag_slots");
    require(pre.rowCount() == 4, "v10 对照夹具应包含 4 条多页签背包行，实际=" + pre.rowCount());

    PassSnapshot p1 = diag.pass1();
    require(p1.hasColumn("tab"), "v10 Pass 1 后 tab 列必须存在");
    require(p1.hasBagSlotsIndex(), "v10 现代库在 Pass 1 即应建出 idx_inventory_bag_slots");

    PassSnapshot p2 = diag.pass2();
    require(p2.hasColumn("tab"), "v10 Pass 2 后 tab 列必须存在");
    require(p2.hasBagSlotsIndex(), "v10 Pass 2 后 idx_inventory_bag_slots 必须幂等保留");
    require(p2.rowCount() == pre.rowCount(), "v10 两次启动后背包行数必须无损保留");
    require(p2.nonZeroTabCount() == 2, "v10 非零页签行应无损保留，实际=" + p2.nonZeroTabCount());
    require(
        STABLE_PASS1_AND_PASS2.equals(diag.driftStatus()),
        "v10 诊断状态必须为 " + STABLE_PASS1_AND_PASS2 + "，实际=" + diag.driftStatus());
  }

  private static String classifyDrift(PassSnapshot pass1, PassSnapshot pass2) {
    if (!pass1.hasBagSlotsIndex() && pass2.hasBagSlotsIndex()) {
      return DRIFT_PASS1_VS_PASS2;
    }
    if (pass1.hasBagSlotsIndex() && pass2.hasBagSlotsIndex()) {
      return STABLE_PASS1_AND_PASS2;
    }
    return UNEXPECTED_MISSING;
  }

  private static PassSnapshot inspectInventory(Database db) throws SQLException {
    Set<String> columns = new LinkedHashSet<>();
    Map<String, String> indexes = new LinkedHashMap<>();
    int rowCount;
    int nonZeroTabs = 0;
    try (Connection conn = db.open()) {
      readInventoryColumns(conn, columns);
      readInventoryIndexes(conn, indexes);
      rowCount = querySingleInt(conn, "SELECT COUNT(*) FROM character_inventory");
      if (columns.contains("tab")) {
        nonZeroTabs = querySingleInt(conn, "SELECT COUNT(*) FROM character_inventory WHERE tab <> 0");
      }
    }
    return new PassSnapshot(columns, indexes, rowCount, nonZeroTabs);
  }

  private static void readInventoryColumns(Connection conn, Set<String> out) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(character_inventory)")) {
      while (rs.next()) {
        out.add(rs.getString("name").toLowerCase(Locale.ROOT));
      }
    }
  }

  private static void readInventoryIndexes(Connection conn, Map<String, String> out)
      throws SQLException {
    String sql =
        "SELECT name, COALESCE(sql, '') FROM sqlite_master"
            + " WHERE type='index' AND tbl_name='character_inventory' ORDER BY name";
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        out.put(rs.getString(1), rs.getString(2));
      }
    }
  }

  private static int querySingleInt(Connection conn, String sql) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void applyRawSql(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      for (String text : splitSqlStatements(sql)) {
        stmt.execute(text);
      }
    }
  }

  private static List<String> splitSqlStatements(String sql) {
    StringBuilder cleaned = new StringBuilder(sql.length());
    for (String line : sql.split("\\R")) {
      if (!line.stripLeading().startsWith("--")) {
        cleaned.append(line).append('\n');
      }
    }
    List<String> out = new java.util.ArrayList<>();
    for (String part : cleaned.toString().split(";")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        out.add(trimmed);
      }
    }
    return out;
  }

  private static String loadFixtureSql(String fileName) throws IOException {
    String resourcePath = FIXTURE_DIR_RESOURCE + fileName;
    try (InputStream in = L124LegacySchemaCompatMatrixTest_PR1528.class.getResourceAsStream(resourcePath)) {
      if (in != null) {
        return new String(in.readAllBytes(), StandardCharsets.UTF_8);
      }
    }
    List<Path> candidates =
        List.of(
            Path.of("server-source/src/test/resources/contract/legacy_schemas", fileName),
            Path.of("src/test/resources/contract/legacy_schemas", fileName));
    for (Path path : candidates) {
      if (Files.isRegularFile(path)) {
        return Files.readString(path, StandardCharsets.UTF_8);
      }
    }
    throw new IOException("找不到 L124 测试夹具: " + fileName);
  }

  private static void printDiagnosticReport(List<FixtureDiagnostic> diagnostics) {
    System.out.println("=== L124 idx_inventory_bag_slots 一二次启动索引漂移诊断报告 ===");
    for (FixtureDiagnostic diag : diagnostics) {
      System.out.printf(
          "[%s] status=%s | pre(tab=%s, idx=%s, rows=%d) -> pass1(tab=%s, idx=%s) -> pass2(tab=%s, idx=%s, rows=%d)%n",
          diag.fixtureId(),
          diag.driftStatus(),
          diag.pre().hasColumn("tab"),
          diag.pre().hasBagSlotsIndex(),
          diag.pre().rowCount(),
          diag.pass1().hasColumn("tab"),
          diag.pass1().hasBagSlotsIndex(),
          diag.pass2().hasColumn("tab"),
          diag.pass2().hasBagSlotsIndex(),
          diag.pass2().rowCount());
    }
  }

  private static void deleteDbFiles(Path dbFile) throws IOException {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L124 契约断言失败: " + message);
    }
  }
}
