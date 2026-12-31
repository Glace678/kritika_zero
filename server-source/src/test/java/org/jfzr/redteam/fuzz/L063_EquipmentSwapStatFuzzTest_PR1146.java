// 【模块职责】红队复现 L063 Exploit-2 并验证 L063_ImprintingSafeInstanceGuard 三表占用守卫与边界 Fuzz。
// 【上游入口与下游输出】独立运行于临时 SQLite 隔离库，覆盖 EquipmentDao.snapshot() 漏洞复现、clearStaleEquippedSafe 与 findReplacementInstanceSafe。
// 【线程模型与不变量】单线程隔离库执行；不修改真实存档与存量业务文件，退出时清理全部临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L063_ImprintingSafeInstanceGuard 后必须运行本套件验证所有场景与随机 Fuzz 轮次通过。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.redteam.guards.L063_ImprintingSafeInstanceGuard;

public final class L063_EquipmentSwapStatFuzzTest_PR1146 {
  private static final long CHAR_ID = 101L;
  private static final long OTHER_CHAR_ID = 202L;

  private L063_EquipmentSwapStatFuzzTest_PR1146() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l063-imprinting-guard-");
    try {
      verifyExploit2BaselineReproduction(tempDir.resolve("exploit2-baseline.db"));
      verifyClearStaleEquippedSafeProtectsImprinting(tempDir.resolve("guard-clear-safe.db"));
      verifyFindReplacementInstanceSafeThreeTables(tempDir.resolve("guard-replacement-safe.db"));
      verifyMinimalDbAndNullDirtyRows(tempDir.resolve("edge-minimal-null.db"));
      verifyRandomizedSwapAndOccupancyFuzz(tempDir.resolve("fuzz-occupancy.db"));
      System.out.println("PASS: L063_EquipmentSwapStatFuzzTest (all 5 suites passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyExploit2BaselineReproduction(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true, true);
      insertInventoryRow(db, 1001L, CHAR_ID, "Imp_Small_A", 0, 3, 0);
      int slot = Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Small_A", 0);
      require(slot == 0, "Exploit-2 基线：穿戴小印记应落入 0 号槽位");
      long impId = queryBoundImprintingId(db, CHAR_ID, 0);
      require(queryEquipped(db, impId) == 1, "Exploit-2 基线：穿戴后印记 equipped 应为 1");

      // 注入一条待归一化的普通装备槽位（instance_id IS NULL），触发 EquipmentInstances.prepareInstances -> clearStaleEquipped
      execSql(
          db,
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id)"
              + " VALUES(101,'WEAPON',5001,NULL)");
      new EquipmentDao(db, "").snapshot(CHAR_ID);

      require(
          queryEquipped(db, impId) == 0,
          "Exploit-2 复现：未接线前 EquipmentInstances.clearStaleEquipped 会误将已装刻印清为 equipped=0");

      int coinsAfterDisasm =
          Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, "Imp_Small_A", 0, 1);
      require(coinsAfterDisasm > 0, "Exploit-2 复现：已装刻印被清零后可被 disassembleImprinting 违规分解刷币");
      expectSqlException(
          () -> Phase8GameplayRouter.unequipImprinting(db, CHAR_ID, 0),
          "Exploit-2 复现：印记实例被消耗后 unequipImprinting 抛出 SQLException 永久锁死槽位");
    }
  }

  private static void verifyClearStaleEquippedSafeProtectsImprinting(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true, true);
      insertInventoryRow(db, 1101L, CHAR_ID, "Imp_Small_A", 0, 3, 0);
      Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Small_A", 0);
      long impId = queryBoundImprintingId(db, CHAR_ID, 0);

      insertInventoryRow(db, 1102L, CHAR_ID, "Normal_Weapon", 1, 0, 0);
      execSql(
          db,
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id)"
              + " VALUES(101,'WEAPON',5001,1102)");
      insertInventoryRow(db, 1103L, CHAR_ID, "Costume_Hat", 1, 1, 0);
      execSql(db, "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(101,1,0,1103,1)");
      insertInventoryRow(db, 1104L, CHAR_ID, "Orphan_Stale", 1, 0, 0);

      int cleared;
      try (Connection conn = db.open()) {
        cleared = L063_ImprintingSafeInstanceGuard.clearStaleEquippedSafe(conn, CHAR_ID);
      }

      require(cleared == 1, "clearStaleEquippedSafe 应且仅应清理 1 条孤立 equipped=1 行");
      require(queryEquipped(db, impId) == 1, "已装刻印 equipped 必须保持为 1");
      require(queryEquipped(db, 1102L) == 1, "character_equipment 占用实例 equipped 必须保持为 1");
      require(queryEquipped(db, 1103L) == 1, "p3_worn 占用实例 equipped 必须保持为 1");
      require(queryEquipped(db, 1104L) == 0, "游离孤立实例必须被清为 equipped=0");

      expectIllegalArgument(
          () -> Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, "Imp_Small_A", 0, 1),
          "防御生效：disassembleImprinting 不得消耗已装刻印");

      Phase8GameplayRouter.unequipImprinting(db, CHAR_ID, 0);
      require(
          queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101") == 0,
          "防御生效：unequipImprinting 应正常清空槽位无异常");
      require(queryEquipped(db, impId) == 0, "防御生效：卸下后印记归还背包且 equipped=0");
    }
  }

  private static void verifyFindReplacementInstanceSafeThreeTables(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true, true);
      execSql(
          db,
          "CREATE TABLE IF NOT EXISTS p8_imprinting_slot("
              + "character_id INTEGER NOT NULL, slot_type INTEGER NOT NULL,"
              + " imprinting_id TEXT NOT NULL, imprinting_grade INTEGER NOT NULL,"
              + " instance_id INTEGER, PRIMARY KEY(character_id, slot_type))");
      insertInventoryRow(db, 2001L, CHAR_ID, "Shared_Item", 1, 0, 0);
      insertInventoryRow(db, 2002L, CHAR_ID, "Shared_Item", 1, 1, 0);
      insertInventoryRow(db, 2003L, CHAR_ID, "Shared_Item", 1, 3, 0);
      insertInventoryRow(db, 2004L, CHAR_ID, "Shared_Item", 0, 0, 0);

      execSql(
          db,
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id)"
              + " VALUES(101,'SUB_WEAPON',5001,2001)");
      execSql(db, "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(101,1,0,2002,1)");
      execSql(
          db,
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,"
              + "instance_id) VALUES(101,0,'Shared_Item',0,2003)");

      try (Connection conn = db.open()) {
        long picked =
            L063_ImprintingSafeInstanceGuard.findReplacementInstanceSafe(
                conn, CHAR_ID, "Shared_Item", "MAIN_WEAPON");
        require(picked == 2004L, "findReplacementInstanceSafe 必须跳过三表占用实例，选中空闲实例 2004");

        long sameSlotPicked =
            L063_ImprintingSafeInstanceGuard.findReplacementInstanceSafe(
                conn, CHAR_ID, "Shared_Item", "SUB_WEAPON");
        require(sameSlotPicked == 2001L, "同槽位自身占用实例应保持复用语义（返回 2001）");
      }

      execSql(db, "DELETE FROM character_inventory WHERE id=2004");
      try (Connection conn = db.open()) {
        long none =
            L063_ImprintingSafeInstanceGuard.findReplacementInstanceSafe(
                conn, CHAR_ID, "Shared_Item", "MAIN_WEAPON");
        require(none == 0L, "无空闲实例时必须返回 0L，绝不抢占三表已绑定实例");
      }
    }
  }

  private static void verifyMinimalDbAndNullDirtyRows(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      // 场景 A：最小化库不含 p3_worn 与 p8_imprinting_slot
      seedBaseSchema(db, false, false);
      insertInventoryRow(db, 3001L, CHAR_ID, "Minimal_Orphan", 1, 0, 0);
      insertInventoryRow(db, 3002L, CHAR_ID, "Minimal_Free", 0, 0, 0);
      try (Connection conn = db.open()) {
        int cleared = L063_ImprintingSafeInstanceGuard.clearStaleEquippedSafe(conn, CHAR_ID);
        require(cleared == 1, "无扩展表精简库应正常跳过并清理孤立行");
        long found =
            L063_ImprintingSafeInstanceGuard.findReplacementInstanceSafe(
                conn, CHAR_ID, "Minimal_Free", "WEAPON");
        require(found == 3002L, "无扩展表精简库应正常找到替换实例");
      }

      // 场景 B：存在 instance_id IS NULL 脏行时 NOT EXISTS 不发生全表失真
      execSql(
          db,
          "CREATE TABLE p8_imprinting_slot("
              + "character_id INTEGER NOT NULL, slot_type INTEGER NOT NULL,"
              + " imprinting_id TEXT NOT NULL, imprinting_grade INTEGER NOT NULL,"
              + " instance_id INTEGER, PRIMARY KEY(character_id, slot_type))");
      execSql(
          db,
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,"
              + "instance_id) VALUES(101,1,'Imp_Legacy',0,NULL)");
      execSql(
          db,
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id)"
              + " VALUES(101,'RING',5001,NULL)");
      insertInventoryRow(db, 3003L, CHAR_ID, "Imp_Bound", 1, 3, 0);
      execSql(
          db,
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,"
              + "instance_id) VALUES(101,0,'Imp_Bound',0,3003)");
      insertInventoryRow(db, 3004L, CHAR_ID, "Orphan_With_Null_Sibling", 1, 0, 0);

      try (Connection conn = db.open()) {
        int cleared = L063_ImprintingSafeInstanceGuard.clearStaleEquippedSafe(conn, CHAR_ID);
        require(cleared == 1, "存在 NULL 脏行时仍应精确清理 1 条孤立行");
        long found =
            L063_ImprintingSafeInstanceGuard.findReplacementInstanceSafe(
                conn, CHAR_ID, "Minimal_Free", "WEAPON");
        require(found == 3002L, "存在 NULL 脏行时替换实例查询不得被污染为空");
      }
      require(queryEquipped(db, 3003L) == 1, "NULL 脏行同表共存时已绑定印记仍受保护");
      require(queryEquipped(db, 3004L) == 0, "NULL 脏行同表共存时孤立行仍被正确清理");
    }
  }

  private static void verifyRandomizedSwapAndOccupancyFuzz(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, true, false);
      execSql(db, "INSERT INTO game_character(id, delete_at) VALUES(202, NULL)");
      execSql(
          db,
          "CREATE TABLE IF NOT EXISTS p8_imprinting_slot("
              + "character_id INTEGER NOT NULL, slot_type INTEGER NOT NULL,"
              + " imprinting_id TEXT NOT NULL, imprinting_grade INTEGER NOT NULL,"
              + " instance_id INTEGER, PRIMARY KEY(character_id, slot_type))");
      Random rng = new Random(20260063L);
      long nextId = 5000L;
      for (int round = 0; round < 30; round++) {
        execSql(db, "DELETE FROM character_equipment");
        execSql(db, "DELETE FROM p3_worn");
        execSql(db, "DELETE FROM p8_imprinting_slot");
        execSql(db, "DELETE FROM character_inventory");
        nextId = runSingleFuzzRound(db, rng, nextId);
      }
    }
  }

  private static long runSingleFuzzRound(Database db, Random rng, long nextId) throws Exception {
    long eqId = nextId++;
    long wornId = nextId++;
    long impId = nextId++;
    long orphanId = nextId++;
    long otherOrphanId = nextId++;
    long freeId = nextId++;

    insertInventoryRow(db, eqId, CHAR_ID, "Fuzz_Item", 1, 0, 0);
    insertInventoryRow(db, wornId, CHAR_ID, "Fuzz_Item", 1, 1, 0);
    insertInventoryRow(db, impId, CHAR_ID, "Fuzz_Item", 1, 3, 0);
    insertInventoryRow(db, orphanId, CHAR_ID, "Fuzz_Item", 1, 0, 0);
    insertInventoryRow(db, otherOrphanId, OTHER_CHAR_ID, "Fuzz_Item", 1, 0, 0);
    if (rng.nextBoolean()) {
      insertInventoryRow(db, freeId, CHAR_ID, "Fuzz_Item", 0, 0, 0);
    } else {
      freeId = 0L;
    }

    execSql(
        db,
        "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id)"
            + " VALUES(101,'WEAPON',5001," + eqId + ")");
    execSql(
        db,
        "INSERT INTO p3_worn(character_id,tab,slot,instance,visible)"
            + " VALUES(101,1,0," + wornId + ",1)");
    execSql(
        db,
        "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,"
            + "instance_id) VALUES(101,0,'Fuzz_Item',0," + impId + ")");
    if (rng.nextBoolean()) {
      execSql(
          db,
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,"
              + "instance_id) VALUES(101,1,'Fuzz_Legacy',0,NULL)");
    }

    try (Connection conn = db.open()) {
      int cleared = L063_ImprintingSafeInstanceGuard.clearStaleEquippedSafe(conn, CHAR_ID);
      require(cleared == 1, "Fuzz 轮次应精确清理角色 101 的 1 条孤立行");
      long replacement =
          L063_ImprintingSafeInstanceGuard.findReplacementInstanceSafe(
              conn, CHAR_ID, "Fuzz_Item", "ARMOR");
      require(
          replacement == orphanId,
          "Fuzz 轮次清理孤立行后应选中已释放的 orphanId（最小可用 ID）而非三表占用行");
    }

    require(queryEquipped(db, eqId) == 1, "Fuzz：character_equipment 行不得被清零");
    require(queryEquipped(db, wornId) == 1, "Fuzz：p3_worn 行不得被清零");
    require(queryEquipped(db, impId) == 1, "Fuzz：p8_imprinting_slot 行不得被清零");
    require(queryEquipped(db, orphanId) == 0, "Fuzz：角色 101 孤立行必须清零");
    require(queryEquipped(db, otherOrphanId) == 1, "Fuzz：其他角色 202 数据不得受越权影响");
    if (freeId > 0L) {
      require(queryEquipped(db, freeId) == 0, "Fuzz：空闲行保持 equipped=0");
    }
    return nextId;
  }

  private static void seedBaseSchema(Database db, boolean withP3Worn, boolean withItemDefs)
      throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY, delete_at TEXT)");
      st.execute("INSERT INTO game_character(id, delete_at) VALUES(101, NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment("
              + "character_id INTEGER NOT NULL, slot TEXT NOT NULL,"
              + " equip_id INTEGER NOT NULL, instance_id INTEGER,"
              + " PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
              + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + " item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
              + " grade TEXT, durability REAL NOT NULL DEFAULT 100.0,"
              + " stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,"
              + " tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
      st.execute("INSERT INTO ImprintingInfo(Id, BigImprintingTag) VALUES('Imp_Small_A', '')");
      if (withP3Worn) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS p3_worn("
                + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
                + " instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1,"
                + " PRIMARY KEY(character_id, tab, slot))");
      }
      if (withItemDefs) {
        seedItemDefinitionTables(st);
      }
    }
  }

  private static void seedItemDefinitionTables(Statement st) throws SQLException {
    st.execute(
        "CREATE TABLE IF NOT EXISTS item_detail("
            + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL,"
            + " item_level INTEGER NOT NULL DEFAULT 1, grade TEXT,"
            + " attack_power REAL, src_file TEXT)");
    st.execute(
        "INSERT INTO item_detail(equip_id,item_def_id,item_level,grade,attack_power,src_file)"
            + " VALUES(5001,'Normal_Weapon',1,'LOW',10.0,'')");
    st.execute(
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, src_file TEXT,"
            + " MaxStackCount INTEGER NOT NULL DEFAULT 999,"
            + " EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,"
            + " EquipInfo_BaseStatusId TEXT, EquipInfo_MaxDurability TEXT)");
    st.execute(
        "INSERT INTO ItemInfo(row_id,Id,src_file,EquipInfo_MaxDurability)"
            + " VALUES(5001,'Normal_Weapon','','100.0')");
    st.execute(
        "CREATE TABLE IF NOT EXISTS weapon_display_config("
            + "equip_id INTEGER PRIMARY KEY, panel_attack_power REAL)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS equipment_level_status("
            + "level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS item_status_by_level("
            + "level INTEGER PRIMARY KEY, attack_power REAL NOT NULL)");
    st.execute(
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL,"
            + " status_key TEXT NOT NULL, value REAL NOT NULL)");
  }

  private static void insertInventoryRow(
      Database db, long id, long charId, String itemId, int equipped, int tab, int grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory("
                    + "id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                    + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level)"
                    + " VALUES(?,?,0,0,?,0,?,0,'LOW',100.0,1,?,?,?)")) {
      ps.setLong(1, id);
      ps.setLong(2, charId);
      ps.setLong(3, id);
      ps.setString(4, itemId);
      ps.setInt(5, equipped);
      ps.setInt(6, tab);
      ps.setInt(7, grade);
      ps.executeUpdate();
    }
  }

  private static long queryBoundImprintingId(Database db, long charId, int slotType)
      throws Exception {
    return queryLong(
        db,
        "SELECT instance_id FROM p8_imprinting_slot WHERE character_id="
            + charId + " AND slot_type=" + slotType);
  }

  private static int queryEquipped(Database db, long instanceId) throws Exception {
    return (int) queryLong(db, "SELECT equipped FROM character_inventory WHERE id=" + instanceId);
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    return (int) queryLong(db, sql);
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      require(rs.next(), "查询无结果: " + sql);
      return rs.getLong(1);
    }
  }

  private static void expectException(
      ThrowingRunnable action, Class<? extends Throwable> expectedType, String message)
      throws Exception {
    try {
      action.run();
    } catch (Throwable caught) {
      if (expectedType.isInstance(caught)) {
        return;
      }
      throw caught;
    }
    throw new AssertionError("预期抛出 " + expectedType.getSimpleName() + ": " + message);
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String message)
      throws Exception {
    expectException(action, IllegalArgumentException.class, message);
  }

  private static void expectSqlException(ThrowingRunnable action, String message)
      throws Exception {
    expectException(action, SQLException.class, message);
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

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
