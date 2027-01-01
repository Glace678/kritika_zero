// 【模块职责】验证 GroundLootCatalog.ground 显式列批量查询、安全上限、旧表兼容及 PRAGMA 列探测缓存。
// 【上游入口与下游输出】在隔离临时 SQLite 库中调用 MonsterLootDao.ground，校验结果等价性、上限截断与探测次数。
// 【线程模型与不变量】单线程独立临时库运行，不触碰真实存档；测试结束后自动清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 GroundLootCatalog.ground 或 GroundLootPersistence 列缓存后必须复跑本测试。
package org.jfzr.hardening;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.MonsterLootDao;

public final class L132GroundLootCatalogQueryTest {
  private static final int EXPECTED_LIMIT = 512;

  private L132GroundLootCatalogQueryTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l132-ground-loot-catalog-");
    try {
      verifyMultiItemRestoreEquivalenceAndFiltering(tempDir.resolve("equivalence.db"));
      verifyEmptySectorAndProbeCaching(tempDir.resolve("cache.db"));
      verifyLegacySchemaAndMigrationDetection(tempDir.resolve("legacy.db"));
      verifyUpperBoundLimit(tempDir.resolve("limit.db"));
      System.out.println("L132GroundLootCatalogQueryTest PASS");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyMultiItemRestoreEquivalenceAndFiltering(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedModernSchema(db);
      exec(db,
          "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
              + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
              + " VALUES(10,11,'run-1','sec-a',101,0,3,'Sword_A',1,0,'LEGEND','',1.5,2.5,3.5,2,7,'GROUND')",
          "INSERT INTO monster_ground_status(loot_id,status_key,value,source)"
              + " VALUES(10,'Atk',120.5,'boss-roll')",
          "INSERT INTO monster_ground_status(loot_id,status_key,value,source)"
              + " VALUES(10,'Crit',8.25,'')",
          "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
              + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
              + " VALUES(20,11,'run-1','sec-a',102,0,NULL,'Ring_B',1,0,'RARE','',4.0,5.0,6.0,1,2,'GROUND')",
          "INSERT INTO monster_ground_status(loot_id,status_key,value,source)"
              + " VALUES(20,'Hp',300.0,'monster-loot')",
          "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
              + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
              + " VALUES(30,11,'run-1','sec-a',103,0,5,'Gold',1,750,'LOW','',7.0,8.0,9.0,0,0,'GROUND')",
          "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
              + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
              + " VALUES(40,11,'run-1','sec-a',104,0,6,'Picked_X',1,0,'LOW','',0,0,0,0,0,'PICKED')",
          "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
              + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
              + " VALUES(41,11,'run-1','sec-b',105,0,7,'OtherSector',1,0,'LOW','',0,0,0,0,0,'GROUND')",
          "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
              + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
              + " VALUES(42,11,'run-2','sec-a',106,0,8,'OtherRun',1,0,'LOW','',0,0,0,0,0,'GROUND')",
          "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
              + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
              + " VALUES(43,22,'run-1','sec-a',107,0,9,'OtherChar',1,0,'LOW','',0,0,0,0,0,'GROUND')");

      MonsterLootDao dao = new MonsterLootDao(db, new Random(1));
      require(dao.ground(11L, null, "sec-a").isEmpty(), "null runId must return empty");
      require(dao.ground(11L, "run-1", null).isEmpty(), "null sectorId must return empty");

      List<MonsterLootDao.Ground> restored = dao.ground(11L, "run-1", "sec-a");
      require(restored.size() == 3, "Expected 3 ground drops, got " + restored.size());
      require(restored.get(0).id() == 10L
          && restored.get(1).id() == 20L
          && restored.get(2).id() == 30L, "Expected ORDER BY id (10,20,30)");

      try (Connection conn = db.open()) {
        for (MonsterLootDao.Ground actual : restored) {
          MonsterLootDao.Ground legacy = invokeLoad(conn, actual.id());
          require(actual.equals(legacy),
              "Batched ground row must equal single-row load(): actual=" + actual + ", legacy=" + legacy);
        }
      }

      MonsterLootDao.Item sword = restored.get(0).item();
      require("boss-roll".equals(sword.statusSource("Atk")), "Expected custom boss-roll source");
      require(MonsterLootDao.Item.DEFAULT_STATUS_SOURCE.equals(sword.statusSource("Crit")),
          "Blank source must normalize to DEFAULT_STATUS_SOURCE");
      require(restored.get(1).runSerial() == 20, "NULL run_serial must fall back to row id");
      require(restored.get(2).item().status().isEmpty(), "Gold drop must have empty status map");
    }
  }

