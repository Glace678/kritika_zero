// 【模块职责】回归验证 EquipmentDao.snapshot() 归一化保留已穿戴印记的 equipped=1 标记并正常清理孤立行。
// 【上游入口与下游输出】独立运行于临时 SQLite 测试库，覆盖 Phase8GameplayRouter 印记穿戴/替换/卸下/分解/合成与 EquipmentDao.snapshot()。
// 【线程模型与不变量】单线程隔离库执行；不修改真实存档，不依赖外部资产目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 EquipmentLoadoutSnapshot.normalizeIfNeeded() 后必须运行本测试确认全部场景通过。

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.feature.Phase8GameplayRouter;

public final class Loop15ImprintingSnapshotRegression {
  private static final long CHAR_ID = 101L;

  private Loop15ImprintingSnapshotRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("loop15-imprinting-snapshot-");
    try {
      verifyImprintingPreservedAcrossSnapshots(tempDir.resolve("imprinting-snapshot.db"));
      verifyOrphanEquippedStillCleared(tempDir.resolve("orphan-cleanup.db"));
      verifyMinimalDbWithoutImprintingTable(tempDir.resolve("minimal-no-p8.db"));
      System.out.println("PASS: Loop15ImprintingSnapshotRegression (all scenarios passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyImprintingPreservedAcrossSnapshots(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
                + "enhance_level) VALUES"
                + "(101,0,0,1001,0,'Imp_Small_A',0,'LOW',100.0,1,0,3,0),"
                + "(101,1,1,1002,0,'Imp_Small_B',0,'LOW',100.0,1,0,3,0)");
      }

      int slot = Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Small_A", 0);
      require(slot == 0, "穿戴小印记 Imp_Small_A 应落入 0 号槽位");
      long boundInstanceId =
          queryLong(
              db,
              "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=101 AND slot_type=0");
      require(boundInstanceId > 0L, "p8_imprinting_slot 应绑定有效的 instance_id");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundInstanceId) == 1,
          "穿戴后印记实例 equipped 应为 1");

      // 安装防误写触发器，验证常规 snapshot() 不触发对 character_inventory 的写事务。
      execSql(
          db,
          "CREATE TRIGGER block_inv_update BEFORE UPDATE ON character_inventory"
              + " BEGIN SELECT RAISE(ABORT, 'unexpected inventory write during snapshot'); END");
      EquipmentDao dao = new EquipmentDao(db, "");
      dao.snapshot(CHAR_ID);
      dao.snapshot(CHAR_ID);
      new EquipmentDao(db, "").snapshot(CHAR_ID);
      execSql(db, "DROP TRIGGER block_inv_update");

      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + boundInstanceId) == 1,
          "连续调用 EquipmentDao.snapshot() 后已穿戴印记 equipped 必须保持为 1");

      verifyEquippedCannotBeConsumed(db);
      verifyReplaceAndUnequipAfterSnapshot(db, dao, boundInstanceId);
    }
  }

  private static void verifyEquippedCannotBeConsumed(Database db) throws Exception {
    Phase8GameplayRouter.updateImprintingCoins(db, CHAR_ID, 100);
    expectIllegalArgument(
        () -> Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, "Imp_Small_A", 0, 1),
        "已穿戴印记不得被 consumeUnequippedItems() 选中分解");
    expectIllegalArgument(
        () -> Phase8GameplayRouter.composeImprinting(db, CHAR_ID, "Imp_Small_A", 1, 1),
        "已穿戴印记不得被 consumeUnequippedItems() 选中合成");
  }

  private static void verifyReplaceAndUnequipAfterSnapshot(
      Database db, EquipmentDao dao, long firstInstanceId) throws Exception {
    int replacedSlot = Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Small_B", 0);
    require(replacedSlot == 0, "snapshot() 后印记槽位应可正常替换为 Imp_Small_B");
    require(
        queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + firstInstanceId) == 0,
        "替换后旧印记实例应归还背包且 equipped=0");

    long secondInstanceId =
        queryLong(
            db,
            "SELECT instance_id FROM p8_imprinting_slot WHERE character_id=101 AND slot_type=0");
    require(secondInstanceId > 0L && secondInstanceId != firstInstanceId, "替换后应绑定新印记实例");
    require(
        queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + secondInstanceId) == 1,
        "替换后的新印记实例 equipped 应为 1");

    dao.snapshot(CHAR_ID);
    require(
        queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + secondInstanceId) == 1,
        "替换后再次调用 snapshot() 新印记实例 equipped 仍应为 1");

    Phase8GameplayRouter.unequipImprinting(db, CHAR_ID, 0);
    require(
        queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101") == 0,
        "卸下后 p8_imprinting_slot 应清空");
    require(
        queryInt(db, "SELECT equipped FROM character_inventory WHERE id=" + secondInstanceId) == 0,
        "卸下后印记实例应归还背包且 equipped=0");
  }

  private static void verifyOrphanEquippedStillCleared(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS p8_imprinting_slot("
                + "character_id INTEGER NOT NULL,"
                + "slot_type INTEGER NOT NULL,"
                + "imprinting_id TEXT NOT NULL,"
                + "imprinting_grade INTEGER NOT NULL,"
                + "instance_id INTEGER,"
                + "PRIMARY KEY(character_id, slot_type))");
        // 历史遗留的 instance_id IS NULL 行不得误放行未绑定的孤立穿戴行。
        st.execute(
            "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade,"
                + "instance_id) VALUES(101,1,'Imp_Legacy',0,NULL)");
        st.execute(
            "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
                + "enhance_level) VALUES"
                + "(501,101,0,-1,2001,0,'Orphan_Item',0,'LOW',100.0,1,1,0,0)");
      }

      new EquipmentDao(db, "").snapshot(CHAR_ID);
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=501") == 0,
          "未绑定至 character_equipment/p3_worn/p8_imprinting_slot 的孤立 equipped=1 行应被清理为 0");
    }
  }

  private static void verifyMinimalDbWithoutImprintingTable(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      execSql(
          db,
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES"
              + "(601,101,0,-1,3001,0,'Minimal_Orphan',0,'LOW',100.0,1,1,0,0)");

      new EquipmentDao(db, "").snapshot(CHAR_ID);
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE id=601") == 0,
          "未建 p8_imprinting_slot 表的精简库调用 snapshot() 应正常跳过并清理孤立行");
    }
  }

  private static void seedBaseSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY, delete_at TEXT)");
      st.execute("INSERT INTO game_character(id, delete_at) VALUES(101, NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_equipment("
              + "character_id INTEGER NOT NULL,"
              + "slot TEXT NOT NULL,"
              + "equip_id INTEGER NOT NULL,"
              + "instance_id INTEGER,"
              + "PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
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
          "CREATE TABLE IF NOT EXISTS ImprintingInfo("
              + "Id TEXT PRIMARY KEY, BigImprintingTag TEXT)");
      st.execute(
          "INSERT INTO ImprintingInfo(Id, BigImprintingTag) VALUES"
              + "('Imp_Small_A', ''), ('Imp_Small_B', '')");
    }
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
