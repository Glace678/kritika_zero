// 【职责】实弹回归验证 L077 拍卖附魔商品编号漏绑、买断/撤单残留、二次转手串号及防线胶囊全链路不变量。
// 【上下游】独立 main 入口在临时 SQLite 库中驱动 Phase9Auction、EnchantService 与 L077_AuctionEnchantBindingGuard 并断言落库状态。
// 【线程与不变量】每次运行使用独立临时目录数据库并在 try-with-resources 中关闭；验证上架绑负偏移号、还原入包清零为 0。
// 【验证入口】编译 server.jar 后执行 org.jfzr.redteam.race.L077_AuctionEnchantDesyncTest。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.redteam.guards.L077_AuctionEnchantBindingGuard;

/**
 * End-to-end regression suite for L077 auction enchant {@code market_product_id} desync and guard.
 */
public final class L077_AuctionEnchantDesyncTest {
  private static final long BASE_EPOCH_SEC = 1_740_000_000L;
  private static final long SELLER_ID = 1L;
  private static final long BUYER_ID = 2L;
  private static final long SECOND_BUYER_ID = 3L;
  private static int assertions;

  private L077_AuctionEnchantDesyncTest() {}

  public static void main(String[] args) throws Exception {
    L077_AuctionEnchantBindingGuard.selfTest();
    Path dir = Files.createTempDirectory("l077-auction-enchant-desync-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dir.resolve("l077_enchant.db").toString(), SoloBalance.from(props))) {
      seedBaseSchema(db);
      probeBaselineMissingBindBuyoutLeakAndResaleCrossId(db);
      verifyGuardedBuyoutClearAndResaleRebind(db);
      verifyGuardedCancelClearLifecycle(db);
      verifyUnenchantedAndBoundaryGuards(db);
    }
    System.out.println("PASS: L077_AuctionEnchantDesyncTest assertions=" + assertions);
  }

  /**
   * Probes the three unpatched baseline defects in sequence:
   * 1) Phase9Auction.listItem leaves economy_escrow_enchants.market_product_id == 0 (missing bind).
   * 2) After binding + buyout, EscrowMetadataSnapshot.restoreEnchants leaks old market_product_id.
   * 3) Re-listing via Phase9Auction.listItem carries the stale old listing display ID (cross-ID).
   */
  private static void probeBaselineMissingBindBuyoutLeakAndResaleCrossId(Database db)
      throws Exception {
    long invId = insertEnchantedBlade(db, SELLER_ID, 10, 0, 20_001L, "Enchant_Atk_Baseline");
    check(readInvMarketProductId(db, SELLER_ID, invId) == 0L, "fresh bag enchant starts at 0");

    var listing1 =
        Phase9Auction.listItem(db, SELLER_ID, 0, 0, 1, 10_000L, 1_000L, 1, BASE_EPOCH_SEC);
    long displayedId1 = L077_AuctionEnchantBindingGuard.displayedMarketProductId(listing1.listingId());

    // Baseline Probe 1: Phase9Auction.listItem omits EnchantService.bindMarketProductEnchants.
    check(
        readEscrowMarketProductId(db, listing1.itemUid()) == 0L,
        "baseline probe 1: listItem leaves escrow market_product_id == 0");
    check(
        loadMarketEnchants(db, displayedId1).isEmpty(),
        "baseline probe 1: market search returns empty enchants before binding");

    // Simulate 0x7373 / guard binding on listing1 so buyout restoration can be probed.
    check(bindViaGuard(db, SELLER_ID, listing1.listingId(), listing1.itemUid()) == 1, "listing1 bound");
    check(
        "Enchant_Atk_Baseline".equals(loadMarketEnchants(db, displayedId1).get(0)),
        "listing1 market search returns enchant after guard binding");

    long buyerInvId = probeBaselineBuyoutLeak(db, listing1.listingId(), listing1.itemUid(), displayedId1);
    probeBaselineSecondaryResaleCrossId(db, buyerInvId, displayedId1);
  }

  private static long probeBaselineBuyoutLeak(
      Database db, long listingId1, long itemUid1, long displayedId1) throws Exception {
    Phase9Auction.buyout(db, BUYER_ID, listingId1, BASE_EPOCH_SEC + 10L);
    long buyerInvId = findInventoryIdBySerial(db, BUYER_ID, itemUid1);
    check(readEscrowEnchantCount(db, itemUid1) == 0L, "buyout clears economy_escrow_enchants");
    check(
        readInvMarketProductId(db, BUYER_ID, buyerInvId) == displayedId1,
        "baseline probe 2: buyout leaks stale market_product_id == displayedId1 in buyer bag");
    check(
        "Enchant_Atk_Baseline".equals(loadMarketEnchants(db, displayedId1).get(0)),
        "baseline probe 2: old listing display ID still leaks bought-out item enchant");
    return buyerInvId;
  }

