// 【职责】校验拍卖托管物品转入系统邮件后全库七表活跃托管数恒为 1 且仅由指定 mail_attachments HELD 记录持有。
// 【上下游】供 AuctionEscrow.deliverStock 在 MailService.deliverEscrowedItem 之后单行调用，复用调用方 SQLite 事务连接。
// 【线程与不变量】无状态且零外部新依赖；先调用 StockIdentity.verify(conn, uid, 1) 再核对 mail_attachments 精确 1 行，拒绝双花与缺席。
// 【验证入口】运行 L077_EscrowMailCustodyGuard.main 自检或 org.jfzr.redteam.race.L077_EscrowFullBagCancelTest 回归测试。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;

/**
 * Seven-table custody consistency guard for auction escrow mail fallback (L077).
 *
 * <p>After {@code MailService.deliverEscrowedItem} writes a {@code state='HELD'} attachment row,
 * {@code StockIdentity.CUSTODY_TABLES} counts {@code mail_attachments} as an active custody table,
 * so the post-delivery active custody count must be strictly {@code 1} and exclusively owned by
 * the delivered {@code mail_id}.
 */
public final class L077_EscrowMailCustodyGuard {
  private static final String HELD_MAIL_ATTACHMENT_SQL =
      "SELECT count(*) FROM mail_attachments WHERE mail_id=? AND item_uid=? AND state='HELD'";

  private L077_EscrowMailCustodyGuard() {}

  /**
   * Single-line wiring entry for {@code AuctionEscrow.deliverStock} (replacing
   * {@code StockIdentity.verify(connection, uid, 0)} at L430).
   *
   * <p>Verifies that total active custody across all seven {@link StockIdentity} tables is
   * strictly {@code 1}, and that {@code mail_attachments} holds strictly {@code 1} {@code HELD}
   * row for {@code (mailId, uid)}.
   */
  public static void verifyEscrowedInMail(Connection conn, long uid, long mailId)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (uid == 0L || mailId <= 0L) {
      throw new BusinessRejectionException("Invalid escrowed mail custody arguments");
    }
    StockIdentity.verify(conn, uid, 1);
    if (!StockIdentity.table(conn, "mail_attachments")) {
      throw new BusinessRejectionException("Missing mail_attachments custody table");
    }
    if (countHeldMailAttachment(conn, mailId, uid) != 1L) {
      throw new BusinessRejectionException("Escrowed stock identity not exclusively held in mail");
    }
  }

  private static long countHeldMailAttachment(Connection conn, long mailId, long uid)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(HELD_MAIL_ATTACHMENT_SQL)) {
      stmt.setLong(1, mailId);
      stmt.setLong(2, uid);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  /** Independent in-memory SQLite self-test covering valid mail custody and rejection paths. */
  public static boolean selfTest() {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      createSelfTestSchema(conn);
      long uid = 0x00000002_00012345L;
      insertAttachment(conn, 100L, uid, "HELD");

      verifyEscrowedInMail(conn, uid, 100L);
      expectRejected(() -> verifyEscrowedInMail(conn, uid, 101L), "wrong mailId must reject");
      expectRejected(() -> verifyEscrowedInMail(conn, 0L, 100L), "uid=0 must reject");
      expectRejected(() -> verifyEscrowedInMail(conn, uid, 0L), "mailId<=0 must reject");
      expectRejected(() -> verifyEscrowedInMail(conn, 9999L, 100L), "absent uid must reject");

      insertInventoryRow(conn, 1L, uid);
      expectRejected(
          () -> verifyEscrowedInMail(conn, uid, 100L), "inventory + mail count=2 must reject");

      updateAttachmentState(conn, 100L, uid, "CLAIMED");
      expectRejected(
          () -> verifyEscrowedInMail(conn, uid, 100L), "inventory-only count=1 must reject");
      return true;
    } catch (SQLException failure) {
      throw new IllegalStateException("L077_EscrowMailCustodyGuard self-test SQLite failure", failure);
    }
  }

  private static void createSelfTestSchema(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + "slot_key INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 3)");
      stmt.execute(
          "CREATE TABLE mail_attachments ("
              + "attach_id INTEGER PRIMARY KEY AUTOINCREMENT, mail_id INTEGER NOT NULL,"
              + "item_uid INTEGER NOT NULL, state TEXT NOT NULL)");
    }
  }

  private static void insertAttachment(Connection conn, long mailId, long uid, String state)
      throws SQLException {
    String sql = "INSERT INTO mail_attachments(mail_id,item_uid,state) VALUES(?,?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, mailId);
      stmt.setLong(2, uid);
      stmt.setString(3, state);
      stmt.executeUpdate();
    }
  }

  private static void insertInventoryRow(Connection conn, long rowId, long uid) throws SQLException {
    String sql =
        "INSERT INTO character_inventory(id,character_id,item_serial,item_serial_hi) VALUES(?,1,?,?)";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, rowId);
      stmt.setLong(2, uid & 0xFFFFFFFFL);
      stmt.setLong(3, uid >>> 32);
      stmt.executeUpdate();
    }
  }

  private static void updateAttachmentState(Connection conn, long mailId, long uid, String state)
      throws SQLException {
    String sql = "UPDATE mail_attachments SET state=? WHERE mail_id=? AND item_uid=?";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, state);
      stmt.setLong(2, mailId);
      stmt.setLong(3, uid);
      stmt.executeUpdate();
    }
  }

  @FunctionalInterface
  private interface ThrowingCheck {
    void run() throws Exception;
  }

  private static void expectRejected(ThrowingCheck action, String label) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(label + " threw unexpected exception: " + unexpected, unexpected);
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  public static void main(String[] args) {
    selfTest();
    System.out.println("PASS L077_EscrowMailCustodyGuard.selfTest");
  }
}
