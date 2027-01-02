// 【模块职责】复现主干拍卖软删除绕过与实例绑定材料洗白，并验证 L077_AuctionActorLifecycleGuard 全向量拦截与旧库兼容。
// 【上游入口与下游输出】独立 main 入口在临时 SQLite 库中执行 Phase9Auction、AuctionEscrow 基线探针与防线胶囊断言。
// 【线程模型与不变量】每个场景使用独立临时目录数据库并自动关闭；验证软删/硬删/绑定均被拦截，活跃未绑定与缺列旧库正常放行。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L077_AuctionActorLifecycleGuard 或完成统一接线后，运行本测试确认全量通过。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.AuctionEscrow;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.redteam.guards.L077_AuctionActorLifecycleGuard;

/**
 * Live exploit reproduction and guard verification suite for L077 soft-deleted auction bypasses
 * and instance-bound material laundering.
 */
public final class L077_SoftDeletedAuctionBypassTest {
  private static final long BASE_EPOCH_SEC = 1_740_000_000L;
  private static int assertions;

  private L077_SoftDeletedAuctionBypassTest() {}

  public static void main(String[] args) throws Exception {
    verifyPhase9AuctionSoftDeleteBidLock();
    verifyAuctionEscrowSoftDeleteBypassAndOrphanEscape();
    verifyAuctionEscrowBoundMaterialLaundering();
    verifyGuardControlGroupAndLegacySchema();
    System.out.println("PASS: L077_SoftDeletedAuctionBypassTest assertions=" + assertions);
  }

