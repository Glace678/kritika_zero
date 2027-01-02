// 【模块职责】回归验证 ImprintingInventory 全写路径接入 StockIdentity.owned 跨表托管唯一性校验与整事务回滚。
// 【上游入口与下游输出】独立运行于临时 SQLite 测试库，覆盖分解、合成、穿戴、卸下归还与并堆路径及对照组正常流程。
// 【线程模型与不变量】单线程隔离库执行；任一跨表托管或重复序列号冲突均抛出 BusinessRejectionException 且数据库零变更。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 ImprintingInventory 或 ImprintingStore 后运行 java -ea org.jfzr.hardening.ImprintingStockIdentityCustodyTest。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.util.SlotKey;

public final class ImprintingStockIdentityCustodyTest {
  private static final long CHAR_ID = 101L;
  private static final long CONFLICT_UID = 0x00000002_00008801L;

  private ImprintingStockIdentityCustodyTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("imprinting-stock-identity-");
    try {
      verifyCase1AAuctionEscrowDisassembleRejected(tempDir.resolve("case1a-auction.db"));
      verifyCase1BMailAttachmentComposeRejected(tempDir.resolve("case1b-mail.db"));
      verifyCase1CTradeEscrowEquipRejected(tempDir.resolve("case1c-trade.db"));
      verifyCase1DDuplicateSerialDisassembleRejected(tempDir.resolve("case1d-dup-serial.db"));
      verifyMergeTargetConflictRejectedAndRolledBack(tempDir.resolve("merge-conflict.db"));
      verifyCleanSingleCustodyLifecycleAndMinimalFixture(tempDir.resolve("clean-and-minimal.db"));
      System.out.println("PASS: ImprintingStockIdentityCustodyTest (all 6 scenarios passed)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyCase1AAuctionEscrowDisassembleRejected(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      insertImprintingRow(db, 0, CONFLICT_UID, "Imp_Test", 2, 0);
      execSql(
          db,
          "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)",
          "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(1, " + CONFLICT_UID + ")");
      Phase8GameplayRouter.updateImprintingCoins(db, CHAR_ID, 50);

      expectCustodyRejected(
          () -> Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, "Imp_Test", 0, 1),
          "Case 1A: 拍卖托管中的印记不得被分解");

      require(
          queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=101 AND slot_index=0")
              == 2,
          "Case 1A: 拒绝分解后库存堆叠数量不得变更");
      require(
          queryInt(db, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=101") == 50,
          "Case 1A: 拒绝分解后刻印币钱包不得变更");
    }
  }

  private static void verifyCase1BMailAttachmentComposeRejected(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      long cleanUid = 0x00000002_00009001L;
      insertImprintingRow(db, 0, cleanUid, "Imp_Test", 1, 0);
      insertImprintingRow(db, 1, CONFLICT_UID, "Imp_Test", 1, 0);
      execSql(
          db,
          "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)",
          "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', "
              + CONFLICT_UID
              + ")");
      Phase8GameplayRouter.updateImprintingCoins(db, CHAR_ID, 100);

      expectCustodyRejected(
          () -> Phase8GameplayRouter.composeImprinting(db, CHAR_ID, "Imp_Test", 1, 1),
          "Case 1B: 邮件附件 HELD 托管冲突印记参与合成必须整事务回滚");

      require(
          queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=101 AND tab=3")
              == 2,
          "Case 1B: 多堆叠合成回滚后合法堆叠与冲突堆叠均须原样保留");
      require(
          queryInt(
                  db,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=101 AND tab=3 AND enhance_level=0")
              == 2,
          "Case 1B: 合成回滚后 0 阶材料总数应保持为 2");
      require(
          queryInt(
                  db,
                  "SELECT COUNT(*) FROM character_inventory"
                      + " WHERE character_id=101 AND tab=3 AND enhance_level=1")
              == 0,
          "Case 1B: 合成回滚后不得铸造新 1 阶印记");
      require(
          queryInt(db, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=101") == 100,
          "Case 1B: 合成回滚后刻印币不得扣减");
    }
  }

  private static void verifyCase1CTradeEscrowEquipRejected(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      long multiUid = 0x00000002_00008802L;
      insertImprintingRow(db, 0, CONFLICT_UID, "Imp_Test", 1, 0);
      insertImprintingRow(db, 1, multiUid, "Imp_Other", 3, 0);
      execSql(
          db,
          "CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)",
          "INSERT INTO trade_escrow_items(escrow_id, state, item_uid) VALUES"
              + "(1, 'HELD', "
              + CONFLICT_UID
              + "),(2, 'HELD', "
              + multiUid
              + ")");

      expectCustodyRejected(
          () -> Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Test", 0),
          "Case 1C: 交易托管中的单堆叠印记不得被穿戴");
      expectCustodyRejected(
          () -> Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Other", 0),
          "Case 1C: 交易托管中的多堆叠印记不得被拆分穿戴");

      require(
          queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101") == 0,
          "Case 1C: 拒绝穿戴后不得写入 p8_imprinting_slot");
      require(
          queryInt(db, "SELECT equipped FROM character_inventory WHERE character_id=101 AND slot_index=0")
              == 0,
          "Case 1C: 单堆叠印记 equipped 应保持为 0");
      require(
          queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=101 AND slot_index=1")
              == 3,
          "Case 1C: 多堆叠印记 stack_count 应保持为 3");
      require(
          queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=101 AND equipped=1")
              == 0,
          "Case 1C: 不得残留独立穿戴实例");
    }
  }

