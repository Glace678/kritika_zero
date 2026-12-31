/* 【模块职责】验证 StockIdentity 存在性感知的 7 表统一 UID 持有计数、冷库兼容及已释放记录免误报。
 * 【上游入口与下游输出】直接驱动 StockIdentity.owned/verify/countActiveCustody，覆盖冷库与全部 7 张活跃托管表。
 * 【线程模型与不变量】每组用例使用独立 SQLite 内存库；活跃重复持有必抛 BusinessRejectionException，缺必需表必抛 SQLException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增托管表时同步扩充本测试的冲突用例与已释放状态免误报用例。
 */

package org.jfzr.hardening;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;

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
    testAssertSoldToBuyBackCustodySemantics();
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

  private static void testAssertSoldToBuyBackCustodySemantics() throws Exception {
    long serialHi = BASE_UID >>> 32;
    long serialLo = BASE_UID & 0xFFFFFFFFL;

    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      exec(conn, "INSERT INTO track2_merchant_sale(id, owner, item_id, was_full, serial_lo, serial_hi) VALUES"
          + "(42, " + OWNER_ID + ", 'Blade_Sold', 1, " + serialLo + ", " + serialHi + ")");

      // Valid: empty bag, total active custody == 1, uniquely owned by ticket 42.
      StockIdentity.assertSoldToBuyBack(conn, OWNER_ID, BASE_UID, "Blade_Sold", 42L);
      checks++;

      // Ticket / owner / item / invalid arg mismatches must be rejected.
      expectRejected(() -> StockIdentity.assertSoldToBuyBack(conn, OWNER_ID, BASE_UID, "Blade_Sold", 99L),
          "不匹配 ticket 必须被拒绝");
      expectRejected(() -> StockIdentity.assertSoldToBuyBack(conn, OWNER_ID + 1, BASE_UID, "Blade_Sold", 42L),
          "不匹配 owner 必须被拒绝");
      expectRejected(() -> StockIdentity.assertSoldToBuyBack(conn, OWNER_ID, BASE_UID, "Other_Item", 42L),
          "不匹配 item_id 必须被拒绝");
      expectRejected(() -> StockIdentity.assertSoldToBuyBack(conn, OWNER_ID, 0L, "Blade_Sold", 42L),
          "UID=0 必须被拒绝");
      expectRejected(() -> StockIdentity.assertSoldToBuyBack(conn, OWNER_ID, BASE_UID, "Blade_Sold", 0L),
          "ticket<=0 必须被拒绝");

      // Concurrent bag row with same UID must be rejected.
      insertInventoryRow(conn, 50L, OWNER_ID, serialLo, serialHi, "Blade_Sold", 1);
      expectRejected(() -> StockIdentity.assertSoldToBuyBack(conn, OWNER_ID, BASE_UID, "Blade_Sold", 42L),
          "背包仍存在同 UID 时必须被拒绝");
      exec(conn, "DELETE FROM character_inventory WHERE id = 50");

      // Active custody in mail_attachments alongside buyback must be rejected.
      exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(7, 'HELD', " + BASE_UID + ")");
      expectRejected(() -> StockIdentity.assertSoldToBuyBack(conn, OWNER_ID, BASE_UID, "Blade_Sold", 42L),
          "邮件托管并存同 UID 时必须被拒绝");
      exec(conn, "DELETE FROM mail_attachments WHERE attach_id = 7");

      // Active custody ONLY in mail_attachments (no matching buyback ticket) must be rejected.
      exec(conn, "DELETE FROM track2_merchant_sale WHERE id = 42");
      exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(8, 'HELD', " + BASE_UID + ")");
      expectRejected(() -> StockIdentity.assertSoldToBuyBack(conn, OWNER_ID, BASE_UID, "Blade_Sold", 42L),
          "唯一活跃托管归属邮件而非本次回购票据时必须被拒绝");
      exec(conn, "DELETE FROM mail_attachments WHERE attach_id = 8");

      // was_full=0 row does not satisfy full-stack buyback custody.
      exec(conn, "INSERT INTO track2_merchant_sale(id, owner, item_id, was_full, serial_lo, serial_hi) VALUES"
          + "(43, " + OWNER_ID + ", 'Blade_Sold', 0, " + serialLo + ", " + serialHi + ")");
      expectRejected(() -> StockIdentity.assertSoldToBuyBack(conn, OWNER_ID, BASE_UID, "Blade_Sold", 43L),
          "was_full=0 不得通过整格出售回购校验");
    }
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
    exec(conn, "CREATE TABLE track2_merchant_sale(id INTEGER PRIMARY KEY, owner INTEGER NOT NULL DEFAULT 101, item_id TEXT NOT NULL DEFAULT 'Blade_Clean', was_full INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL)");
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

  private static void expectRejected(SqlAction action, String message) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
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