  private static void verifyPhase9AuctionSoftDeleteBidLock() throws Exception {
    try (Database db = openFreshDb("l077-p9-softdel-")) {
      addCharacter(db, 1L, "seller1", "ActiveSeller", 10_000L, null);
      addCharacter(db, 2L, "softbidder", "SoftDeletedBidder", 50_000L, "2026-01-01T00:00:00Z");
      addCharacter(db, 3L, "softseller", "SoftDeletedSeller", 10_000L, "2026-01-01T00:00:00Z");
      insertBlade(db, 1L, 1, 0, 10_001L);
      insertBlade(db, 3L, 2, 0, 10_002L);

      var listing = Phase9Auction.listItem(db, 1L, 0, 0, 1, 10_000L, 500L, 1, BASE_EPOCH_SEC);
      long listingId = listing.listingId();

      // Baseline trunk reproduction: soft-deleted bidder can placeBid and lock out seller cancel.
      var bidListing = Phase9Auction.placeBid(db, 2L, listingId, 600L, BASE_EPOCH_SEC + 10L);
      check(bidListing.currentBidderId() == 2L && bidListing.currentBid() == 600L,
          "baseline: soft-deleted bidder unexpectedly succeeded in placeBid");
      assertThrowsIllegalArgument(
          () -> Phase9Auction.cancelListing(db, 1L, listingId, BASE_EPOCH_SEC + 20L),
          "baseline: active seller locked out of cancelListing by soft-deleted bidder");

      // On expiry, settleBidExpired checks isCharacterActive -> forces listing to EXPIRED.
      var report = Phase9Auction.settleExpiredListings(db, listing.expiresAt() + 5L);
      check(report.expiredReturned() == 1 && report.wonSettled() == 0,
          "baseline: soft-deleted bid forces listing into EXPIRED instead of WON");

      // Baseline trunk reproduction: soft-deleted seller can listItem/cancelListing; soft-deleted buyer can buyout.
      var zombieListing = Phase9Auction.listItem(db, 3L, 0, 0, 1, 5_000L, 100L, 1, BASE_EPOCH_SEC);
      check("ACTIVE".equals(zombieListing.status()),
          "baseline: soft-deleted seller unexpectedly succeeded in listItem");
      var cancelled = Phase9Auction.cancelListing(db, 3L, zombieListing.listingId(), BASE_EPOCH_SEC + 5L);
      check("CANCELLED".equals(cancelled.status()),
          "baseline: soft-deleted seller unexpectedly succeeded in cancelListing");
      insertBlade(db, 1L, 3, 1, 10_003L);
      var buyoutListing = Phase9Auction.listItem(db, 1L, 0, 1, 1, 4_000L, 100L, 1, BASE_EPOCH_SEC);
      var settlement = Phase9Auction.buyout(db, 2L, buyoutListing.listingId(), BASE_EPOCH_SEC + 15L);
      check("SOLD".equals(settlement.status()) && settlement.buyerId() == 2L,
          "baseline: soft-deleted buyer unexpectedly succeeded in buyout");

      // Guard verification: blocks soft-deleted actors, allows active seller.
      TradeModels.runImmediate(db, conn -> {
        L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 1L);
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 2L),
            "guard must reject soft-deleted bidder");
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 3L),
            "guard must reject soft-deleted seller");
        return null;
      });
      System.out.println("[BASELINE+GUARD] Phase9Auction soft-delete bid-lock & entry bypass verified");
    }
  }

  private static void verifyAuctionEscrowSoftDeleteBypassAndOrphanEscape() throws Exception {
    try (Database db = openFreshDb("l077-escrow-softdel-")) {
      addCharacter(db, 10L, "softmat", "SoftMatSeller", 5_000L, "2026-01-01T00:00:00Z");
      addCharacter(db, 11L, "active11", "ActiveSeller11", 5_000L, null);
      addCharacter(db, 12L, "softbuy", "SoftBuyer12", 50_000L, "2026-01-01T00:00:00Z");
      long softMatRow = insertMaterial(db, 10L, 0, 20_001L, 5, 0);
      long escapeMatRow = insertMaterial(db, 11L, 0, 20_002L, 4, 0);
      long buyMatRow = insertMaterial(db, 11L, 1, 20_003L, 3, 0);
      long expires = BASE_EPOCH_SEC + 3_600L;

      // Baseline 1: soft-deleted seller registers zombie material listing.
      TradeModels.runImmediate(db, conn -> {
        AuctionEscrow.register(conn, 10L, softMatRow, 5, 100L, expires);
        return null;
      });
      long zombieOid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=10");
      check(zombieOid > 0L, "baseline: soft-deleted seller created zombie escrow listing");

      // Baseline 2: active seller registers, gets soft-deleted, then cancels to escape orphan forfeit.
      TradeModels.runImmediate(db, conn -> {
        AuctionEscrow.register(conn, 11L, escapeMatRow, 4, 100L, expires);
        return null;
      });
      long escapeOid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=11");
      exec(db, "UPDATE game_character SET delete_at='2026-01-02T00:00:00Z' WHERE id=11");
      TradeModels.runImmediate(db, conn -> {
        AuctionEscrow.settle(conn, 11L, escapeOid, 4, BASE_EPOCH_SEC + 10L, true);
        return null;
      });
      check(scalar(db, "SELECT count(*) FROM p9_trades WHERE oid=?", escapeOid) == 0L,
          "baseline: soft-deleted seller escaped orphan forfeit via settle(cancel=true)");

      // Baseline 3: soft-deleted buyer purchases active seller's listing.
      exec(db, "UPDATE game_character SET delete_at=NULL WHERE id=11");
      TradeModels.runImmediate(db, conn -> {
        AuctionEscrow.register(conn, 11L, buyMatRow, 3, 200L, expires);
        return null;
      });
      long buyOid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=11");
      TradeModels.runImmediate(db, conn -> {
        AuctionEscrow.settle(conn, 12L, buyOid, 3, BASE_EPOCH_SEC + 20L, false);
        return null;
      });
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=12") == 1L,
          "baseline: soft-deleted buyer unexpectedly succeeded in AuctionEscrow.settle(buy)");

      // Guard blocks soft-deleted cancel/register/buy; zombie listing then forfeits on expiry.
      TradeModels.runImmediate(db, conn -> {
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 10L),
            "guard must block soft-deleted seller register/cancel");
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 12L),
            "guard must block soft-deleted buyer settle");
        L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 11L);
        return null;
      });
      int returned = AuctionEscrow.expireListings(db, expires + 10L, 10);
      check(returned == 0, "expired zombie listing must forfeit instead of returning mail");
      check(scalar(db, "SELECT count(*) FROM economy_auction_escrow WHERE oid=?", zombieOid) == 0L,
          "zombie escrow row cleared after orphan forfeiture");
      System.out.println("[BASELINE+GUARD] AuctionEscrow zombie listing & orphan escape verified");
    }
  }

  private static void verifyAuctionEscrowBoundMaterialLaundering() throws Exception {
    try (Database db = openFreshDb("l077-escrow-bound-")) {
      addCharacter(db, 21L, "seller21", "BoundSeller", 5_000L, null);
      addCharacter(db, 22L, "buyer22", "BoundBuyer", 50_000L, null);
      long boundRow = insertMaterial(db, 21L, 0, 30_001L, 5, 1);
      long unboundRow = insertMaterial(db, 21L, 1, 30_002L, 5, 0);
      long nullBoundRow = insertMaterialNullBound(db, 21L, 2, 30_003L, 5);

      // Guard rejects is_bound=1, allows is_bound=0 and is_bound IS NULL, rejects wrong owner.
      TradeModels.runImmediate(db, conn -> {
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireUnboundMaterialRow(conn, 21L, boundRow),
            "guard must reject instance-bound material (is_bound=1)");
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireUnboundInventoryRow(conn, 21L, boundRow),
            "guard alias must reject instance-bound material (is_bound=1)");
        L077_AuctionActorLifecycleGuard.requireUnboundMaterialRow(conn, 21L, unboundRow);
        L077_AuctionActorLifecycleGuard.requireUnboundMaterialRow(conn, 21L, nullBoundRow);
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireUnboundMaterialRow(conn, 22L, unboundRow),
            "guard must reject wrong owner");
        return null;
      });

      // Baseline trunk reproduction: AuctionEscrow.register launders is_bound=1 into is_bound=0.
      long expires = BASE_EPOCH_SEC + 3_600L;
      TradeModels.runImmediate(db, conn -> {
        AuctionEscrow.register(conn, 21L, boundRow, 5, 100L, expires);
        return null;
      });
      long oid = scalar(db, "SELECT oid FROM p9_trades WHERE owner=21");
      TradeModels.runImmediate(db, conn -> {
        AuctionEscrow.settle(conn, 22L, oid, 5, BASE_EPOCH_SEC + 10L, false);
        return null;
      });
      long buyerBound = scalar(db, "SELECT COALESCE(is_bound,0) FROM character_inventory WHERE character_id=22");
      check(buyerBound == 0L,
          "baseline: instance-bound material laundered into unbound row (is_bound=0) for buyer");
      System.out.println("[BASELINE+GUARD] AuctionEscrow is_bound=1 laundering verified");
    }
  }

  private static void verifyGuardControlGroupAndLegacySchema() throws Exception {
    try (Database db = openFreshDb("l077-control-")) {
      addCharacter(db, 31L, "active31", "Active31", 1_000L, null);
      TradeModels.runImmediate(db, conn -> {
        L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 31L);
        check(L077_AuctionActorLifecycleGuard.isCharacterActive(conn, 31L), "active character true");
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 999L),
            "hard-deleted/missing character rejected");
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 0L),
            "zero characterId rejected");
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireUnboundMaterialRow(conn, 31L, 9999L),
            "missing inventory row rejected");
        return null;
      });
    }

    // Lightweight SQLite schema without delete_at or is_bound columns.
    Path dir = Files.createTempDirectory("l077-legacy-schema-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database legacyDb = new Database(dir.resolve("legacy.db").toString(), SoloBalance.from(props))) {
      exec(legacyDb, "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER)");
      exec(legacyDb, "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY, character_id INTEGER, item_id TEXT)");
      exec(legacyDb, "INSERT INTO game_character(id,name,gold) VALUES(1,'LegacyHero',5000)");
      exec(legacyDb, "INSERT INTO character_inventory(id,character_id,item_id) VALUES(100,1,'Material_Ore_01')");

      TradeModels.runImmediate(legacyDb, conn -> {
        check(!TradeModels.columnExists(conn, "game_character", "delete_at"), "legacy has no delete_at");
        check(!TradeModels.columnExists(conn, "character_inventory", "is_bound"), "legacy has no is_bound");
        L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 1L);
        L077_AuctionActorLifecycleGuard.requireUnboundMaterialRow(conn, 1L, 100L);
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireActiveCharacter(conn, 2L),
            "legacy schema still rejects missing character");
        assertThrowsIllegalArgument(
            () -> L077_AuctionActorLifecycleGuard.requireUnboundMaterialRow(conn, 1L, 101L),
            "legacy schema still rejects missing inventory row");
        return null;
      });
      System.out.println("[GUARD] Control group & legacy schema degradation verified");
    }
  }

  private static Database openFreshDb(String prefix) throws Exception {
    Path dir = Files.createTempDirectory(prefix);
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dir.resolve("l077.db").toString(), SoloBalance.from(props));
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    exec(db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
            + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 95.0, stack_count INTEGER DEFAULT 1,"
            + "equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
            + "option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0,"
            + "is_bound INTEGER DEFAULT 0)");
    exec(db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY AUTOINCREMENT, Id TEXT, MarketCategory TEXT,"
            + "ItemLevel INTEGER, Grade TEXT, BindType TEXT DEFAULT 'NONE',"
            + "InventoryTab TEXT DEFAULT 'EQUIP_TAB', MaxStackCount INTEGER DEFAULT 1,"
            + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
    exec(db,
        "CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
            + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(db,
        "INSERT INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab,MaxStackCount) VALUES "
            + "(10,'Equip_Blade_01','Weapon',60,'RARE','NONE','EQUIP_TAB',1),"
            + "(13,'Material_Ore_01','040500',1,'LOW','NONE','MATERIAL_TAB',99)");
    return db;
  }

  private static void addCharacter(
      Database db, long id, String login, String name, long gold, String deleteAt) throws Exception {
    try (Connection conn = db.open()) {
      updateSql(conn, "INSERT INTO account(id,login,password_hash) VALUES(?,?,'')", id, login);
      updateSql(conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
              + "VALUES(?,?,0,?,1,70,?,?)",
          id, id, name, gold, deleteAt);
    }
  }

  private static void insertBlade(
      Database db, long characterId, int slotKey, int slotIndex, long serial) throws Exception {
    try (Connection conn = db.open()) {
      updateSql(conn,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,is_bound) "
              + "VALUES(?,?,?,?,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,0,0)",
          characterId, slotKey, slotIndex, serial);
    }
  }

  private static long insertMaterial(
      Database db, long owner, int slot, long serial, int qty, int isBound) throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "enhance_level,option_choice,is_bound) "
            + "VALUES(?,?,?,?,0,'Material_Ore_01',13,'LOW',0.0,?,0,3,0,NULL,?) RETURNING id";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, 10 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setInt(5, qty);
      ps.setInt(6, isBound);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "insertMaterial returned row id");
        return rs.getLong(1);
      }
    }
  }

  private static long insertMaterialNullBound(
      Database db, long owner, int slot, long serial, int qty) throws Exception {
    String sql =
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
            + "enhance_level,option_choice,is_bound) "
            + "VALUES(?,?,?,?,0,'Material_Ore_01',13,'LOW',0.0,?,0,3,0,NULL,NULL) RETURNING id";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, 10 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setInt(5, qty);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "insertMaterialNullBound returned row id");
        return rs.getLong(1);
      }
    }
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
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void assertThrowsIllegalArgument(ThrowingAction action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }
}