  private static void verifyEmptySectorAndProbeCaching(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedModernSchema(db);
      MonsterLootDao dao = new MonsterLootDao(db, new Random(2));

      long runSerialBefore = invokeProbeCount("runSerialProbeCount");
      long statusSourceBefore = invokeProbeCount("statusSourceProbeCount");

      List<MonsterLootDao.Ground> empty = dao.ground(11L, "run-empty", "sec-empty");
      require(empty.isEmpty(), "Empty sector must return empty list");

      long runSerialAfterEmpty = invokeProbeCount("runSerialProbeCount");
      long statusSourceAfterEmpty = invokeProbeCount("statusSourceProbeCount");
      require(runSerialAfterEmpty - runSerialBefore == 1L,
          "First call must probe run_serial once, delta=" + (runSerialAfterEmpty - runSerialBefore));
      require(statusSourceAfterEmpty == statusSourceBefore,
          "Empty sector must skip monster_ground_status probe, delta="
              + (statusSourceAfterEmpty - statusSourceBefore));

      for (int i = 1; i <= 5; i++) {
        exec(db,
            "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
                + "run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
                + " VALUES(" + i + ",11,'run-cache','sec-1',100," + i + "," + i
                + ",'Item_" + i + "',1,0,'HIGH','',1,2,3,1,0,'GROUND')",
            "INSERT INTO monster_ground_status(loot_id,status_key,value,source)"
                + " VALUES(" + i + ",'Atk'," + (10 * i) + ",'roll-" + i + "')");
      }

      List<MonsterLootDao.Ground> first = dao.ground(11L, "run-cache", "sec-1");
      require(first.size() == 5, "Expected 5 drops, got " + first.size());
      long runSerialAfterFirst = invokeProbeCount("runSerialProbeCount");
      long statusSourceAfterFirst = invokeProbeCount("statusSourceProbeCount");
      require(runSerialAfterFirst == runSerialAfterEmpty,
          "run_serial probe must be cached across calls, extra="
              + (runSerialAfterFirst - runSerialAfterEmpty));
      require(statusSourceAfterFirst - statusSourceAfterEmpty == 1L,
          "Batch status load for 5 items must probe source once, delta="
              + (statusSourceAfterFirst - statusSourceAfterEmpty));

      for (int i = 0; i < 3; i++) {
        List<MonsterLootDao.Ground> repeat = dao.ground(11L, "run-cache", "sec-1");
        require(repeat.equals(first), "Repeated ground() call must return identical results");
      }
      require(invokeProbeCount("runSerialProbeCount") == runSerialAfterFirst,
          "Repeated calls must not re-probe run_serial");
      require(invokeProbeCount("statusSourceProbeCount") == statusSourceAfterFirst,
          "Repeated calls must not re-probe status source");
    }
  }

  private static void verifyLegacySchemaAndMigrationDetection(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      exec(db,
          "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
              + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,item_id TEXT NOT NULL,"
              + "quantity INTEGER NOT NULL,gold INTEGER NOT NULL,grade TEXT NOT NULL,"
              + "status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,z REAL NOT NULL,"
              + "npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "state TEXT NOT NULL DEFAULT 'GROUND')",
          "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL,"
              + "status_key TEXT NOT NULL,value REAL NOT NULL,PRIMARY KEY(loot_id,status_key))",
          "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,ordinal,"
              + "item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,state)"
              + " VALUES(5,11,'run-leg','sec-1',10,0,'LegacyAxe',1,0,'RARE','',1,2,3,1,4,'GROUND')",
          "INSERT INTO monster_ground_status(loot_id,status_key,value) VALUES(5,'Str',25.0)");

      MonsterLootDao dao = new MonsterLootDao(db, new Random(3));
      List<MonsterLootDao.Ground> before = dao.ground(11L, "run-leg", "sec-1");
      require(before.size() == 1, "Expected 1 legacy drop");
      require(before.get(0).runSerial() == 5, "Legacy table must fall back to id as runSerial");
      require(Map.of("Str", 25.0).equals(before.get(0).item().status()),
          "Legacy status values mismatch");
      require(MonsterLootDao.Item.DEFAULT_STATUS_SOURCE.equals(
          before.get(0).item().statusSource("Str")),
          "Legacy status source must default to monster-loot");

      exec(db,
          "ALTER TABLE monster_ground_loot ADD COLUMN run_serial INTEGER",
          "UPDATE monster_ground_loot SET run_serial=77 WHERE id=5",
          "ALTER TABLE monster_ground_status ADD COLUMN source TEXT NOT NULL DEFAULT 'monster-loot'",
          "UPDATE monster_ground_status SET source='migrated-roll' WHERE loot_id=5");

      List<MonsterLootDao.Ground> after = dao.ground(11L, "run-leg", "sec-1");
      require(after.size() == 1, "Expected 1 migrated drop");
      require(after.get(0).runSerial() == 77,
          "Migrated run_serial must be detected without stale false cache");
      require("migrated-roll".equals(after.get(0).item().statusSource("Str")),
          "Migrated status source must be detected without stale false cache");

      long runAfterMigrate = invokeProbeCount("runSerialProbeCount");
      long sourceAfterMigrate = invokeProbeCount("statusSourceProbeCount");
      dao.ground(11L, "run-leg", "sec-1");
      require(invokeProbeCount("runSerialProbeCount") == runAfterMigrate,
          "Migrated run_serial must be cached after detection");
      require(invokeProbeCount("statusSourceProbeCount") == sourceAfterMigrate,
          "Migrated status source must be cached after detection");
    }
  }

  private static void verifyUpperBoundLimit(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedModernSchema(db);
      int totalRows = EXPECTED_LIMIT + 38;
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        try (PreparedStatement insertLoot = conn.prepareStatement(
                "INSERT INTO monster_ground_loot(id,character_id,run_id,sector_id,npc_serial,"
                    + "ordinal,run_serial,item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,"
                    + "enhance_level,state) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)");
            PreparedStatement insertStatus = conn.prepareStatement(
                "INSERT INTO monster_ground_status(loot_id,status_key,value,source)"
                    + " VALUES(?,?,?,?)")) {
          for (int i = 1; i <= totalRows; i++) {
            insertLoot.setLong(1, i);
            insertLoot.setLong(2, 11L);
            insertLoot.setString(3, "run-cap");
            insertLoot.setString(4, "sec-cap");
            insertLoot.setInt(5, 200);
            insertLoot.setInt(6, i);
            insertLoot.setInt(7, i);
            insertLoot.setString(8, "Drop_" + i);
            insertLoot.setInt(9, 1);
            insertLoot.setLong(10, 0L);
            insertLoot.setString(11, "LOW");
            insertLoot.setString(12, "");
            insertLoot.setFloat(13, 0f);
            insertLoot.setFloat(14, 0f);
            insertLoot.setFloat(15, 0f);
            insertLoot.setInt(16, 0);
            insertLoot.setInt(17, 0);
            insertLoot.setString(18, "GROUND");
            insertLoot.executeUpdate();

            insertStatus.setLong(1, i);
            insertStatus.setString(2, "Atk");
            insertStatus.setDouble(3, i * 1.5);
            insertStatus.setString(4, "src-" + i);
            insertStatus.executeUpdate();
          }
        }
        conn.commit();
      }

      MonsterLootDao dao = new MonsterLootDao(db, new Random(4));
      List<MonsterLootDao.Ground> restored = dao.ground(11L, "run-cap", "sec-cap");
      require(restored.size() == EXPECTED_LIMIT,
          "Expected ground() to cap at " + EXPECTED_LIMIT + ", got " + restored.size());
      require(restored.get(0).id() == 1L, "Expected first item id=1");
      require(restored.get(EXPECTED_LIMIT - 1).id() == EXPECTED_LIMIT,
          "Expected last item id=" + EXPECTED_LIMIT);
      require(Double.valueOf(1.5).equals(restored.get(0).item().status().get("Atk")),
          "First capped item status mismatch");
      require(Double.valueOf(EXPECTED_LIMIT * 1.5).equals(
          restored.get(EXPECTED_LIMIT - 1).item().status().get("Atk")),
          "Last capped item status mismatch");
      require(("src-" + EXPECTED_LIMIT).equals(
          restored.get(EXPECTED_LIMIT - 1).item().statusSource("Atk")),
          "Last capped item source mismatch");
    }
  }

  private static void seedModernSchema(Database db) throws Exception {
    exec(db,
        "CREATE TABLE monster_ground_loot(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "character_id INTEGER NOT NULL,run_id TEXT NOT NULL,sector_id TEXT NOT NULL,"
            + "npc_serial INTEGER NOT NULL,ordinal INTEGER NOT NULL,run_serial INTEGER,"
            + "item_id TEXT NOT NULL,quantity INTEGER NOT NULL,gold INTEGER NOT NULL,"
            + "grade TEXT NOT NULL,status_xml TEXT NOT NULL,x REAL NOT NULL,y REAL NOT NULL,"
            + "z REAL NOT NULL,npc_rank INTEGER NOT NULL,enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "state TEXT NOT NULL DEFAULT 'GROUND')",
        "CREATE TABLE monster_ground_status(loot_id INTEGER NOT NULL,"
            + "status_key TEXT NOT NULL,value REAL NOT NULL,"
            + "source TEXT NOT NULL DEFAULT 'monster-loot',PRIMARY KEY(loot_id,status_key))");
  }

  private static MonsterLootDao.Ground invokeLoad(Connection conn, long id) throws Exception {
    Class<?> catalog = Class.forName("org.jfzr.data.dao.GroundLootCatalog");
    Method load = catalog.getDeclaredMethod("load", Connection.class, long.class);
    load.setAccessible(true);
    return (MonsterLootDao.Ground) load.invoke(null, conn, id);
  }

  private static long invokeProbeCount(String methodName) throws Exception {
    Class<?> persistence = Class.forName("org.jfzr.data.dao.GroundLootPersistence");
    Method method = persistence.getDeclaredMethod(methodName);
    method.setAccessible(true);
    return (Long) method.invoke(null);
  }

  private static void exec(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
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
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
