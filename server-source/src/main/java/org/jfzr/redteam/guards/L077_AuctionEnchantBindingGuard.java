// 【职责】封装拍卖上架附魔负偏移展示编号绑定与还原入包附魔商品编号归零防线胶囊。
// 【上下游】供 Phase9Auction.insertFullListing 与 EscrowMetadataSnapshot.restoreEnchants 单行调用，复用调用方 SQLite 事务连接。
// 【线程与不变量】完全无状态且零外部新依赖；确保上架托管附魔绑定 -FULL_LISTING_OFFSET - listingId，还原入包后 market_product_id 严格为 0。
// 【验证入口】运行 org.jfzr.redteam.guards.L077_AuctionEnchantBindingGuard 自检或 L077_AuctionEnchantDesyncTest 全链路回归。

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.TradeModels;

/**
 * Stateless guard capsule for auction enchant {@code market_product_id} lifecycle invariants (L077).
 *
 * <p>Locks two invariants without altering existing table schemas or display-ID protocol:
 * <ol>
 *   <li>On listing creation, escrowed enchants are bound to {@code -FULL_LISTING_OFFSET - listingId}.
 *   <li>On escrow restoration back into inventory, restored {@code character_item_enchants} rows
 *       have {@code market_product_id} strictly reset to {@code 0}.
 * </ol>
 */
public final class L077_AuctionEnchantBindingGuard {
  /** Matches {@code AuctionMarket.FULL_LISTING_OFFSET} negative display namespace. */
  public static final long FULL_LISTING_OFFSET = 1_000_000_000L;

  private static final String TABLE_INVENTORY_ENCHANTS = "character_item_enchants";
  private static final String TABLE_ESCROW_ENCHANTS = "economy_escrow_enchants";
  private static final String CLEAR_RESTORED_SQL =
      "UPDATE character_item_enchants SET market_product_id = 0 "
          + "WHERE character_id = ? AND inventory_id = ? AND market_product_id != 0";

  private L077_AuctionEnchantBindingGuard() {}

  /**
   * Computes the negative-offset display product ID for a full auction listing.
   *
   * @param listingId positive {@code auction_listings.listing_id}
   * @return {@code -FULL_LISTING_OFFSET - listingId}
   */
  public static long displayedMarketProductId(long listingId) {
    if (listingId <= 0L) {
      throw new IllegalArgumentException("Auction listingId must be positive: " + listingId);
    }
    return Math.subtractExact(-FULL_LISTING_OFFSET, listingId);
  }

  /**
   * Single-line wiring entry for {@code Phase9Auction.insertFullListing}: binds escrowed enchants
   * for {@code itemUid} to {@code -FULL_LISTING_OFFSET - listingId} inside the active transaction.
   *
   * @return number of bound enchant rows (0 if item has no enchants)
   */
  public static int bindListingEnchants(
      Connection conn, long sellerId, long listingId, long itemUid) throws SQLException {
    return bindListingEnchants(conn, sellerId, listingId, 0L, itemUid);
  }

