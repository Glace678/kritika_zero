// 【职责】提供只读事务内持有上限（MaxPossessionLimit）预检胶囊，阻断经邮件回退绕过上限的交付。
// 【上下游】供 Phase9MarketActivities.deliverPurchasedItem 与旧拍结算路径调用，复用调用方 SQLite 连接。
// 【线程与不变量】完全无状态、纯只读零副作用；综合计入背包、个人银行及未领邮件附件，杜绝托管与遗留邮件重复计数。
// 【验证入口】运行 L077_MarketPossessionLimitGuard.selfTest 或 L077_MaxPossessionBypassTest 32 线程并发回归。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import org.jfzr.economy.TradeModels;

/**
 * Stateless read-only pre-check guard for {@code ItemInfo.MaxPossessionLimit} (L077).
 * Distinguishes legitimate full-bag mail fallback from possession-limit overflow before delivery.
 */
public final class L077_MarketPossessionLimitGuard {
  private static final String ITEM_LIMIT_WITH_TAB_SQL =
      "SELECT COALESCE(i.MaxPossessionLimit,0) FROM ItemInfo i "
          + "JOIN inventory_tab_map m ON m.code=i.InventoryTab AND m.code<>'PENDING' "
          + "WHERE i.Id=? ORDER BY i.row_id LIMIT 1";
  private static final String ITEM_LIMIT_SIMPLE_SQL =
      "SELECT COALESCE(MaxPossessionLimit,0) FROM ItemInfo WHERE Id=? ORDER BY rowid LIMIT 1";
  private static final String BAG_COUNT_SQL =
      "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?";
  private static final String BANK_COUNT_SQL =
      "SELECT COALESCE(SUM(stack_count),0) FROM p8_bank_item "
          + "WHERE owner_id=? AND category=0 AND item_id=?";
  private static final String ESCROW_MAIL_COUNT_SQL =
      "SELECT COALESCE(SUM(a.stack_count),0) FROM mail_attachments a "
          + "JOIN track2_mail m ON m.id=a.mail_id "
          + "WHERE m.owner=? AND m.claimed=0 AND m.deleted=0 "
          + "AND a.state='HELD' AND a.item_id=?";
  private static final String LEGACY_MAIL_NO_ATTACH_SQL =
      "SELECT COALESCE(SUM(m.quantity),0) FROM track2_mail m "
          + "WHERE m.owner=? AND m.claimed=0 AND m.deleted=0 "
          + "AND m.item=? AND m.quantity>0 "
          + "AND NOT EXISTS (SELECT 1 FROM mail_attachments a "
          + "WHERE a.mail_id=m.id AND a.state='HELD')";
  private static final String LEGACY_MAIL_ONLY_SQL =
      "SELECT COALESCE(SUM(quantity),0) FROM track2_mail "
          + "WHERE owner=? AND claimed=0 AND deleted=0 AND item=? AND quantity>0";

  private L077_MarketPossessionLimitGuard() {}

  /** Immutable read-only pre-check snapshot for a pending item delivery. */
  public record CheckResult(
      boolean allowed,
      long ownerId,
      String itemId,
      int incomingQuantity,
      long inventoryCount,
      long pendingMailCount,
      int maxPossessionLimit) {
    public long totalHeld() {
      return saturatingAdd(inventoryCount, pendingMailCount);
    }

    public long projectedTotal() {
      return saturatingAdd(totalHeld(), incomingQuantity);
    }

    public boolean isUnlimited() {
      return maxPossessionLimit <= 0;
    }
  }

  /** Thrown when incoming delivery would exceed {@code ItemInfo.MaxPossessionLimit}. */
  public static final class PossessionLimitExceededException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;
    private final transient CheckResult result;

    public PossessionLimitExceededException(CheckResult result) {
      super(formatRejection(result));
      this.result = result;
    }