  private static void verifyCase1DDuplicateSerialDisassembleRejected(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      insertImprintingRow(db, 0, CONFLICT_UID, "Imp_Test", 1, 0);
      insertImprintingRow(db, 1, CONFLICT_UID, "Imp_Test", 1, 0);
      Phase8GameplayRouter.updateImprintingCoins(db, CHAR_ID, 20);

      expectCustodyRejected(
          () -> Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, "Imp_Test", 0, 1),
          "Case 1D: 背包重复 item_serial 冲突印记不得被分解");

      require(
          queryInt(db, "SELECT COUNT(*) FROM character_inventory WHERE character_id=101 AND tab=3")
              == 2,
          "Case 1D: 拒绝分解后两条重复序列号记录均须保持不变");
      require(
          queryInt(db, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=101") == 20,
          "Case 1D: 拒绝分解后刻印币不得增加");
    }
  }

  private static void verifyMergeTargetConflictRejectedAndRolledBack(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      long cleanEquipUid = 0x00000002_0000A001L;
      long cleanMatUid = 0x00000002_0000A002L;
      long conflictBagUid = 0x00000002_0000A003L;
      insertImprintingRow(db, 0, cleanEquipUid, "Imp_Test", 1, 0);
      Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Test", 0);

      // 背包存在一个处于拍卖托管的同名同阶堆叠：卸下归还尝试并堆必须拒绝并回滚槽位删除。
      insertImprintingRow(db, 1, conflictBagUid, "Imp_Test", 1, 0);
      execSql(
          db,
          "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)",
          "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(1, " + conflictBagUid + ")");

      expectCustodyRejected(
          () -> Phase8GameplayRouter.unequipImprinting(db, CHAR_ID, 0),
          "卸下归还并入非唯一托管目标堆叠必须被拒绝");
      require(
          queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101 AND slot_type=0")
              == 1,
          "并堆拒绝回滚后 p8_imprinting_slot 绑定必须保留");
      require(
          queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=101 AND slot_index=1")
              == 1,
          "并堆拒绝回滚后冲突堆叠数量不得被污染");

      // 合成产物的目标堆叠处于托管冲突时，fillExistingStacks 也必须拒绝并回滚材料扣减与币扣减。
      long conflictGrade1Uid = 0x00000002_0000A004L;
      insertImprintingRow(db, 2, cleanMatUid, "Imp_Other", 2, 0);
      insertImprintingRow(db, 3, conflictGrade1Uid, "Imp_Other", 1, 1);
      execSql(
          db,
          "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(2, " + conflictGrade1Uid + ")");
      Phase8GameplayRouter.updateImprintingCoins(db, CHAR_ID, 80);

      expectCustodyRejected(
          () -> Phase8GameplayRouter.composeImprinting(db, CHAR_ID, "Imp_Other", 1, 1),
          "合成结果并入非唯一托管目标堆叠必须拒绝并整事务回滚");
      require(
          queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=101 AND slot_index=2")
              == 2,
          "合成并堆回滚后 0 阶材料不得被扣减");
      require(
          queryInt(db, "SELECT stack_count FROM character_inventory WHERE character_id=101 AND slot_index=3")
              == 1,
          "合成并堆回滚后 1 阶冲突目标堆叠不得被污染");
      require(
          queryInt(db, "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=101") == 80,
          "合成并堆回滚后刻印币不得被扣减");
    }
  }

  private static void verifyCleanSingleCustodyLifecycleAndMinimalFixture(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      execSql(
          db,
          "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)",
          "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)",
          "CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      long cleanUid1 = 0x00000002_0000B001L;
      long cleanUid2 = 0x00000002_0000B002L;
      insertImprintingRow(db, 0, cleanUid1, "Imp_Test", 3, 0);
      insertImprintingRow(db, 1, cleanUid2, "Imp_Other", 1, 0);
      Phase8GameplayRouter.updateImprintingCoins(db, CHAR_ID, 100);

      // 穿戴 -> 卸下 -> 合成 -> 分解全链路正常通过
      int slot = Phase8GameplayRouter.equipImprinting(db, CHAR_ID, 0, "Imp_Test", 0);
      require(slot == 0, "对照组：干净印记穿戴应落入 0 号槽位");
      Phase8GameplayRouter.unequipImprinting(db, CHAR_ID, 0);
      require(
          queryInt(db, "SELECT COUNT(*) FROM p8_imprinting_slot WHERE character_id=101") == 0,
          "对照组：卸下后槽位应清空");
      require(
          queryInt(
                  db,
                  "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory"
                      + " WHERE character_id=101 AND item_id='Imp_Test' AND tab=3")
              == 3,
          "对照组：卸下合并后堆叠应恢复为 3");

      int coinsAfterCompose = Phase8GameplayRouter.composeImprinting(db, CHAR_ID, "Imp_Test", 1, 1);
      require(coinsAfterCompose == 80, "对照组：合成 1 个 1 阶印记应扣 20 币，实际=" + coinsAfterCompose);
      int coinsAfterDisasm = Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, "Imp_Other", 0, 1);
      require(coinsAfterDisasm == 81, "对照组：分解 1 个干净印记应得 1 币，实际=" + coinsAfterDisasm);
    }

    // 精简夹具兼容验证：character_inventory 缺少 item_serial_hi 时跳过 StockIdentity.owned 正常通过。
    Path minimalPath = dbPath.resolveSibling("minimal-no-identity.db");
    try (Database db = new Database(minimalPath.toString())) {
      execSql(
          db,
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, delete_at TEXT)",
          "INSERT INTO game_character VALUES(101, NULL)",
          "CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)",
          "INSERT INTO ImprintingInfo VALUES('Imp_Min', '')",
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL DEFAULT 0,"
              + "slot_index INTEGER NOT NULL DEFAULT 0,"
              + "item_id TEXT NOT NULL,"
              + "item_row_id INTEGER NOT NULL DEFAULT 0,"
              + "grade TEXT,"
              + "durability REAL NOT NULL DEFAULT 100.0,"
              + "stack_count INTEGER NOT NULL DEFAULT 1,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "tab INTEGER NOT NULL DEFAULT 3,"
              + "enhance_level INTEGER NOT NULL DEFAULT 0)",
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_id,stack_count,equipped,tab,enhance_level)"
              + " VALUES(101,0,0,'Imp_Min',1,0,3,0)");
      int coins = Phase8GameplayRouter.disassembleImprinting(db, CHAR_ID, "Imp_Min", 0, 1);
      require(coins == 1, "精简夹具缺少身份列时分解应兼容成功");
    }
  }

  private static void seedBaseSchema(Database db) throws Exception {
    execSql(
        db,
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INTEGER NOT NULL DEFAULT 1, delete_at TEXT)",
        "INSERT INTO game_character(id, level, delete_at) VALUES(101, 1, NULL)",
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
            + "enhance_level INTEGER NOT NULL DEFAULT 0)",
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, MaxStackCount INTEGER, Grade TEXT, EquipInfo_MaxDurability REAL)",
        "INSERT INTO ItemInfo VALUES(101,'Imp_Test',99,'LOW',100.0),(102,'Imp_Other',99,'LOW',100.0)",
        "CREATE TABLE ImprintingInfo(Id TEXT PRIMARY KEY, BigImprintingTag TEXT)",
        "INSERT INTO ImprintingInfo VALUES('Imp_Test',''),('Imp_Other','')",
        "CREATE TABLE p8_imprinting_slot("
            + "character_id INTEGER NOT NULL,"
            + "slot_type INTEGER NOT NULL,"
            + "imprinting_id TEXT NOT NULL,"
            + "imprinting_grade INTEGER NOT NULL,"
            + "instance_id INTEGER,"
            + "PRIMARY KEY(character_id, slot_type))");
  }

  private static void insertImprintingRow(
      Database db, int slotIndex, long uid, String itemId, int stackCount, int grade)
      throws Exception {
    long serialLo = uid & 0xFFFFFFFFL;
    long serialHi = uid >>> 32;
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                    + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,"
                    + "tab,enhance_level) VALUES(?,?,?,?,?,?,0,'LOW',100.0,?,0,3,?)")) {
      ps.setLong(1, CHAR_ID);
      ps.setInt(2, SlotKey.of(slotIndex));
      ps.setInt(3, slotIndex);
      ps.setLong(4, serialLo);
      ps.setLong(5, serialHi);
      ps.setString(6, itemId);
      ps.setInt(7, stackCount);
      ps.setInt(8, grade);
      ps.executeUpdate();
    }
  }

  private static void execSql(Database db, String... statements) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static int queryInt(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      require(rs.next(), "查询无结果: " + sql);
      return rs.getInt(1);
    }
  }

  private static void expectCustodyRejected(ThrowingRunnable action, String message)
      throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      require(
          expected.getMessage() != null
              && expected.getMessage().contains("Non-unique or absent stock identity"),
          "拒绝消息不匹配: " + expected.getMessage());
      return;
    }
    throw new AssertionError("预期抛出 BusinessRejectionException: " + message);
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