  private static void probeBaselineSecondaryResaleCrossId(
      Database db, long buyerInvId, long displayedId1) throws Exception {
    int buyerSlot = findInventorySlot(db, BUYER_ID, buyerInvId);
    var listing2 =
        Phase9Auction.listItem(db, BUYER_ID, 0, buyerSlot, 1, 12_000L, 1_500L, 1, BASE_EPOCH_SEC + 20L);
    long displayedId2 = L077_AuctionEnchantBindingGuard.displayedMarketProductId(listing2.listingId());
    check(displayedId2 != displayedId1, "secondary listing receives distinct display ID");
    check(
        readEscrowMarketProductId(db, listing2.itemUid()) == displayedId1,
        "baseline probe 3: secondary listItem carries stale displayedId1 (cross-ID corruption)");
    check(
        loadMarketEnchants(db, displayedId2).isEmpty(),
        "baseline probe 3: new listing display ID returns empty enchants");
    check(
        "Enchant_Atk_Baseline".equals(loadMarketEnchants(db, displayedId1).get(0)),
        "baseline probe 3: old listing display ID falsely matches secondary listing enchant");

    Phase9Auction.cancelListing(db, BUYER_ID, listing2.listingId(), BASE_EPOCH_SEC + 30L);
    long returnedId = findInventoryIdBySerial(db, BUYER_ID, listing2.itemUid());
    clearViaGuard(db, BUYER_ID, returnedId);
  }

  /**
   * Verifies full guarded lifecycle across multi-slot enchants:
   * listItem + bindListingEnchants -> buyout + clearRestoredMarketProductId -> resale + bind.
   */
  private static void verifyGuardedBuyoutClearAndResaleRebind(Database db) throws Exception {
    long invId = insertBlade(db, SELLER_ID, 20, 1, 20_002L);
    insertEnchantRow(db, SELLER_ID, invId, 0, "Enchant_Atk_Guarded", 0L);
    insertEnchantRow(db, SELLER_ID, invId, 1, "Enchant_Crit_Guarded", 0L);

    var listingA =
        Phase9Auction.listItem(db, SELLER_ID, 0, 1, 1, 15_000L, 2_000L, 1, BASE_EPOCH_SEC + 100L);
    long displayA = L077_AuctionEnchantBindingGuard.displayedMarketProductId(listingA.listingId());
    check(bindViaGuard(db, SELLER_ID, listingA.listingId(), listingA.itemUid()) == 2, "listingA binds 2");
    check(
        readEscrowMarketProductId(db, listingA.itemUid()) == displayA,
        "guarded listingA escrow market_product_id equals -FULL_LISTING_OFFSET - listingId");
    assertTwoGuardedEnchants(loadMarketEnchants(db, displayA), "listingA");

    Phase9Auction.buyout(db, BUYER_ID, listingA.listingId(), BASE_EPOCH_SEC + 110L);
    long buyerInvId = findInventoryIdBySerial(db, BUYER_ID, listingA.itemUid());
    check(clearViaGuard(db, BUYER_ID, buyerInvId) == 2, "guard clears both restored rows");
    check(clearViaGuard(db, BUYER_ID, buyerInvId) == 0, "guard clear is idempotent");
    check(readNonZeroInvEnchantCount(db, BUYER_ID, buyerInvId) == 0L, "restored ID strictly 0");
    check(loadMarketEnchants(db, displayA).isEmpty(), "displayA empty after buyer restore clear");

    verifyGuardedResaleAndSecondBuyout(db, buyerInvId, displayA);
  }

  private static void verifyGuardedResaleAndSecondBuyout(
      Database db, long buyerInvId, long oldDisplayA) throws Exception {
    int buyerSlot = findInventorySlot(db, BUYER_ID, buyerInvId);
    var listingB =
        Phase9Auction.listItem(db, BUYER_ID, 0, buyerSlot, 1, 18_000L, 2_500L, 1, BASE_EPOCH_SEC + 120L);
    long displayB = L077_AuctionEnchantBindingGuard.displayedMarketProductId(listingB.listingId());
    check(bindViaGuard(db, BUYER_ID, listingB.listingId(), listingB.itemUid()) == 2, "listingB binds 2");
    check(readEscrowMarketProductId(db, listingB.itemUid()) == displayB, "resale escrow == displayB");
    assertTwoGuardedEnchants(loadMarketEnchants(db, displayB), "listingB");
    check(loadMarketEnchants(db, oldDisplayA).isEmpty(), "oldDisplayA remains empty (zero cross-ID)");

    Phase9Auction.buyout(db, SECOND_BUYER_ID, listingB.listingId(), BASE_EPOCH_SEC + 130L);
    long secondBuyerInvId = findInventoryIdBySerial(db, SECOND_BUYER_ID, listingB.itemUid());
    check(clearViaGuard(db, SECOND_BUYER_ID, secondBuyerInvId) == 2, "second buyout clear == 2");
    check(readNonZeroInvEnchantCount(db, SECOND_BUYER_ID, secondBuyerInvId) == 0L, "second bag == 0");
    check(loadMarketEnchants(db, displayB).isEmpty(), "displayB empty after second buyout clear");
  }

