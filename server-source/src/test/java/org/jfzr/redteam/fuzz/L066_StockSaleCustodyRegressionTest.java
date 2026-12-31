/* 【模块职责】实弹验证 L066_StockSaleCustodyGuard 四类矩阵：整堆普通出售、保险库双投影、部分出售与重复 UID 注入拦截。
 * 【上游入口与下游输出】直接驱动 StockIdentity 与 L066_StockSaleCustodyGuard，复现 0bbb2b432 失败并验证守卫通过与拒绝边界。
 * 【线程模型与不变量】每组用例使用独立 SQLite 内存库；合法托管转移全绿，非法双表并发持有与伪造归属必抛 BusinessRejectionException。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 L066_StockSaleCustodyGuard 或 StockIdentity 后务必同步复跑本测试。
 */

package org.jfzr.redteam.fuzz;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.redteam.guards.L066_StockSaleCustodyGuard;

public final class L066_StockSaleCustodyRegressionTest {
  private static final long OWNER_ID = 101L;
  private static final long OTHER_OWNER_ID = 202L;
  private static final long INSTANCE_ID = 5001L;
  private static final long BASE_UID = 0x00000007_80005678L;
  private static final String ITEM_POTION = "L066_HpPotion";
  private static final String ITEM_BLADE = "L066_EpicBlade";
  private static int checks;

  private L066_StockSaleCustodyRegressionTest() {}

  public static void main(String[] args) throws Exception {
    testMatrix1FullStackOrdinarySale();
    testMatrix2FullStackRecoverableEquipmentDualProjection();
    testMatrix3PartialStackSale();
    testMatrix4DuplicateUidInjection();
    testMatrix4TripleCustodyAndInvalidInputs();
    System.out.println("PASS L066_StockSaleCustodyRegressionTest checks=" + checks);
  }