    public CheckResult result() {
      return result;
    }
  }

  /**
   * Read-only in-transaction evaluation of whether {@code ownerId} can accept
   * {@code incomingQuantity} units of {@code itemId} (either into inventory or fallback mail).
   */
  public static CheckResult evaluate(
      Connection conn, long ownerId, String itemId, int incomingQuantity) throws SQLException {
    validateArgs(conn, ownerId, itemId, incomingQuantity);
    int maxLimit = readMaxPossessionLimit(conn, itemId);
    long inventoryCount = countInventoryAndBank(conn, ownerId, itemId);
    long pendingMailCount = countPendingMailItems(conn, ownerId, itemId);
    long currentHeld = saturatingAdd(inventoryCount, pendingMailCount);
    boolean allowed = maxLimit <= 0 || currentHeld <= (long) maxLimit - incomingQuantity;
    return new CheckResult(
        allowed, ownerId, itemId, incomingQuantity, inventoryCount, pendingMailCount, maxLimit);
  }

  /** Convenience boolean predicate for {@link #evaluate(Connection, long, String, int)}. */
  public static boolean canAccept(
      Connection conn, long ownerId, String itemId, int incomingQuantity) throws SQLException {
    return evaluate(conn, ownerId, itemId, incomingQuantity).allowed();
  }

  /**
   * Single-line wiring entry point for {@code Phase9MarketActivities.deliverPurchasedItem}:
   * rejects deliveries exceeding {@code MaxPossessionLimit} before inventory grant or mail fallback.
   */
  public static CheckResult requireWithinPossessionLimit(
      Connection conn, long ownerId, String itemId, int incomingQuantity) throws SQLException {
    CheckResult result = evaluate(conn, ownerId, itemId, incomingQuantity);
    if (!result.allowed()) {
      throw new PossessionLimitExceededException(result);
    }
    return result;
  }

  private static void validateArgs(
      Connection conn, long ownerId, String itemId, int incomingQuantity) {
    Objects.requireNonNull(conn, "conn");
    if (ownerId <= 0L) {
      throw new IllegalArgumentException("Invalid ownerId: " + ownerId);
    }
    if (itemId == null || itemId.isBlank()) {
      throw new IllegalArgumentException("Item id is required");
    }
    if (incomingQuantity <= 0) {
      throw new IllegalArgumentException("Incoming quantity must be positive: " + incomingQuantity);
    }
  }

  private static int readMaxPossessionLimit(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.columnExists(conn, "ItemInfo", "MaxPossessionLimit")) {
      return 0;
    }
    boolean canJoinTab =
        TradeModels.tableExists(conn, "inventory_tab_map")
            && TradeModels.columnExists(conn, "ItemInfo", "InventoryTab")
            && TradeModels.columnExists(conn, "ItemInfo", "row_id");
    if (canJoinTab) {
      Integer joined = queryNullableInt(conn, ITEM_LIMIT_WITH_TAB_SQL, itemId);
      if (joined != null) {
        return Math.max(0, joined);
      }
    }
    Integer simple = queryNullableInt(conn, ITEM_LIMIT_SIMPLE_SQL, itemId);
    return simple == null ? 0 : Math.max(0, simple);
  }

  private static long countInventoryAndBank(Connection conn, long ownerId, String itemId)
      throws SQLException {
    long bagCount = 0L;
    if (TradeModels.tableExists(conn, "character_inventory")) {
      bagCount = Math.max(0L, queryLongByOwnerAndItem(conn, BAG_COUNT_SQL, ownerId, itemId));
    }
    if (!TradeModels.tableExists(conn, "p8_bank_item")) {
      return bagCount;
    }
    long bankCount = Math.max(0L, queryLongByOwnerAndItem(conn, BANK_COUNT_SQL, ownerId, itemId));
    return saturatingAdd(bagCount, bankCount);
  }

  private static long countPendingMailItems(Connection conn, long ownerId, String itemId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "track2_mail")) {
      return 0L;
    }
    if (!TradeModels.tableExists(conn, "mail_attachments")) {
      return Math.max(0L, queryLongByOwnerAndItem(conn, LEGACY_MAIL_ONLY_SQL, ownerId, itemId));
    }
    long escrowed =
        Math.max(0L, queryLongByOwnerAndItem(conn, ESCROW_MAIL_COUNT_SQL, ownerId, itemId));
    long legacy =
        Math.max(0L, queryLongByOwnerAndItem(conn, LEGACY_MAIL_NO_ATTACH_SQL, ownerId, itemId));
    return saturatingAdd(escrowed, legacy);
  }

  private static Integer queryNullableInt(Connection conn, String sql, String itemId)
      throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getInt(1) : null;
      }
    }
  }

  private static long queryLongByOwnerAndItem(
      Connection conn, String sql, long ownerId, String itemId) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, ownerId);
      stmt.setString(2, itemId);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long saturatingAdd(long a, long b) {
    if (a >= Long.MAX_VALUE - b) {
      return Long.MAX_VALUE;
    }
    return a + b;
  }

  private static String formatRejection(CheckResult r) {
    return "MAX_POSSESSION_LIMIT_EXCEEDED: owner="
        + r.ownerId()
        + ", item="
        + r.itemId()
        + ", inventory="
        + r.inventoryCount()
        + ", pendingMail="
        + r.pendingMailCount()
        + ", incoming="
        + r.incomingQuantity()
        + ", limit="
        + r.maxPossessionLimit();
  }

  /** Standalone in-memory SQLite self-test covering bag, bank, escrowed mail, and legacy mail. */
  public static boolean selfTest() {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      createSelfTestSchema(conn);
      seedSelfTestData(conn);
      verifySelfTestCases(conn);
      return true;
    } catch (SQLException failure) {
      throw new IllegalStateException("L077_MarketPossessionLimitGuard selfTest failed", failure);
    }
  }

  private static void createSelfTestSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE inventory_tab_map(tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL,"
              + " InventoryTab TEXT, MaxPossessionLimit INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE p8_bank_item(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " owner_id INTEGER NOT NULL, category INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " stack_count INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " owner INTEGER NOT NULL, item TEXT NOT NULL, quantity INTEGER NOT NULL,"
              + " claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE mail_attachments(attach_id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " mail_id INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL,"
              + " state TEXT NOT NULL)");
    }
  }

  private static void seedSelfTestData(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("INSERT INTO inventory_tab_map VALUES(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute(
          "INSERT INTO ItemInfo VALUES(1,'Avatar_Limited_Crown','AVATAR_TAB',1),"
              + "(2,'Material_Limited_Token','MATERIAL_TAB',2),"
              + "(3,'Material_Unlimited','MATERIAL_TAB',0)");
    }
  }

  private static void verifySelfTestCases(Connection conn) throws SQLException {
    CheckResult empty = evaluate(conn, 101L, "Avatar_Limited_Crown", 1);
    check(empty.allowed() && empty.totalHeld() == 0L, "empty owner must be allowed");

    try (Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO track2_mail(id,owner,item,quantity,claimed,deleted) "
              + "VALUES(1,101,'Avatar_Limited_Crown',1,0,0)");
      st.execute(
          "INSERT INTO mail_attachments(mail_id,item_id,stack_count,state) "
              + "VALUES(1,'Avatar_Limited_Crown',1,'HELD')");
    }
    CheckResult mailHeld = evaluate(conn, 101L, "Avatar_Limited_Crown", 1);
    check(!mailHeld.allowed() && mailHeld.pendingMailCount() == 1L, "no double-count, must block");

    try (Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(character_id,item_id,stack_count) VALUES(101,'Material_Limited_Token',1)");
      st.execute("INSERT INTO p8_bank_item(owner_id,category,item_id,stack_count) VALUES(101,0,'Material_Limited_Token',1)");
    }
    CheckResult bankPlusBag = evaluate(conn, 101L, "Material_Limited_Token", 1);
    check(!bankPlusBag.allowed() && bankPlusBag.inventoryCount() == 2L, "bag + bank must block");

    CheckResult unlimited = evaluate(conn, 101L, "Material_Unlimited", 999);
    check(unlimited.allowed() && unlimited.isUnlimited(), "limit=0 item must always be allowed");
  }

  private static void check(boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError("L077_MarketPossessionLimitGuard selfTest failed: " + detail);
    }
  }

  public static void main(String[] args) {
    selfTest();
    System.out.println("PASS L077_MarketPossessionLimitGuard.selfTest");
  }
}
