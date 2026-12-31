/* 【模块职责】验证 L064_VaultCustodyTransferGuard 拆解回收、商人出售双投影、彻底销毁与跨托管冲突拒绝状态机。
 * 【上游入口与下游输出】基于独立 SQLite 内存库直接驱动 L064_VaultCustodyTransferGuard 与 StockIdentity，覆盖冷库与全部 7 张托管表。
 * 【线程模型与不变量】单测隔离内存库无共享状态；所有合法转移放行，任何残留/重复/跨表持有/UID=0 必抛 BusinessRejectionException，缺必需表抛 SQLException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】同步扩展托管表或谓词时必须补充对应正反用例并重跑本测试与 L135StockIdentityCustodyTest。
 */

package org.jfzr.redteam.fuzz;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.redteam.guards.L064_VaultCustodyTransferGuard;

public final class L064_VaultCustodyTransferTest {
  private static final long OWNER_ID = 101L;
  private static final long OTHER_OWNER_ID = 202L;
  private static final long BASE_UID = 0x00000007_80004321L;
  private static final String ITEM_ID = "EQ_BlueSpring_75_01_Sword_00";
  private static final String EXPECTED_MSG = "Non-unique or absent stock identity";
  private static int checks;

  private L064_VaultCustodyTransferTest() {}

  public static void main(String[] args) throws Exception {
    testSalvageRetainedPassesWhenUniqueInVault();
    testSalvageDirectDisposePassesWhenZeroEverywhere();
    testMerchantSaleDualProjectionPasses();
    testMerchantSaleColdDbWithoutProjectionTablePasses();
    testReleasedHistoricalRecordsDoNotTriggerFalsePositive();
    testResidualBagRowRejected();
    testThirdPartyCustodyConflictRejected();
    testDuplicateSalvageOrMerchantRowsRejected();
    testMissingVaultOrZeroUidRejected();
    testColdDbAndMissingCharacterInventoryContract();
    System.out.println("PASS L064_VaultCustodyTransferTest checks=" + checks);
  }

