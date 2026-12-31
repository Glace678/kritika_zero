// 【模块职责】复现并验证 L148 Probe-3：装备快照归一化误重置 equipped=0 后，阻断印记二次消耗并恢复卸下/替换自愈。
// 【上游入口与下游输出】独立运行于临时 SQLite 测试库，覆盖 Phase8GameplayRouter 印记全链路与 EquipmentDao.snapshot() 归一化触发。
// 【线程模型与不变量】单线程隔离库执行；严守不修改真实存档与零残留临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 ImprintingInventory 后运行 java -ea org.jfzr.hardening.L148ImprintingHardeningTest 验证全部场景。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.util.SlotKey;

public final class L148ImprintingHardeningTest {
  private static final long CHAR_ID = 101L;

  private L148ImprintingHardeningTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l148-imprinting-hardening-");
    try {
      verifyProbe3DisassembleComposeBlockedAndUnequipHealed(tempDir.resolve("probe3.db"));
      verifyDamagedReequipAndReplaceSelfHeal(tempDir.resolve("replace-heal.db"));
      verifyDamagedFullBagRollbackAndRecovery(tempDir.resolve("full-bag.db"));
      verifyDamagedUnequipMergesIntoBagStack(tempDir.resolve("merge-heal.db"));
      System.out.println("PASS: L148ImprintingHardeningTest (all 4 scenarios passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyProbe3DisassembleComposeBlockedAndUnequipHealed(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, 10);
      insertImprintingRow(db, 0, 1001L, "Imp_Probe3", 1, 0);

      int slot = Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Probe3", 0);
      require(slot == 0, "穿戴 Imp_Probe3 应落入 0 号槽位");
      long boundId = queryBoundInstanceId(db, 0);
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId) == 1
              && queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=" + boundId)
                  == -1,
          "穿戴后应为 equipped=1 且 slot_index=-1");

