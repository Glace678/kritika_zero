/* 【模块职责】验证 StockIdentity 存在性感知的 7 表统一 UID 持有计数、冷库兼容及已释放记录免误报。
 * 【上游入口与下游输出】直接驱动 StockIdentity.owned/verify/countActiveCustody，覆盖冷库与全部 7 张活跃托管表。
 * 【线程模型与不变量】每组用例使用独立 SQLite 内存库；活跃重复持有必抛 BusinessRejectionException，缺必需表必抛 SQLException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增托管表时同步扩充本测试的冲突用例与已释放状态免误报用例。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;

public final class L135StockIdentityCustodyTest {
  private static final long OWNER_ID = 101L;
  private static final long BASE_UID = 0x00000003_80001234L;
  private static int checks;

  private L135StockIdentityCustodyTest() {}

  public static void main(String[] args) throws Exception {
    testColdDbOwnedWithoutOptionalTables();
    testMissingCharacterInventoryThrowsSqlException();
    testDuplicateCustodyRejectedAcrossAllSixExternalTables();
    testSingleCustodyInExternalTableAndAbsentZeroCheck();
    testReleasedRecordsDoNotTriggerFalsePositive();
    testArchiveExclusionSemanticsAndActiveConflictRejection();
    testInvalidExcludedTableRejectedWithIllegalArgument();
    testBatchFullStackSaleSucceedsAndRejectsMailEscrowConflict();
    System.out.println("PASS L135StockIdentityCustodyTest checks=" + checks);
  }

  private static void testColdDbOwnedWithoutOptionalTables() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      long serialHi = BASE_UID >>> 32;
      long serialLo = BASE_UID & 0xFFFFFFFFL;
      insertInventoryRow(conn, 10L, OWNER_ID, serialLo, serialHi, "Blade_A", 1);
      insertInventoryRow(conn, 20L, OWNER_ID, 0L, 0L, "Legacy_Blade", 1);

      check(!StockIdentity.table(conn, "economy_auction_escrow"), "冷库不应存在 economy_auction_escrow");
      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 1L, "冷库活跃持有计数应为 1");
      check(StockIdentity.owned(conn, OWNER_ID, 10L) == BASE_UID, "冷库 owned 应返回完整 64 位 UID");
      StockIdentity.verify(conn, BASE_UID, 1);
      checks++;

      check(StockIdentity.owned(conn, OWNER_ID, 20L) == 20L, "零序列旧行应回退为行号 ID");
      check(StockIdentity.countActiveCustody(conn, 999999L) == 0L, "未持有 UID 计数应为 0");
      expectRejected(() -> StockIdentity.verify(conn, 0L, 0), "UID=0 必须被拒绝");
    }
  }

  private static void testMissingCharacterInventoryThrowsSqlException() throws Exception {
    try (Connection conn = openMemoryDb()) {
      boolean threwSql = false;
      try {
        StockIdentity.countActiveCustody(conn, 1001L);
      } catch (SQLException expected) {
        threwSql = expected.getMessage().contains("character_inventory");
      }
      check(threwSql, "缺少 character_inventory 时必须抛出 SQLException");
    }
  }

  private static void testDuplicateCustodyRejectedAcrossAllSixExternalTables() throws Exception {
    long serialHi = BASE_UID >>> 32;
    long serialLo = BASE_UID & 0xFFFFFFFFL;

    verifyDuplicateRejection("economy_auction_escrow", conn -> {
      exec(conn, "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
      exec(conn, "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(1, " + BASE_UID + ")");
    });
    verifyDuplicateRejection("auction_listings", conn -> {
      exec(conn, "CREATE TABLE auction_listings(listing_id INTEGER PRIMARY KEY, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      exec(conn, "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES(1, 'ACTIVE', " + BASE_UID + ")");
    });
    verifyDuplicateRejection("mail_attachments", conn -> {
      exec(conn, "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', " + BASE_UID + ")");
    });
    verifyDuplicateRejection("trade_escrow_items", conn -> {
      exec(conn, "CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      exec(conn, "INSERT INTO trade_escrow_items(escrow_id, state, item_uid) VALUES(1, 'HELD', " + BASE_UID + ")");
    });
    verifyDuplicateRejection("p14_salvage_recovery", conn -> {
      exec(conn, "CREATE TABLE p14_salvage_recovery(ticket INTEGER PRIMARY KEY, item_serial INTEGER NOT NULL, item_serial_hi INTEGER)");
      exec(conn, "INSERT INTO p14_salvage_recovery(ticket, item_serial, item_serial_hi) VALUES(1, "
          + serialLo + ", " + serialHi + ")");
    });
    verifyDuplicateRejection("track2_merchant_sale", conn -> {
      exec(conn, "CREATE TABLE track2_merchant_sale(id INTEGER PRIMARY KEY, was_full INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL)");
      exec(conn, "INSERT INTO track2_merchant_sale(id, was_full, serial_lo, serial_hi) VALUES(1, 1, "
          + serialLo + ", " + serialHi + ")");
    });
  }

  private static void verifyDuplicateRejection(String tableName, SqlSetup setup) throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      insertInventoryRow(conn, 10L, OWNER_ID, BASE_UID & 0xFFFFFFFFL, BASE_UID >>> 32, "Blade_Dup", 1);
      setup.apply(conn);

      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 2L,
          "与 " + tableName + " 同时持有时计数应为 2");
      expectRejected(() -> StockIdentity.owned(conn, OWNER_ID, 10L),
          "与 " + tableName + " 冲突时 owned 必须抛出 BusinessRejectionException");
      expectRejected(() -> StockIdentity.verify(conn, BASE_UID, 1),
          "与 " + tableName + " 冲突时 verify(1) 必须抛出 BusinessRejectionException");
    }
  }

  private static void testSingleCustodyInExternalTableAndAbsentZeroCheck() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      long mailUid = 0x00000005_0000ABCDL;
      exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', " + mailUid + ")");

      check(StockIdentity.countActiveCustody(conn, mailUid) == 1L, "仅邮件托管活跃时计数应为 1");
      StockIdentity.verify(conn, mailUid, 1);
      checks++;
      expectRejected(() -> StockIdentity.verify(conn, mailUid, 0),
          "仅邮件托管活跃时 verify(0) 必须拒绝");
    }
  }

  private static void testReleasedRecordsDoNotTriggerFalsePositive() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      long serialHi = BASE_UID >>> 32;
      long serialLo = BASE_UID & 0xFFFFFFFFL;
      insertInventoryRow(conn, 30L, OWNER_ID, serialLo, serialHi, "Blade_Clean", 1);

      exec(conn, "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES"
          + "(1, 'SOLD', " + BASE_UID + "),"
          + "(2, 'CANCELLED', " + BASE_UID + "),"
          + "(3, 'EXPIRED', " + BASE_UID + ")");
      exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES"
          + "(1, 'CLAIMED', " + BASE_UID + "),"
          + "(2, 'RETURNED', " + BASE_UID + ")");
      exec(conn, "INSERT INTO trade_escrow_items(escrow_id, state, item_uid) VALUES"
          + "(1, 'SETTLED', " + BASE_UID + "),"
          + "(2, 'RETURNED', " + BASE_UID + ")");
      exec(conn, "INSERT INTO track2_merchant_sale(id, was_full, serial_lo, serial_hi) VALUES"
          + "(1, 0, " + serialLo + ", " + serialHi + ")");

      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 1L, "已释放历史记录不应计入活跃持有");
      check(StockIdentity.owned(conn, OWNER_ID, 30L) == BASE_UID, "存在已释放记录时 owned 应正常返回 UID");
      StockIdentity.verify(conn, BASE_UID, 1);
      checks++;
    }
  }

  private static void testArchiveExclusionSemanticsAndActiveConflictRejection() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      long serialHi = BASE_UID >>> 32;
      long serialLo = BASE_UID & 0xFFFFFFFFL;
      exec(conn, "INSERT INTO p14_salvage_recovery(ticket, item_serial, item_serial_hi) VALUES(1, "
          + serialLo + ", " + serialHi + ")");
      exec(conn, "INSERT INTO track2_merchant_sale(id, was_full, serial_lo, serial_hi) VALUES(1, 1, "
          + serialLo + ", " + serialHi + ")");

      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 2L,
          "全量 7 表计数仍应包含两张归档表");
      check(StockIdentity.countActiveCustodyExcluding(
          conn, BASE_UID, StockIdentity.ARCHIVE_TABLES) == 0L,
          "排除两张归档表后背包及活跃托管计数应为 0");
      StockIdentity.verifyExcluding(conn, BASE_UID, 0, StockIdentity.ARCHIVE_TABLES);
      checks++;
      StockIdentity.assertBagStack(
          conn, OWNER_ID, BASE_UID, "Blade_Archived", 0, StockIdentity.ARCHIVE_TABLES);
      checks++;

      insertInventoryRow(conn, 40L, OWNER_ID, serialLo, serialHi, "Blade_Restored", 1);
      StockIdentity.assertBagStack(
          conn, OWNER_ID, BASE_UID, "Blade_Restored", 1, StockIdentity.ARCHIVE_TABLES);
      checks++;

      exec(conn, "DELETE FROM track2_merchant_sale WHERE id = 1");
      StockIdentity.assertBagStack(
          conn, OWNER_ID, BASE_UID, "Blade_Restored", 1, Set.of(StockIdentity.SALVAGE_RECOVERY_TABLE));
      checks++;

      exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', " + BASE_UID + ")");
      check(StockIdentity.countActiveCustodyExcluding(
          conn, BASE_UID, StockIdentity.ARCHIVE_TABLES) == 2L,
          "排除归档表时邮件活跃托管仍必须计入冲突");
      expectRejected(
          () -> StockIdentity.verifyExcluding(conn, BASE_UID, 1, StockIdentity.ARCHIVE_TABLES),
          "排除归档表时邮件活跃托管冲突必须拒绝");
      expectRejected(
          () -> StockIdentity.assertBagStack(
              conn, OWNER_ID, BASE_UID, "Blade_Restored", 1, StockIdentity.ARCHIVE_TABLES),
          "排除归档表时 assertBagStack 遇到邮件活跃托管冲突必须拒绝");
    }
  }

  private static void testInvalidExcludedTableRejectedWithIllegalArgument() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      expectIllegalArgument(
          () -> StockIdentity.countActiveCustodyExcluding(conn, BASE_UID, null),
          "排除集合为 null 必须抛出 IllegalArgumentException");
      var nullElement = new HashSet<String>();
      nullElement.add(null);
      expectIllegalArgument(
          () -> StockIdentity.verifyExcluding(conn, BASE_UID, 0, nullElement),
          "排除集合包含 null 元素必须抛出 IllegalArgumentException");
      for (String forbidden : new String[] {
          "character_inventory",
          "economy_auction_escrow",
          "auction_listings",
          "mail_attachments",
          "trade_escrow_items",
          "unknown_table"
      }) {
        expectIllegalArgument(
            () -> StockIdentity.countActiveCustodyExcluding(conn, BASE_UID, Set.of(forbidden)),
            "禁止排除非归档表: " + forbidden);
        expectIllegalArgument(
            () -> StockIdentity.verifyExcluding(conn, BASE_UID, 0, Set.of(forbidden)),
            "verifyExcluding 禁止排除非归档表: " + forbidden);
        expectIllegalArgument(
            () -> StockIdentity.assertBagStack(conn, OWNER_ID, BASE_UID, "Blade", 0, Set.of(forbidden)),
            "assertBagStack 禁止排除非归档表: " + forbidden);
      }
    }
  }

  private static void testBatchFullStackSaleSucceedsAndRejectsMailEscrowConflict() throws Exception {
    Path dir = Files.createTempDirectory("l135-batch-sell-");
    try {
      Path cleanDbPath = dir.resolve("clean.db");
      try (Database db = openBatchSellDb(cleanDbPath, false)) {
        var result = P12TownConvenienceService.sellInventoryItemsAtomic(
            new P12WaveStateDao(db),
            1,
            List.of(new P12StockSaveBridge.SellItemRequest(0, 0, 1)),
            "Gilbert",
            true);
        check(result.applied() && result.primaryId() == 1200L && result.secondaryValue() == 2200L,
            "开启统一账本与回购表时批量整堆出售必须提交成功");
        try (Connection conn = db.open()) {
          check(queryLong(conn, "SELECT count(*) FROM character_inventory WHERE character_id=1") == 0L,
              "批量整堆出售后背包行应已删除");
          check(queryLong(conn, "SELECT count(*) FROM track2_merchant_sale WHERE was_full=1") == 1L,
              "批量整堆出售后应写入 track2_merchant_sale(was_full=1)");
          check(queryLong(conn, "SELECT count(*) FROM economy_double_entry_journal") == 4L,
              "批量整堆出售后应写入 4 条双录账本记录");
        }
      }

      Path conflictDbPath = dir.resolve("mail-conflict.db");
      try (Database db = openBatchSellDb(conflictDbPath, true)) {
        var result = P12TownConvenienceService.sellInventoryItemsAtomic(
            new P12WaveStateDao(db),
            1,
            List.of(new P12StockSaveBridge.SellItemRequest(0, 0, 1)),
            "Gilbert",
            true);
        check(result.outcome() == P12StockSaveBridge.Outcome.REJECTED,
            "同 UID 存在于 mail_attachments(state='HELD') 时批量整堆出售必须拒绝");
        try (Connection conn = db.open()) {
          check(queryLong(conn, "SELECT count(*) FROM character_inventory WHERE character_id=1") == 1L,
              "冲突拒绝后背包行必须回滚保留");
          check(queryLong(conn, "SELECT gold FROM game_character WHERE id=1") == 1000L,
              "冲突拒绝后金币必须回滚不变");
          check(queryLong(conn, "SELECT count(*) FROM track2_merchant_sale") == 0L,
              "冲突拒绝后回购表必须无残留记录");
        }
      }
    } finally {
      try (var stream = Files.list(dir)) {
        for (Path file : stream.toList()) {
          Files.deleteIfExists(file);
        }
      }
      Files.deleteIfExists(dir);
    }
  }

  private static Database openBatchSellDb(Path dbPath, boolean seedMailConflict) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    db.applySchema();
    try (Connection conn = db.open()) {
      new P12WaveStateDao(db).ensureSchema(conn);
      exec(conn, "INSERT INTO account(id, login, password_hash) VALUES(1, 'batch_sell_user', '')");
      exec(conn, "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, dia) "
          + "VALUES(1, 1, 0, 'BatchSeller', 0, 60, 1000, 0)");
      exec(conn, "CREATE TABLE IF NOT EXISTS ItemInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, SellPrice INTEGER, CanSellTotheShop TEXT, "
          + "EquipInfo_MaxDurability REAL DEFAULT 100.0, src_file TEXT DEFAULT 'Item.xml', "
          + "EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
      exec(conn, "INSERT INTO ItemInfo(row_id, Id, SellPrice, CanSellTotheShop) "
          + "VALUES(3, 'Blade_Batch', 1200, 'true')");
      exec(conn, "CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Shop_table TEXT, Shop_row_id INTEGER)");
      exec(conn, "CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, IsCanonical INTEGER NOT NULL DEFAULT 1)");
      exec(conn, "INSERT INTO ShopInfo(row_id, Id, IsCanonical) VALUES(1, 'Shop_Gilbert', 1)");
      exec(conn, "INSERT INTO FixedNpcInfo(row_id, Id, Shop_table, Shop_row_id) VALUES(1, 'Gilbert', 'ShopInfo', 1)");
      exec(conn, "CREATE TABLE IF NOT EXISTS equipment_instance_status("
          + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      exec(conn, "CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
          + "instance_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, misses INTEGER NOT NULL DEFAULT 0)");
      exec(conn, "CREATE TABLE IF NOT EXISTS track2_merchant_sale("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, vendor TEXT NOT NULL, "
          + "original_instance INTEGER NOT NULL, was_full INTEGER NOT NULL, "
          + "serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL, item_id TEXT NOT NULL, "
          + "item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, durability REAL NOT NULL, "
          + "amount INTEGER NOT NULL, enhance_level INTEGER NOT NULL, option_choice TEXT, "
          + "tab INTEGER NOT NULL, slot_index INTEGER NOT NULL, sold_for INTEGER NOT NULL, "
          + "misses INTEGER NOT NULL DEFAULT 0, sold_at INTEGER NOT NULL DEFAULT 0)");
      exec(conn, "CREATE TABLE IF NOT EXISTS track2_merchant_status("
          + "sale INTEGER NOT NULL, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      exec(conn, "CREATE TABLE IF NOT EXISTS track2_merchant_preview("
          + "sale INTEGER PRIMARY KEY, item BLOB NOT NULL)");
      exec(conn, "CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, "
          + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
          + "item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, "
          + "item_row_id INTEGER NOT NULL DEFAULT 0, grade TEXT NOT NULL DEFAULT 'RARE', "
          + "durability REAL NOT NULL DEFAULT 100.0, stack_count INTEGER NOT NULL, "
          + "equipped INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
          + "option_choice TEXT DEFAULT '', created_at TEXT NOT NULL DEFAULT '2026-01-01')");
      long serialHi = BASE_UID >>> 32;
      long serialLo = BASE_UID & 0xFFFFFFFFL;
      exec(conn, "INSERT INTO character_inventory("
          + "id, character_id, tab, slot_key, slot_index, item_serial, item_serial_hi, "
          + "item_id, item_row_id, grade, durability, stack_count, equipped, enhance_level) "
          + "VALUES(10, 1, 0, 0, 0, " + serialLo + ", " + serialHi
          + ", 'Blade_Batch', 3, 'RARE', 100.0, 1, 0, 0)");
      if (seedMailConflict) {
        exec(conn, "CREATE TABLE IF NOT EXISTS mail_attachments("
            + "attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
        exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', " + BASE_UID + ")");
      }
    }
    return db;
  }

  private static Connection openMemoryDb() throws SQLException {
    return DriverManager.getConnection("jdbc:sqlite::memory:");
  }

  private static void createCharacterInventory(Connection conn) throws SQLException {
    exec(conn, """
        CREATE TABLE character_inventory (
          id INTEGER PRIMARY KEY,
          character_id INTEGER NOT NULL,
          item_serial INTEGER NOT NULL,
          item_serial_hi INTEGER,
          item_id TEXT NOT NULL,
          stack_count INTEGER NOT NULL,
          slot_key INTEGER NOT NULL DEFAULT 0,
          tab INTEGER NOT NULL DEFAULT 0
        )
        """);
  }

  private static void createAllOptionalCustodyTables(Connection conn) throws SQLException {
    exec(conn, "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE auction_listings(listing_id INTEGER PRIMARY KEY, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE p14_salvage_recovery(ticket INTEGER PRIMARY KEY, item_serial INTEGER NOT NULL, item_serial_hi INTEGER)");
    exec(conn, "CREATE TABLE track2_merchant_sale(id INTEGER PRIMARY KEY, was_full INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL)");
  }

  private static void insertInventoryRow(
      Connection conn, long id, long owner, long serialLo, long serialHi, String itemId, int stackCount)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("""
        INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi, item_id, stack_count)
        VALUES(?, ?, ?, ?, ?, ?)
        """)) {
      ps.setLong(1, id);
      ps.setLong(2, owner);
      ps.setLong(3, serialLo);
      ps.setLong(4, serialHi);
      ps.setString(5, itemId);
      ps.setInt(6, stackCount);
      ps.executeUpdate();
    }
  }

  private static void exec(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void expectRejected(SqlAction action, String message) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      checks++;
      return;
    }
    throw new AssertionError(message);
  }

  private static void expectIllegalArgument(SqlAction action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      checks++;
      return;
    }
    throw new AssertionError(message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks++;
  }

  @FunctionalInterface
  private interface SqlSetup {
    void apply(Connection conn) throws SQLException;
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }
}