  /**
   * Binds inventory and/or escrowed enchants to the listing's negative-offset display product ID
   * and verifies all escrowed enchant rows for {@code escrowedItemUid} carry the expected ID.
   *
   * @return number of bound enchant rows (0 if item has no enchants)
   */
  public static int bindListingEnchants(
      Connection conn, long sellerId, long listingId, long inventoryId, long escrowedItemUid)
      throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (sellerId <= 0L || (inventoryId <= 0L && escrowedItemUid <= 0L)) {
      throw new IllegalArgumentException(
          "Invalid listing enchant bind arguments: sellerId="
              + sellerId
              + ", inventoryId="
              + inventoryId
              + ", escrowedItemUid="
              + escrowedItemUid);
    }
    long marketProductId = displayedMarketProductId(listingId);
    int bound =
        EnchantService.bindMarketProductEnchants(
            conn, sellerId, marketProductId, inventoryId, escrowedItemUid);
    if (escrowedItemUid > 0L) {
      verifyEscrowBinding(conn, escrowedItemUid, marketProductId);
    }
    return bound;
  }

  /**
   * Single-line wiring entry for {@code EscrowMetadataSnapshot.restoreEnchants}: idempotently
   * resets {@code market_product_id = 0} on all restored enchant rows for {@code (ownerId, inventoryId)}.
   *
   * @return number of rows cleared from non-zero to 0
   */
  public static int clearRestoredMarketProductId(
      Connection conn, long ownerId, long inventoryId) throws SQLException {
    Objects.requireNonNull(conn, "conn");
    if (ownerId <= 0L || inventoryId <= 0L) {
      throw new IllegalArgumentException(
          "Invalid restored enchant clear arguments: ownerId="
              + ownerId
              + ", inventoryId="
              + inventoryId);
    }
    if (!TradeModels.tableExists(conn, TABLE_INVENTORY_ENCHANTS)) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(CLEAR_RESTORED_SQL)) {
      ps.setLong(1, ownerId);
      ps.setLong(2, inventoryId);
      return ps.executeUpdate();
    }
  }

  private static void verifyEscrowBinding(
      Connection conn, long escrowedItemUid, long expectedProductId) throws SQLException {
    if (!TradeModels.tableExists(conn, TABLE_ESCROW_ENCHANTS)) {
      return;
    }
    String sql =
        "SELECT count(*) FROM economy_escrow_enchants "
            + "WHERE item_uid = ? AND market_product_id != ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, escrowedItemUid);
      ps.setLong(2, expectedProductId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getLong(1) != 0L) {
          throw new IllegalStateException(
              "Escrowed enchant binding mismatch for item_uid="
                  + escrowedItemUid
                  + ", expected market_product_id="
                  + expectedProductId);
        }
      }
    }
  }

  /** Standalone in-memory SQLite self-test covering display ID math, binding, clearing, and edges. */
  public static boolean selfTest() {
    verifyDisplayIdMath();
    verifySqliteLifecycle();
    return true;
  }

  private static void verifyDisplayIdMath() {
    check(displayedMarketProductId(1L) == -1_000_000_001L, "listingId=1 negative offset");
    check(displayedMarketProductId(42L) == -1_000_000_042L, "listingId=42 negative offset");
    expectIllegalArgument(() -> displayedMarketProductId(0L), "listingId=0 rejected");
    expectIllegalArgument(() -> displayedMarketProductId(-5L), "negative listingId rejected");
  }

  private static void verifySqliteLifecycle() {
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      createSelfTestTables(conn);
      seedEscrowEnchant(conn, 9001L, 0, "Enchant_Atk_01", 0L);
      seedEscrowEnchant(conn, 9001L, 1, "Enchant_Crit_02", -1_000_000_001L);

      int bound = bindListingEnchants(conn, 101L, 77L, 9001L);
      long expectedDisplay = displayedMarketProductId(77L);
      check(bound == 2, "both escrow enchant slots bound");
      check(
          EnchantService.loadMarketEnchantIds(conn, expectedDisplay).size() == 2,
          "market enchant query returns both bound slots");

      seedInventoryEnchant(conn, 202L, 500L, 0, "Enchant_Atk_01", expectedDisplay);
      int cleared = clearRestoredMarketProductId(conn, 202L, 500L);
      check(cleared == 1, "stale restored market_product_id cleared");
      check(clearRestoredMarketProductId(conn, 202L, 500L) == 0, "clear is idempotent");
      check(readInventoryMarketProductId(conn, 202L, 500L, 0) == 0L, "restored ID is strictly 0");

      check(bindListingEnchants(conn, 101L, 78L, 9999L) == 0, "unenchanted item bind returns 0");
      expectIllegalArgument(
          () -> bindListingEnchants(conn, 0L, 77L, 9001L), "non-positive sellerId rejected");
      expectIllegalArgument(
          () -> clearRestoredMarketProductId(conn, 202L, 0L), "non-positive inventoryId rejected");
    } catch (SQLException failure) {
      throw new IllegalStateException("L077_AuctionEnchantBindingGuard selfTest SQLite failure", failure);
    }
  }

  private static void createSelfTestTables(Connection conn) throws SQLException {
    EnchantService.ensureSchema(conn);
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE economy_escrow_enchants ("
              + "item_uid INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL,"
              + "grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '',"
              + "increase_type TEXT NOT NULL DEFAULT 'PLUS',"
              + "stat_value REAL NOT NULL DEFAULT 0.0, relative_rate REAL NOT NULL DEFAULT 0.0,"
              + "market_product_id INTEGER NOT NULL DEFAULT 0, applied_at INTEGER NOT NULL,"
              + "PRIMARY KEY(item_uid, slot_index)) STRICT");
    }
  }

  private static void seedEscrowEnchant(
      Connection conn, long itemUid, int slot, String enchantId, long marketProductId)
      throws SQLException {
    String sql =
        "INSERT INTO economy_escrow_enchants(item_uid,slot_index,enchant_id,scroll_item_id,"
            + "market_product_id,applied_at) VALUES(?,?,?,'Scroll_Test',?,1740000000)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, itemUid);
      ps.setInt(2, slot);
      ps.setString(3, enchantId);
      ps.setLong(4, marketProductId);
      ps.executeUpdate();
    }
  }

  private static void seedInventoryEnchant(
      Connection conn, long charId, long invId, int slot, String enchantId, long marketProductId)
      throws SQLException {
    String sql =
        "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
            + "scroll_item_id,market_product_id,applied_at) VALUES(?,?,?,?,'Scroll_Test',?,1740000000)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setLong(2, invId);
      ps.setInt(3, slot);
      ps.setString(4, enchantId);
      ps.setLong(5, marketProductId);
      ps.executeUpdate();
    }
  }

  private static long readInventoryMarketProductId(
      Connection conn, long charId, long invId, int slot) throws SQLException {
    String sql =
        "SELECT market_product_id FROM character_item_enchants "
            + "WHERE character_id=? AND inventory_id=? AND slot_index=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setLong(2, invId);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "inventory enchant row must exist");
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingCheck {
    void run() throws Exception;
  }

  private static void expectIllegalArgument(ThrowingCheck action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(label + " threw unexpected exception: " + unexpected, unexpected);
    }
    throw new AssertionError("Expected IllegalArgumentException: " + label);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L077_AuctionEnchantBindingGuard selfTest failed: " + message);
    }
  }

  public static void main(String[] args) {
    selfTest();
    System.out.println("PASS L077_AuctionEnchantBindingGuard.selfTest");
  }
}