  private static void assertTwoGuardedEnchants(Map<Integer, String> enchants, String label) {
    check(
        enchants.size() == 2
            && "Enchant_Atk_Guarded".equals(enchants.get(0))
            && "Enchant_Crit_Guarded".equals(enchants.get(1)),
        label + " market search returns both guarded enchants");
  }

  private static void verifyGuardedCancelClearLifecycle(Database db) throws Exception {
    long invId = insertEnchantedBlade(db, SELLER_ID, 30, 2, 20_003L, "Enchant_Cancel_Test");
    check(invId > 0L, "seeded cancel test blade");

    var listing =
        Phase9Auction.listItem(db, SELLER_ID, 0, 2, 1, 9_000L, 500L, 1, BASE_EPOCH_SEC + 200L);
    long displayId = L077_AuctionEnchantBindingGuard.displayedMarketProductId(listing.listingId());
    check(bindViaGuard(db, SELLER_ID, listing.listingId(), listing.itemUid()) == 1, "cancel bind == 1");
    check(
        "Enchant_Cancel_Test".equals(loadMarketEnchants(db, displayId).get(0)),
        "cancel listing visible in market search before cancel");

    Phase9Auction.cancelListing(db, SELLER_ID, listing.listingId(), BASE_EPOCH_SEC + 210L);
    long restoredId = findInventoryIdBySerial(db, SELLER_ID, listing.itemUid());
    check(
        readInvMarketProductId(db, SELLER_ID, restoredId) == displayId,
        "baseline cancel restore also leaks stale market_product_id");

    check(clearViaGuard(db, SELLER_ID, restoredId) == 1, "guard clears cancelled item enchant");
    check(
        readInvMarketProductId(db, SELLER_ID, restoredId) == 0L,
        "cancelled item market_product_id strictly 0 after guard clear");
    check(
        loadMarketEnchants(db, displayId).isEmpty(),
        "cancelled displayId returns empty after guard clear");
  }

  private static void verifyUnenchantedAndBoundaryGuards(Database db) throws Exception {
    long plainInvId = insertBlade(db, SELLER_ID, 40, 3, 20_004L);
    check(plainInvId > 0L, "seeded unenchanted blade");

    var listing =
        Phase9Auction.listItem(db, SELLER_ID, 0, 3, 1, 5_000L, 500L, 1, BASE_EPOCH_SEC + 300L);
    check(
        bindViaGuard(db, SELLER_ID, listing.listingId(), listing.itemUid()) == 0,
        "unenchanted listing bind returns 0 without error");
    Phase9Auction.cancelListing(db, SELLER_ID, listing.listingId(), BASE_EPOCH_SEC + 310L);
    long restoredPlainId = findInventoryIdBySerial(db, SELLER_ID, listing.itemUid());
    check(
        clearViaGuard(db, SELLER_ID, restoredPlainId) == 0,
        "unenchanted restore clear returns 0 without error");

    expectThrows(
        IllegalArgumentException.class,
        () -> L077_AuctionEnchantBindingGuard.displayedMarketProductId(0L),
        "listingId=0 rejected");
    expectThrows(
        NullPointerException.class,
        () -> L077_AuctionEnchantBindingGuard.bindListingEnchants(null, SELLER_ID, 1L, 1L),
        "null conn on bind rejected");
    expectThrows(
        NullPointerException.class,
        () -> L077_AuctionEnchantBindingGuard.clearRestoredMarketProductId(null, SELLER_ID, 1L),
        "null conn on clear rejected");
  }

  private static int bindViaGuard(Database db, long sellerId, long listingId, long itemUid)
      throws Exception {
    return TradeModels.runImmediate(
        db, conn -> L077_AuctionEnchantBindingGuard.bindListingEnchants(conn, sellerId, listingId, itemUid));
  }

  private static int clearViaGuard(Database db, long ownerId, long inventoryId) throws Exception {
    return TradeModels.runImmediate(
        db, conn -> L077_AuctionEnchantBindingGuard.clearRestoredMarketProductId(conn, ownerId, inventoryId));
  }

  private static Map<Integer, String> loadMarketEnchants(Database db, long displayedProductId)
      throws Exception {
    try (Connection conn = db.open()) {
      return EnchantService.loadMarketEnchantIds(conn, displayedProductId);
    }
  }