  private static void testMatrix1FullStackOrdinarySale() throws Exception {
    try (Connection conn = openSchemaDb()) {
      insertMerchantSale(conn, 11L, OWNER_ID, INSTANCE_ID, 1, ITEM_POTION, BASE_UID, 5);

      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 1L, "整堆普通出售后活跃托管应为 1");
      expectRejected(
          () -> StockIdentity.assertStack(conn, OWNER_ID, BASE_UID, ITEM_POTION, 0),
          "基线 StockIdentity.assertStack(remaining=0) 必须复现拒绝");

      L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
          conn, OWNER_ID, BASE_UID, ITEM_POTION, 0, true);
      checks++;

      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, ITEM_POTION, 0, false),
          "escrowCreated=false 时残留回购托管必须拒绝");
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OTHER_OWNER_ID, BASE_UID, ITEM_POTION, 0, true),
          "跨角色归属不匹配必须拒绝");
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, ITEM_BLADE, 0, true),
          "道具 ID 不匹配必须拒绝");
    }

    try (Connection conn = openSchemaDb()) {
      L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
          conn, OWNER_ID, BASE_UID, ITEM_POTION, 0, false);
      checks++;
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, ITEM_POTION, 0, true),
          "escrowCreated=true 但缺少回购托管记录时必须拒绝");
    }
  }

  private static void testMatrix2FullStackRecoverableEquipmentDualProjection() throws Exception {
    try (Connection conn = openSchemaDb()) {
      insertSalvageRecovery(conn, 21L, INSTANCE_ID, OWNER_ID, ITEM_BLADE, BASE_UID);
      insertMerchantSale(conn, 31L, OWNER_ID, INSTANCE_ID, 1, ITEM_BLADE, BASE_UID, 1);
      insertMerchantRecoveryLink(conn, 21L, 31L, "Gilbert", 1200L);

      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 2L, "保险库双投影活跃托管计数应为 2");
      expectRejected(
          () -> StockIdentity.assertStack(conn, OWNER_ID, BASE_UID, ITEM_BLADE, 0),
          "基线 StockIdentity.assertStack 面对保险库双投影必须复现拒绝");

      L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
          conn, OWNER_ID, BASE_UID, ITEM_BLADE, 0, true);
      checks++;

      exec(conn, "DELETE FROM track2_merchant_sale WHERE id = 31");
      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 1L, "旧投影轮转后活跃托管应为 1");
      L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
          conn, OWNER_ID, BASE_UID, ITEM_BLADE, 0, true);
      checks++;
    }

    try (Connection conn = openSchemaDb()) {
      insertSalvageRecovery(conn, 22L, INSTANCE_ID, OWNER_ID, ITEM_BLADE, BASE_UID);
      insertMerchantSale(conn, 32L, OWNER_ID, INSTANCE_ID, 1, ITEM_BLADE, BASE_UID, 1);
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, ITEM_BLADE, 0, true),
          "缺少 p14_merchant_recovery 外键配对的双表持有必须拒绝");
    }

    try (Connection conn = openSchemaDb()) {
      insertSalvageRecovery(conn, 23L, INSTANCE_ID, OWNER_ID, ITEM_BLADE, BASE_UID);
      insertMerchantSale(conn, 33L, OWNER_ID, INSTANCE_ID + 1L, 1, ITEM_BLADE, BASE_UID, 1);
      insertMerchantRecoveryLink(conn, 23L, 33L, "Gilbert", 1200L);
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, ITEM_BLADE, 0, true),
          "original_instance 不一致的伪造配对必须拒绝");
    }
  }

  private static void testMatrix3PartialStackSale() throws Exception {
    try (Connection conn = openSchemaDb()) {
      insertInventoryRow(conn, INSTANCE_ID, OWNER_ID, BASE_UID, ITEM_POTION, 3);
      insertMerchantSale(conn, 41L, OWNER_ID, INSTANCE_ID, 0, ITEM_POTION, BASE_UID, 2);

      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 1L, "部分出售后活跃托管应为 1");
      L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
          conn, OWNER_ID, BASE_UID, ITEM_POTION, 3, true);
      L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
          conn, OWNER_ID, BASE_UID, ITEM_POTION, 3, false);
      checks += 2;

      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, ITEM_POTION, 2, true),
          "部分出售剩余堆叠数与背包不一致必须拒绝");

      exec(conn, "UPDATE track2_merchant_sale SET was_full = 1 WHERE id = 41");
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, ITEM_POTION, 3, true),
          "部分出售错误标记 was_full=1 导致双持必须拒绝");
    }
  }

  private static void testMatrix4DuplicateUidInjection() throws Exception {
    verifyDuplicateBlocked(
        "character_inventory",
        conn -> insertInventoryRow(conn, INSTANCE_ID, OWNER_ID, BASE_UID, ITEM_POTION, 1));
    verifyDuplicateBlocked(
        "mail_attachments",
        conn ->
            exec(
                conn,
                "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(1, 'HELD', "
                    + BASE_UID
                    + ")"));
    verifyDuplicateBlocked(
        "auction_listings",
        conn ->
            exec(
                conn,
                "INSERT INTO auction_listings(listing_id, status, item_uid) VALUES(1, 'ACTIVE', "
                    + BASE_UID
                    + ")"));
    verifyDuplicateBlocked(
        "trade_escrow_items",
        conn ->
            exec(
                conn,
                "INSERT INTO trade_escrow_items(escrow_id, state, item_uid) VALUES(1, 'HELD', "
                    + BASE_UID
                    + ")"));
    verifyDuplicateBlocked(
        "economy_auction_escrow",
        conn ->
            exec(
                conn,
                "INSERT INTO economy_auction_escrow(oid, item_uid) VALUES(1, " + BASE_UID + ")"));
  }

  private static void testMatrix4TripleCustodyAndInvalidInputs() throws Exception {
    try (Connection conn = openSchemaDb()) {
      insertSalvageRecovery(conn, 51L, INSTANCE_ID, OWNER_ID, ITEM_BLADE, BASE_UID);
      insertMerchantSale(conn, 61L, OWNER_ID, INSTANCE_ID, 1, ITEM_BLADE, BASE_UID, 1);
      insertMerchantRecoveryLink(conn, 51L, 61L, "Gilbert", 1200L);
      exec(
          conn,
          "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(2, 'HELD', "
              + BASE_UID
              + ")");
      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 3L, "双投影叠加邮件注入时活跃计数应为 3");
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, ITEM_BLADE, 0, true),
          "双投影再叠加第三方托管（count=3）必须拒绝");

      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, 0L, BASE_UID, ITEM_BLADE, 0, true),
          "owner<=0 必须拒绝");
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, 0L, ITEM_BLADE, 0, true),
          "uid==0 必须拒绝");
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, " ", 0, true),
          "空白 itemId 必须拒绝");
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, ITEM_BLADE, -1, true),
          "remaining<0 必须拒绝");
    }
  }

  private static void verifyDuplicateBlocked(String tableName, SqlAction inject) throws Exception {
    try (Connection conn = openSchemaDb()) {
      insertMerchantSale(conn, 71L, OWNER_ID, INSTANCE_ID, 1, ITEM_POTION, BASE_UID, 5);
      inject.run(conn);
      check(StockIdentity.countActiveCustody(conn, BASE_UID) == 2L, tableName + " 注入后计数应为 2");
      expectRejected(
          () ->
              L066_StockSaleCustodyGuard.assertTransferredToMerchantCustody(
                  conn, OWNER_ID, BASE_UID, ITEM_POTION, 0, true),
          "与 " + tableName + " 非法并发持有相同 UID 必须拒绝");
    }
  }

  private static Connection openSchemaDb() throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
    exec(
        conn,
        """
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
    exec(conn, "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE auction_listings(listing_id INTEGER PRIMARY KEY, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    exec(conn, "CREATE TABLE trade_escrow_items(escrow_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    createMerchantCustodyTables(conn);
    return conn;
  }

  private static void createMerchantCustodyTables(Connection conn) throws SQLException {
    exec(
        conn,
        """
        CREATE TABLE p14_salvage_recovery (
          ticket INTEGER PRIMARY KEY,
          id INTEGER NOT NULL UNIQUE,
          character_id INTEGER NOT NULL,
          item_id TEXT NOT NULL,
          item_serial INTEGER NOT NULL,
          item_serial_hi INTEGER
        )
        """);
    exec(
        conn,
        """
        CREATE TABLE p14_merchant_recovery (
          ticket INTEGER PRIMARY KEY REFERENCES p14_salvage_recovery(ticket) ON DELETE CASCADE,
          legacy_sale INTEGER NOT NULL UNIQUE,
          vendor TEXT NOT NULL,
          price INTEGER NOT NULL
        )
        """);
    exec(
        conn,
        """
        CREATE TABLE track2_merchant_sale (
          id INTEGER PRIMARY KEY,
          owner INTEGER NOT NULL,
          vendor TEXT NOT NULL,
          sold_for INTEGER NOT NULL,
          original_instance INTEGER NOT NULL,
          was_full INTEGER NOT NULL,
          item_id TEXT NOT NULL,
          serial_lo INTEGER NOT NULL,
          serial_hi INTEGER NOT NULL,
          amount INTEGER NOT NULL
        )
        """);
  }

  private static void insertInventoryRow(
      Connection conn, long id, long owner, long uid, String itemId, int stackCount)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO character_inventory(id, character_id, item_serial, item_serial_hi, item_id, stack_count)"
                + " VALUES(?, ?, ?, ?, ?, ?)")) {
      ps.setLong(1, id);
      ps.setLong(2, owner);
      ps.setLong(3, uid & 0xFFFFFFFFL);
      ps.setLong(4, uid >>> 32);
      ps.setString(5, itemId);
      ps.setInt(6, stackCount);
      ps.executeUpdate();
    }
  }

  private static void insertMerchantSale(
      Connection conn,
      long id,
      long owner,
      long originalInstance,
      int wasFull,
      String itemId,
      long uid,
      int amount)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO track2_merchant_sale(id, owner, vendor, sold_for, original_instance, was_full,"
                + " item_id, serial_lo, serial_hi, amount) VALUES(?, ?, 'Gilbert', 1000, ?, ?, ?, ?, ?, ?)")) {
      ps.setLong(1, id);
      ps.setLong(2, owner);
      ps.setLong(3, originalInstance);
      ps.setInt(4, wasFull);
      ps.setString(5, itemId);
      ps.setLong(6, uid & 0xFFFFFFFFL);
      ps.setLong(7, uid >>> 32);
      ps.setInt(8, amount);
      ps.executeUpdate();
    }
  }

  private static void insertSalvageRecovery(
      Connection conn, long ticket, long instanceId, long owner, String itemId, long uid)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p14_salvage_recovery(ticket, id, character_id, item_id, item_serial, item_serial_hi)"
                + " VALUES(?, ?, ?, ?, ?, ?)")) {
      ps.setLong(1, ticket);
      ps.setLong(2, instanceId);
      ps.setLong(3, owner);
      ps.setString(4, itemId);
      ps.setLong(5, uid & 0xFFFFFFFFL);
      ps.setLong(6, uid >>> 32);
      ps.executeUpdate();
    }
  }

  private static void insertMerchantRecoveryLink(
      Connection conn, long ticket, long legacySale, String vendor, long price)
      throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "INSERT INTO p14_merchant_recovery(ticket, legacy_sale, vendor, price) VALUES(?, ?, ?, ?)")) {
      ps.setLong(1, ticket);
      ps.setLong(2, legacySale);
      ps.setString(3, vendor);
      ps.setLong(4, price);
      ps.executeUpdate();
    }
  }

  private static void exec(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void expectRejected(ThrowingRunnable action, String message) throws Exception {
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
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  @FunctionalInterface
  private interface SqlAction {
    void run(Connection conn) throws Exception;
  }
}
