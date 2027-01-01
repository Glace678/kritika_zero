// Historical bags and equipment durability: two starts per fixture, never live player data.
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
import java.util.TreeSet;
import org.jfzr.balance.SoloQuality;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;

public final class L124LegacySchemaCompatMatrixTest {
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
    String fixtureSql = loadFixtureSql("l124_v02_legacy_inventory_no_tab.sql");
    try (Database db = new Database(fixtureDb.toString())) {
      seedFixture(db, fixtureSql);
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

  private static void assertMissingDurabilityFailure(Database db, String pass) {
    try {
      EquipmentMigration.apply(db);
    } catch (IllegalStateException failure) {
      require(failure.getMessage().contains("Read equipment snapshot failed: " + LEGACY_CHARACTER_ID),
          pass + ": " + failure);
      SQLException sql = findSqlCause(failure);
      require(sql != null && sql.getMessage().contains(EXPECTED_SQL_ERROR), pass + ": " + sql);
      return;
    }
    throw new AssertionError(pass + ": accepted ItemInfo without EquipInfo_MaxDurability");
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

  static void verifyBagUpgrade(Path dir, String fixture, int rows, int nonzeroTabs)
      throws Exception {
    var path = dir.resolve(fixture + ".db");
    boolean modern = nonzeroTabs != 0;
    try {
      List<List<Object>> items;
      try (var db = new Database(path.toString())) {
        seedFixture(db, loadFixtureSql(fixture));
        seedBagStaticInputs(db);
        for (String col : List.of("tab", "enhance_level", "option_choice", "expire_time")) {
          require(hasColumn(db, "character_inventory", col) == modern, fixture + " original " + col);
        }
        require(!captureIndexes(db).contains("idx_inventory_bag_slots"), fixture + " preexisting index");
        items = bagRows(db, modern);
        require(items.size() == rows, fixture + " original item count");
      }
      Set<String> firstIndexes = Set.of();
      for (int start = 1; start <= 2; start++) {
        try (var db = new Database(path.toString())) {
          db.applySchema();
          SoloQuality.activate(db);
          EquipmentMigration.apply(db, null);
          seedBagPrerequisites(db);
          FeatureSchema.apply(db, null);
          for (String col : List.of("tab", "enhance_level", "option_choice", "expire_time")) {
            require(hasColumn(db, "character_inventory", col), fixture + " missing " + col);
          }
          var indexes = captureIndexes(db);
          require(indexes.containsAll(Set.of("idx_inventory_bag_slots", "idx_inventory_item_serial",
              "idx_inventory_equipment_definition")), fixture + " first-start bag indexes: " + indexes);
          if (start == 2) checkStableIndexes(firstIndexes, indexes, fixture);
          firstIndexes = indexes;
          String columns = queryString(db, "SELECT group_concat(name,',') FROM "
              + "(SELECT name FROM pragma_index_info('idx_inventory_bag_slots') ORDER BY seqno)");
          require("character_id,tab,equipped,slot_index".equals(columns), fixture + " index: " + columns);
          String plan = queryPlan(db);
          require(plan.contains("SEARCH") && plan.contains("idx_inventory_bag_slots"), fixture + ": " + plan);
          require(items.equals(bagRows(db, modern)), fixture + " item data changed");
          require(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE tab<>0") == nonzeroTabs,
              fixture + " changed bag pages");
          System.out.printf("[BAG] %s pass=%d rows=%d nonzero_tabs=%d plan=%s%n",
              fixture, start, rows, nonzeroTabs, plan);
        }
      }
    } finally {
      deleteDbFiles(path);
    }
  }

  private static List<List<Object>> bagRows(Database db, boolean modern) throws SQLException {
    var sql = "SELECT character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,"
        + "grade,durability,stack_count,equipped";
    if (modern) sql += ",enhance_level,option_choice,expire_time,tab";
    var rows = new ArrayList<List<Object>>();
    try (var conn = db.open(); var stmt = conn.createStatement();
        var rs = stmt.executeQuery(sql + " FROM character_inventory ORDER BY item_serial,slot_index")) {
      int fields = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        var row = new ArrayList<>();
        for (int col = 1; col <= fields; col++) row.add(rs.getObject(col));
        rows.add(row);
      }
    }
    return rows;
  }

  private static String queryPlan(Database db) throws SQLException {
    String sql = "EXPLAIN QUERY PLAN SELECT slot_index FROM character_inventory "
        + "WHERE character_id=? AND tab=? AND equipped=? AND slot_index=?";
    try (var conn = db.open(); var stmt = conn.prepareStatement(sql)) {
      for (int i = 1; i <= 4; i++) stmt.setInt(i, 0);
      try (var rows = stmt.executeQuery()) {
        require(rows.next(), "SQLite returned no plan for bag-slot lookup");
        return rows.getString("detail");
      }
    }
  }

  private static void seedBagPrerequisites(Database db) throws SQLException {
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

    }
  }

  // The reference catalog precedes startup. Installing these inputs during pass one
  // would shift their unrelated ItemInfo indexes to pass two and create an artificial drift.
  private static void seedBagStaticInputs(Database db) throws SQLException {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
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

  static void seedFixture(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      conn.setAutoCommit(false);
      // These fixture files contain flat DDL/DML and whole-line SQL comments.
      var statements = sql.lines().filter(line -> !line.stripLeading().startsWith("--"))
          .collect(java.util.stream.Collectors.joining("\n"));
      for (String statement : statements.split(";")) {
        if (!statement.isBlank()) stmt.execute(statement);
      }
      conn.commit();
    }
  }

  static String loadFixtureSql(String name) throws Exception {
    try (var in = L124LegacySchemaCompatMatrixTest.class.getResourceAsStream("/contract/legacy_schemas/" + name)) {
      if (in != null) return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    for (var dir : List.of(Path.of("server-source/src/test/resources"), Path.of("src/test/resources"))) {
      var file = dir.resolve("contract/legacy_schemas").resolve(name);
      if (Files.isRegularFile(file)) return Files.readString(file);
    }
    throw new IllegalStateException("Missing legacy fixture: " + name);
  }

  static boolean hasColumn(Database db, String table, String col) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (col.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  static Set<String> captureIndexes(Database db) throws SQLException {
    Set<String> out = new TreeSet<>();
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT name FROM sqlite_master WHERE type='index' ORDER BY name")) {
      while (rs.next()) {
        out.add(rs.getString(1));
      }
    }
    return out;
  }

  static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  static String queryString(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  static void checkStableIndexes(Set<String> first, Set<String> second, String tag) {
    if (first.equals(second)) return;
    var added = new TreeSet<>(second);
    added.removeAll(first);
    var dropped = new TreeSet<>(first);
    dropped.removeAll(second);
    throw new AssertionError(tag + " restart index changes: added=" + added + ", removed=" + dropped);
  }

  static void deleteDbFiles(Path dbFile) throws IOException {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
  }

  static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