  private static void testSalvageRetainedPassesWhenUniqueInVault() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      insertSalvageRow(conn, 1L, BASE_UID);

      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 1L, "拆解保留后活跃托管计数应为 1");
      L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, true);
      checks++;
      L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, false);
      checks++;
    }
  }

  private static void testSalvageDirectDisposePassesWhenZeroEverywhere() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      check(!StockIdentity.table(conn, "p14_salvage_recovery"), "冷库不应存在 p14_salvage_recovery");
      L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, false);
      checks++;

      createAllOptionalCustodyTables(conn);
      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 0L, "无回收表记录时活跃托管计数应为 0");
      L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, false);
      checks++;
    }
  }

  private static void testMerchantSaleDualProjectionPasses() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      insertSalvageRow(conn, 1L, BASE_UID);
      insertMerchantSaleRow(conn, 1L, 1, BASE_UID);

      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 2L, "商人出售双投影活跃托管计数应为 2");
      L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(conn, OWNER_ID, BASE_UID, ITEM_ID);
      checks++;
    }
  }

  private static void testMerchantSaleColdDbWithoutProjectionTablePasses() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      exec(conn, "CREATE TABLE p14_salvage_recovery("
          + "ticket INTEGER PRIMARY KEY, item_serial INTEGER NOT NULL, item_serial_hi INTEGER)");
      insertSalvageRow(conn, 1L, BASE_UID);

      check(!StockIdentity.table(conn, "track2_merchant_sale"), "冷库缺少 track2_merchant_sale");
      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 1L, "缺投影表时活跃托管计数应为 1");
      L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(conn, OWNER_ID, BASE_UID, ITEM_ID);
      checks++;
    }
  }

  private static void testReleasedHistoricalRecordsDoNotTriggerFalsePositive() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      insertSalvageRow(conn, 1L, BASE_UID);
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
      insertMerchantSaleRow(conn, 10L, 0, BASE_UID);

      L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, true);
      checks++;

      insertMerchantSaleRow(conn, 11L, 1, BASE_UID);
      L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(conn, OWNER_ID, BASE_UID, ITEM_ID);
      checks++;
    }
  }

  private static void testResidualBagRowRejected() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      insertInventoryRow(conn, 10L, OWNER_ID, BASE_UID, ITEM_ID, 1);
      insertSalvageRow(conn, 1L, BASE_UID);

      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, true), "拆解后背包仍有残留必须拒绝");
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, false), "直接拆解背包残留必须拒绝");

      insertMerchantSaleRow(conn, 1L, 1, BASE_UID);
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(
          conn, OWNER_ID, BASE_UID, ITEM_ID), "商人出售后背包仍有残留必须拒绝");
    }

    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      insertInventoryRow(conn, 11L, OTHER_OWNER_ID, BASE_UID, ITEM_ID, 1);
      insertSalvageRow(conn, 1L, BASE_UID);
      insertMerchantSaleRow(conn, 1L, 1, BASE_UID);

      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, true), "其他角色背包并发持有同一 UID 必须拒绝");
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(
          conn, OWNER_ID, BASE_UID, ITEM_ID), "其他角色背包并发持有同一 UID 商人出售必须拒绝");
    }
  }

  private static void testThirdPartyCustodyConflictRejected() throws Exception {
    verifyThirdPartyConflict("economy_auction_escrow",
        conn -> exec(conn, "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(1, " + BASE_UID + ")"));
    verifyThirdPartyConflict("auction_listings",
        conn -> exec(conn, "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES(1, 'ACTIVE', "
            + BASE_UID + ")"));
    verifyThirdPartyConflict("mail_attachments",
        conn -> exec(conn, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', "
            + BASE_UID + ")"));
    verifyThirdPartyConflict("trade_escrow_items",
        conn -> exec(conn, "INSERT INTO trade_escrow_items(escrow_id, state, item_uid) VALUES(1, 'HELD', "
            + BASE_UID + ")"));

    // Salvage must also reject active track2_merchant_sale(was_full=1) custody
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      insertSalvageRow(conn, 1L, BASE_UID);
      insertMerchantSaleRow(conn, 1L, 1, BASE_UID);
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, true), "拆解时存在活跃商人回购投影必须拒绝");
    }
  }

  private static void verifyThirdPartyConflict(String tableName, SqlSetup conflictInsert)
      throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      insertSalvageRow(conn, 1L, BASE_UID);
      conflictInsert.apply(conn);

      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, true),
          "拆解回收与 " + tableName + " 并发持有必须拒绝");

      insertMerchantSaleRow(conn, 1L, 1, BASE_UID);
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(
          conn, OWNER_ID, BASE_UID, ITEM_ID),
          "商人出售与 " + tableName + " 并发持有必须拒绝");
    }
  }

  private static void testDuplicateSalvageOrMerchantRowsRejected() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      insertSalvageRow(conn, 1L, BASE_UID);
      insertSalvageRow(conn, 2L, BASE_UID);

      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, true), "p14_salvage_recovery 重复 2 行拆解必须拒绝");
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, false), "p14_salvage_recovery 重复 2 行自动探测必须拒绝");

      insertMerchantSaleRow(conn, 1L, 1, BASE_UID);
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(
          conn, OWNER_ID, BASE_UID, ITEM_ID), "p14_salvage_recovery 重复 2 行商人出售必须拒绝");
    }

    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);
      insertSalvageRow(conn, 1L, BASE_UID);
      insertMerchantSaleRow(conn, 1L, 1, BASE_UID);
      insertMerchantSaleRow(conn, 2L, 1, BASE_UID);

      expectRejected(() -> L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(
          conn, OWNER_ID, BASE_UID, ITEM_ID), "track2_merchant_sale 重复 2 行必须拒绝");
    }
  }

  private static void testMissingVaultOrZeroUidRejected() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      createAllOptionalCustodyTables(conn);

      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, 0L, ITEM_ID, true), "拆解 uid==0 必须拒绝");
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, 0L, ITEM_ID, false), "直接拆解 uid==0 必须拒绝");
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(
          conn, OWNER_ID, 0L, ITEM_ID), "商人出售 uid==0 必须拒绝");

      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, true), "声明保留但 p14_salvage_recovery 缺失记录必须拒绝");
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(
          conn, OWNER_ID, BASE_UID, ITEM_ID), "商人出售缺失 p14_salvage_recovery 记录必须拒绝");

      insertSalvageRow(conn, 1L, BASE_UID);
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(
          conn, OWNER_ID, BASE_UID, ITEM_ID), "存在 track2_merchant_sale 表但缺失 was_full=1 投影必须拒绝");
    }
  }

  private static void testColdDbAndMissingCharacterInventoryContract() throws Exception {
    try (Connection conn = openMemoryDb()) {
      createCharacterInventory(conn);
      L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, false);
      checks++;
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, true), "冷库缺少 p14_salvage_recovery 时 vaultRetained=true 必须业务拒绝而非 SQL 崩溃");
      expectRejected(() -> L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(
          conn, OWNER_ID, BASE_UID, ITEM_ID), "冷库缺少 p14_salvage_recovery 时商人出售必须业务拒绝而非 SQL 崩溃");
    }

    try (Connection conn = openMemoryDb()) {
      expectSqlException(() -> L064_VaultCustodyTransferGuard.assertSalvageDisposedOrRetained(
          conn, OWNER_ID, BASE_UID, ITEM_ID, false), "缺少 character_inventory 时拆解守卫必须抛出 SQLException");
      expectSqlException(() -> L064_VaultCustodyTransferGuard.assertMerchantSaleSettled(
          conn, OWNER_ID, BASE_UID, ITEM_ID), "缺少 character_inventory 时商人守卫必须抛出 SQLException");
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
    exec(conn, "CREATE TABLE track2_merchant_sale(id INTEGER PRIMARY KEY, was_full INTEGER NOT NULL, serial_lo INTEGER NOT NULL, serial_hi INTEGER NOT NULL)");
  }

  private static void insertInventoryRow(
      Connection conn, long id, long owner, long uid, String itemId, int stackCount)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("""
        INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi, item_id, stack_count)
        VALUES(?, ?, ?, ?, ?, ?)
        """)) {
      ps.setLong(1, id);
      ps.setLong(2, owner);
      ps.setLong(3, uid & 0xFFFFFFFFL);
      ps.setLong(4, uid >>> 32);
      ps.setString(5, itemId);
      ps.setInt(6, stackCount);
      ps.executeUpdate();
    }
  }

  private static void insertSalvageRow(Connection conn, long ticket, long uid) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO p14_salvage_recovery(ticket, item_serial, item_serial_hi) VALUES(?, ?, ?)")) {
      ps.setLong(1, ticket);
      ps.setLong(2, uid & 0xFFFFFFFFL);
      ps.setLong(3, uid >>> 32);
      ps.executeUpdate();
    }
  }

  private static void insertMerchantSaleRow(Connection conn, long id, int wasFull, long uid)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO track2_merchant_sale(id, was_full, serial_lo, serial_hi) VALUES(?, ?, ?, ?)")) {
      ps.setLong(1, id);
      ps.setInt(2, wasFull);
      ps.setLong(3, uid & 0xFFFFFFFFL);
      ps.setLong(4, uid >>> 32);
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
      check(EXPECTED_MSG.equals(expected.getMessage()),
          "异常文案不匹配，期望=" + EXPECTED_MSG + " 实际=" + expected.getMessage());
      return;
    }
    throw new AssertionError(message);
  }

  private static void expectSqlException(SqlAction action, String message) throws Exception {
    try {
      action.run();
    } catch (SQLException expected) {
      check(expected.getMessage() != null && expected.getMessage().contains("character_inventory"),
          "SQLException 应指明缺少 character_inventory，实际=" + expected.getMessage());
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