      // 注入一条待归一化的普通装备记录，使 EquipmentDao.snapshot() 进入 clearStaleEquipped() 复现 Probe-3。
      triggerSnapshotStaleClear(db, 1);
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId) == 0,
          "前置验证：EquipmentDao.snapshot() 应已复现上游 clearStaleEquipped() 将印记 equipped 重置为 0");
      require(
          queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=" + boundId) == -1,
          "受损印记行仍保留 slot_index=-1");

      Phase8GameplayRouter.updateImprintingCoins(db, CHAR_ID, 500);
      expectIllegalArgument(
          () -> Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, "Imp_Probe3", 0, 1),
          "受损已穿戴印记不得被分解二次消耗");
      expectIllegalArgument(
          () -> Phase8GameplayRouter.composeImprinting(db, CHAR_ID, "Imp_Probe3", 1, 1),
          "受损已穿戴印记不得被合成二次消耗");
      require(
          queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE id=" + boundId) == 1
              && queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101")
                  == 1,
          "分解/合成被拒绝后，character_inventory 与 p8_imprinting_slot 必须保持完整");

      // 背包额外放入 1 枚未穿戴同名印记：合成需 2 枚仍应被拒；分解 1 枚只能消耗背包拷贝，不得触碰已穿戴实例。
      insertImprintingRow(db, 2, 1002L, "Imp_Probe3", 1, 0);
      expectIllegalArgument(
          () -> Phase8GameplayRouter.composeImprinting(db, CHAR_ID, "Imp_Probe3", 1, 1),
          "1 枚已穿戴(受损) + 1 枚未穿戴不得凑够 2 枚用于合成");
      Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, "Imp_Probe3", 0, 1);
      require(
          queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE id=" + boundId) == 1
              && queryInt(
                      db,
                      "SELECT COUNT(*) FROM character_inventory WHERE character_id=101 AND tab=3"
                          + " AND slot_index>=0")
                  == 0,
          "分解 1 枚时仅消耗背包未穿戴副本，已穿戴绑定实例保持完整");

      // 卸下受损印记必须成功归还背包空槽并清理 p8_imprinting_slot。
      Phase8GameplayRouter.unequipImprinting(db, CHAR_ID, 0);
      require(
          queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101") == 0,
          "卸下后 p8_imprinting_slot 绑定记录应被清理");
      int returnedSlot =
          queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=" + boundId);
      require(
          returnedSlot >= 0
              && queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId) == 0
              && queryInt(db, "SELECT slot_key FROM character_inventory WHERE id=" + boundId)
                  == SlotKey.of(returnedSlot),
          "卸下后印记应归还至背包空槽，equipped=0 且 slot_index>=0");
    }
  }

  private static void verifyDamagedReequipAndReplaceSelfHeal(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, 10);
      insertImprintingRow(db, 0, 2001L, "Imp_Probe3", 1, 0);
      insertImprintingRow(db, 1, 2002L, "Imp_Other", 1, 0);

      Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Probe3", 0);
      long firstId = queryBoundInstanceId(db, 0);

      // 第一次快照归一化触发 equipped=0，随后重复穿戴同类印记应走 isSameValidBinding 原地自愈 equipped=1。
      triggerSnapshotStaleClear(db, 1);
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + firstId) == 0,
          "快照后 firstId.equipped 应被重置为 0");
      require(
          Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Probe3", 0) == 0,
          "重复穿戴同一受损印记应幂等成功并自愈");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + firstId) == 1,
          "重复穿戴同一受损印记后应原地修补 equipped=1");

      // 再次触发 equipped=0，然后用 Imp_Other 覆盖穿戴，旧印记归还背包、新印记正确绑定。
      triggerSnapshotStaleClear(db, 2);
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + firstId) == 0,
          "二次快照后 firstId.equipped 应再次被重置为 0");
      require(
          Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Other", 0) == 0,
          "受损状态下覆盖穿戴不同印记应成功");

      long secondId = queryBoundInstanceId(db, 0);
      require(secondId != firstId, "覆盖穿戴后应绑定新印记实例");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + secondId) == 1
              && queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=" + secondId)
                  == -1,
          "新印记实例应为 equipped=1 且 slot_index=-1");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + firstId) == 0
              && queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=" + firstId)
                  >= 0,
          "被替换的受损旧印记应成功归还背包且 slot_index>=0");
    }
  }

  private static void verifyDamagedFullBagRollbackAndRecovery(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, 2);
      insertImprintingRow(db, 0, 3001L, "Imp_Probe3", 1, 0);
      Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Probe3", 0);
      long boundId = queryBoundInstanceId(db, 0);

      // 填满容量为 2 的印记背包页签，并触发 snapshot() 使已穿戴印记 equipped=0。
      insertImprintingRow(db, 0, 3002L, "Filler_A", 1, 0);
      insertImprintingRow(db, 1, 3003L, "Filler_B", 1, 0);
      triggerSnapshotStaleClear(db, 1);
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId) == 0,
          "满包场景前置：snapshot() 后印记 equipped=0");

      expectIllegalArgument(
          () -> Phase8GameplayRouter.unequipImprinting(db, CHAR_ID, 0),
          "目标背包已满时卸下受损印记必须拒绝并回滚，不得静默丢弃");
      require(
          queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101") == 1
              && queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE id=" + boundId) == 1
              && queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=" + boundId)
                  == -1,
          "满包拒绝后槽位绑定与印记实例必须原样保留");

      // 腾出 1 个背包空位后再次卸下必须成功归位。
      execSql(db, "DELETE FROM character_inventory WHERE item_id='Filler_B'");
      Phase8GameplayRouter.unequipImprinting(db, CHAR_ID, 0);
      require(
          queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101") == 0
              && queryInt(db, "SELECT slot_index FROM character_inventory WHERE id=" + boundId)
                  == 1
              && queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId) == 0,
          "腾出背包空位后卸下受损印记应落入 1 号槽位");
    }
  }

  private static void verifyDamagedUnequipMergesIntoBagStack(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db, 10);
      insertImprintingRow(db, 0, 4001L, "Imp_Probe3", 2, 0);
      Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Probe3", 0);
      long boundId = queryBoundInstanceId(db, 0);

      triggerSnapshotStaleClear(db, 1);
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundId) == 0,
          "合并场景前置：snapshot() 后印记 equipped=0");

      Phase8GameplayRouter.unequipImprinting(db, CHAR_ID, 0);
      require(
          queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101") == 0,
          "卸下合并后 p8_imprinting_slot 应清空");
      require(
          queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE id=" + boundId) == 0,
          "独立穿戴实例合并入现有堆叠后应被清理");
      require(
          queryInt(
                  db,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=101 AND item_id='Imp_Probe3' AND tab=3"
                      + " AND slot_index>=0 AND equipped=0")
              == 2,
          "卸下合并后背包堆叠数量应恢复为 2");
    }
  }

  private static void triggerSnapshotStaleClear(Database db, int round) throws Exception {
    execSql(
        db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "enhance_level) VALUES(101,0,-1,"
            + (9000 + round)
            + ",0,'Orphan_Trigger_"
            + round
            + "',0,'LOW',100.0,1,1,0,0)");
    new EquipmentDao(db, "").snapshot(CHAR_ID);
  }

  private static void insertImprintingRow(
      Database db, int slotIndex, long serial, String itemId, int stackCount, int grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
                    + "tab,enhance_level) VALUES(?,?,?,?,0,?,0,'LOW',100.0,?,0,3,?)")) {
      ps.setLong(1, CHAR_ID);
      ps.setInt(2, SlotKey.of(slotIndex));
      ps.setInt(3, slotIndex);
      ps.setLong(4, serial);
      ps.setString(5, itemId);
      ps.setInt(6, stackCount);
      ps.setInt(7, grade);
      ps.executeUpdate();
    }
  }

  private static void seedBaseSchema(Database db, int tabCapacity) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1, delete_at TEXT)");
      st.execute("INSERT INTO game_character(id, level, delete_at) VALUES(101, 1, NULL)");
      st.execute(
          "CREATE TABLE character_equipment("
              + "character_id INTEGER NOT NULL,"
              + "slot TEXT NOT NULL,"
              + "equip_id INTEGER NOT NULL,"
              + "instance_id INTEGER,"
              + "PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL DEFAULT 0,"
              + "slot_index INTEGER NOT NULL DEFAULT 0,"
              + "item_serial INTEGER NOT NULL DEFAULT 0,"
              + "item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL DEFAULT 0,"
              + "grade TEXT,"
              + "durability REAL NOT NULL DEFAULT 100.0,"
              + "stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 0,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER,"
              + " src_file TEXT)");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
      st.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES(1,"
              + tabCapacity
              + ",0,'GeneralInfo_CN.xml')");
      st.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL_TAB',3,'ROLE')");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, MaxStackCount INTEGER,"
              + " Grade TEXT, EquipInfo_MaxDurability REAL)");
      st.execute(
          "INSERT INTO ItemInfo VALUES"
              + "(101,'Imp_Probe3',99,'LOW',100.0),"
              + "(102,'Imp_Other',99,'LOW',100.0),"
              + "(103,'Filler_A',1,'LOW',100.0),"
              + "(104,'Filler_B',1,'LOW',100.0)");
      st.execute("CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
      st.execute(
          "INSERT INTO ImprintingInfo VALUES('Imp_Probe3',''), ('Imp_Other','')");
      st.execute(
          "CREATE TABLE item_detail("
              + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT, grade TEXT)");
    }
  }

  private static long queryBoundInstanceId(Database db, int slotType) throws Exception {
    long id =
        queryLong(
            db,
            "SELECT instance_id FROM p8_imprinting_slot"
                + " WHERE character_id=101 AND slot_type="
                + slotType);
    require(id > 0L, "p8_imprinting_slot 应存在有效 instance_id");
    return id;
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

  private static void expectIllegalArgument(ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("预期抛出 IllegalArgumentException: " + message);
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