  private static void seedBaseSchema(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
    addCharacter(db, SELLER_ID, "seller_l077", "SellerL077", 50_000L);
    addCharacter(db, BUYER_ID, "buyer_l077", "BuyerL077", 100_000L);
    addCharacter(db, SECOND_BUYER_ID, "buyer2_l077", "BuyerTwoL077", 100_000L);
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 95.0, stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, MarketCategory TEXT,"
            + "ItemLevel INTEGER, Grade TEXT, BindType TEXT DEFAULT 'NONE',"
            + "InventoryTab TEXT DEFAULT 'EQUIP_TAB', MaxStackCount INTEGER DEFAULT 1,"
            + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab) "
            + "VALUES (10,'Equip_Blade_01','Weapon',60,'RARE','NONE','EQUIP_TAB')");
  }

  private static void addCharacter(
      Database db, long id, String login, String name, long gold) throws Exception {
    try (Connection conn = db.open()) {
      updateSql(conn, "INSERT INTO account(id,login,password_hash) VALUES(?,?,'')", id, login);
      updateSql(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
              + "VALUES(?,?,0,?,1,70,?)",
          id, id, name, gold);
    }
  }

  private static long insertEnchantedBlade(
      Database db, long charId, int slotKey, int slotIndex, long serial, String enchantId)
      throws Exception {
    long invId = insertBlade(db, charId, slotKey, slotIndex, serial);
    insertEnchantRow(db, charId, invId, 0, enchantId, 0L);
    return invId;
  }

  private static long insertBlade(
      Database db, long characterId, int slotKey, int slotIndex, long serial) throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
            + "VALUES(?,?,?,?,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7) RETURNING id";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotKey);
      ps.setInt(3, slotIndex);
      ps.setLong(4, serial);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "blade insert must return id");
        return rs.getLong(1);
      }
    }
  }

  private static void insertEnchantRow(
      Database db, long charId, long invId, int slot, String enchantId, long marketProductId)
      throws Exception {
    try (Connection conn = db.open()) {
      updateSql(
          conn,
          "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
              + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,"
              + "market_product_id,applied_at) "
              + "VALUES(?,?,?,?,'Scroll_Atk_01','RARE','ATK','PLUS',120.0,0.0,?,?)",
          charId, invId, slot, enchantId, marketProductId, BASE_EPOCH_SEC);
    }
  }

  private static long readEscrowMarketProductId(Database db, long itemUid) throws Exception {
    return scalar(
        db,
        "SELECT market_product_id FROM economy_escrow_enchants WHERE item_uid=? ORDER BY slot_index LIMIT 1",
        itemUid);
  }

  private static long readEscrowEnchantCount(Database db, long itemUid) throws Exception {
    return scalar(db, "SELECT count(*) FROM economy_escrow_enchants WHERE item_uid=?", itemUid);
  }

  private static long readInvMarketProductId(Database db, long charId, long invId) throws Exception {
    return scalar(
        db,
        "SELECT market_product_id FROM character_item_enchants "
            + "WHERE character_id=? AND inventory_id=? ORDER BY slot_index LIMIT 1",
        charId, invId);
  }

  private static long readNonZeroInvEnchantCount(Database db, long charId, long invId)
      throws Exception {
    return scalar(
        db,
        "SELECT count(*) FROM character_item_enchants "
            + "WHERE character_id=? AND inventory_id=? AND market_product_id != 0",
        charId, invId);
  }

  private static long findInventoryIdBySerial(Database db, long charId, long itemUid)
      throws Exception {
    long serialLo = itemUid & 0xFFFFFFFFL;
    long serialHi = (itemUid >>> 32) & 0xFFFFFFFFL;
    long id =
        scalar(
            db,
            "SELECT id FROM character_inventory "
                + "WHERE character_id=? AND (item_serial & 4294967295)=? "
                + "AND (COALESCE(item_serial_hi,0) & 4294967295)=? LIMIT 1",
            charId, serialLo, serialHi);
    check(id > 0L, "restored inventory row must exist for uid=" + itemUid);
    return id;
  }

  private static int findInventorySlot(Database db, long charId, long invId) throws Exception {
    long slot =
        scalar(
            db, "SELECT slot_index FROM character_inventory WHERE character_id=? AND id=?", charId, invId);
    check(slot >= 0L, "inventory slot must exist for id=" + invId);
    return (int) slot;
  }

  private static void updateSql(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expectedType, ThrowingAction action, String label) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expectedType.isInstance(thrown)) {
        assertions++;
        return;
      }
      throw new AssertionError(label + " threw unexpected " + thrown, thrown);
    }
    throw new AssertionError("Expected " + expectedType.getSimpleName() + ": " + label);
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }
}
