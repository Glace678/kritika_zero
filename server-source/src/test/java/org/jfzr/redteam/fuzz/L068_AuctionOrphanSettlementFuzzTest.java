// 【模块职责】L068 拍卖孤儿角色结算防线实弹回归与模糊测试：复现 3 条阻塞路径并验证胶囊兜底、边界契约与金币守恒。
// 【上游入口与下游输出】独立 main 入口在隔离临时 SQLite 上对比基线 Phase9Auction 与 L068_AuctionOrphanSettlementGuard 行为。
// 【线程模型与不变量】独占临时数据库并在结束时自动清理；验证孤儿账本借贷归零、幂等去重与全链路总金币严格守恒。
// 【安全修改指南】编译后以 java -ea org.jfzr.redteam.fuzz.L068_AuctionOrphanSettlementFuzzTest 运行。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.redteam.guards.L068_AuctionOrphanSettlementGuard;
import org.jfzr.redteam.guards.L068_AuctionOrphanSettlementGuard.Outcome;

public final class L068_AuctionOrphanSettlementFuzzTest {
  private static final long BASE_NOW_SEC = 1_740_000_000L;
  private static int assertions;
  private static long nextSerial = 20_000L;

  private L068_AuctionOrphanSettlementFuzzTest() {}

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l068-auction-orphan-fuzz-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dir.resolve("l068_orphan.db").toString(), SoloBalance.from(props))) {
      seedBaseSchema(db);
      testPath1OrphanHighBidderBlocksPlaceBid(db);
      testPath2OrphanHighBidderBlocksBuyout(db);
      testPath3OrphanSellerBlocksBuyout(db);
      testEdgeCasesAndIdempotency(db);
      testRandomizedConservationFuzz(db);
    } finally {
      cleanupDir(dir);
    }
    System.out.println("PASS L068_AuctionOrphanSettlementFuzzTest assertions=" + assertions);
  }

  private static void testPath1OrphanHighBidderBlocksPlaceBid(Database db) throws Exception {
    insertBlade(db, 1L, 0, nextSerial++);
    long listingId = Phase9Auction.listItem(db, 1L, 0, 0, 1, 10_000L, 100L, 1, BASE_NOW_SEC).listingId();
    long oldBid = 600L;
    long newBid = 1_500L;
    Phase9Auction.placeBid(db, 2L, listingId, oldBid, BASE_NOW_SEC + 10L);
    exec(db, "DELETE FROM game_character WHERE id=2");

    long buyerBefore = goldOf(db, 3L);
    IllegalArgumentException baselineErr =
        expectThrows(
            IllegalArgumentException.class,
            () -> Phase9Auction.placeBid(db, 3L, listingId, newBid, BASE_NOW_SEC + 20L),
            "基线 placeBid 遇孤儿最高出价人应抛 Unknown character");
    check(baselineErr.getMessage().contains("Unknown character"), "基线异常应为 Unknown character");
    check(goldOf(db, 3L) == buyerBefore, "基线回滚后新买家余额不得变化");
    check(Phase9Auction.getListing(db, listingId).currentBidderId() == 2L, "基线回滚后挂牌未推进");

    long orphanBefore = queryOrphanGold(db);
    String sourceKey = "auction:refund:" + listingId + ":" + oldBid;
    Outcome outcome =
        TradeModels.runImmediate(
            db, conn -> executeGuardedPlaceBid(conn, listingId, 2L, oldBid, 3L, newBid, sourceKey));

    check(outcome == Outcome.FORFEITED_TO_ORPHAN, "路径1孤儿前任出价应转入孤儿托管");
    long buyerDelta = goldOf(db, 3L) - buyerBefore;
    long orphanDelta = queryOrphanGold(db) - orphanBefore;
    check(buyerDelta == -newBid && orphanDelta == oldBid, "路径1买家扣款与孤儿托管金额精确一致");
    check(buyerDelta - oldBid + orphanDelta + newBid == 0L, "路径1总金币严格守恒");
    assertBalancedOrphanJournal(db, "escrow:" + sourceKey, oldBid);
    check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=2") == 0L, "硬删角色不得生成邮件");
    var updated = Phase9Auction.getListing(db, listingId);
    check(updated.currentBid() == newBid && updated.currentBidderId() == 3L, "路径1挂牌已正常推进");
    System.out.println("PATH_1_ORPHAN_BIDDER_PLACE_BID: baseline=BLOCKED guard=RECOVERED");
  }

  private static void testPath2OrphanHighBidderBlocksBuyout(Database db) throws Exception {
    addCharacter(db, 20L, "orphan_bidder_2", "OrphanBidder2", 20_000L, null);
    insertBlade(db, 1L, 1, nextSerial++);
    long buyoutPrice = 10_000L;
    long oldBid = 1_800L;
    var listing = Phase9Auction.listItem(db, 1L, 0, 1, 1, buyoutPrice, 100L, 1, BASE_NOW_SEC);
    long listingId = listing.listingId();
    Phase9Auction.placeBid(db, 20L, listingId, oldBid, BASE_NOW_SEC + 30L);
    exec(db, "DELETE FROM game_character WHERE id=20");

    long buyerBefore = goldOf(db, 3L);
    long sellerBefore = goldOf(db, 1L);
    IllegalArgumentException baselineErr =
        expectThrows(
            IllegalArgumentException.class,
            () -> Phase9Auction.buyout(db, 3L, listingId, BASE_NOW_SEC + 40L),
            "基线 buyout 遇孤儿最高出价人应抛 Unknown character");
    check(baselineErr.getMessage().contains("Unknown character"), "路径2基线异常为 Unknown character");
    check(goldOf(db, 3L) == buyerBefore && goldOf(db, 1L) == sellerBefore, "路径2基线回滚余额不变");

    long orphanBefore = queryOrphanGold(db);
    long fee = Phase9Auction.calculateFee(buyoutPrice, listing.feeBps());
    long net = Math.subtractExact(buyoutPrice, fee);
    String refundKey = "auction:refund:" + listingId + ":" + oldBid;
    Outcome[] outcomes =
        TradeModels.runImmediate(
            db,
            conn ->
                executeGuardedBuyout(
                    conn, listingId, 1L, 20L, 3L, buyoutPrice, oldBid, fee, net, refundKey));

    check(outcomes[0] == Outcome.FORFEITED_TO_ORPHAN, "路径2孤儿前任出价转入孤儿托管");
    check(outcomes[1] == Outcome.WALLET_CREDITED, "路径2存活卖家正常钱包入账");
    long buyerDelta = goldOf(db, 3L) - buyerBefore;
    long sellerDelta = goldOf(db, 1L) - sellerBefore;
    long orphanDelta = queryOrphanGold(db) - orphanBefore;
    check(buyerDelta == -buyoutPrice && sellerDelta == net && orphanDelta == oldBid, "路径2三方增量准确");
    check(buyerDelta + sellerDelta + fee == 0L, "路径2买卖手续费金币守恒");
    check(orphanDelta == oldBid, "路径2孤儿托管与原保留出价守恒");
    assertBalancedOrphanJournal(db, "escrow:" + refundKey, oldBid);
    check("SOLD".equals(Phase9Auction.getListing(db, listingId).status()), "路径2挂牌已成交");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=3 AND item_id='Equip_Blade_01'") >= 1L,
        "路径2买家已收到托管物品");
    System.out.println("PATH_2_ORPHAN_BIDDER_BUYOUT: baseline=BLOCKED guard=RECOVERED");
  }

  private static void testPath3OrphanSellerBlocksBuyout(Database db) throws Exception {
    addCharacter(db, 30L, "orphan_seller_3", "OrphanSeller3", 5_000L, null);
    insertBlade(db, 30L, 0, nextSerial++);
    long buyoutPrice = 8_000L;
    var listing = Phase9Auction.listItem(db, 30L, 0, 0, 1, buyoutPrice, 100L, 1, BASE_NOW_SEC);
    long listingId = listing.listingId();
    exec(db, "DELETE FROM game_character WHERE id=30");

    long buyerBefore = goldOf(db, 3L);
    IllegalArgumentException baselineErr =
        expectThrows(
            IllegalArgumentException.class,
            () -> Phase9Auction.buyout(db, 3L, listingId, BASE_NOW_SEC + 50L),
            "基线 buyout 遇孤儿卖家应抛 Unknown character");
    check(baselineErr.getMessage().contains("Unknown character"), "路径3基线异常为 Unknown character");
    check(goldOf(db, 3L) == buyerBefore, "路径3基线回滚买家余额不变");

    long orphanBefore = queryOrphanGold(db);
    long fee = Phase9Auction.calculateFee(buyoutPrice, listing.feeBps());
    long net = Math.subtractExact(buyoutPrice, fee);
    String proceedsKey = "auction:buyout-proceeds:" + listingId;
    Outcome[] outcomes =
        TradeModels.runImmediate(
            db,
            conn ->
                executeGuardedBuyout(
                    conn, listingId, 30L, 0L, 3L, buyoutPrice, 0L, fee, net, null));

    check(outcomes[0] == Outcome.SKIPPED, "路径3无前任出价跳过退款");
    check(outcomes[1] == Outcome.FORFEITED_TO_ORPHAN, "路径3孤儿卖家收益转入孤儿托管");
    long buyerDelta = goldOf(db, 3L) - buyerBefore;
    long orphanDelta = queryOrphanGold(db) - orphanBefore;
    check(buyerDelta == -buyoutPrice && orphanDelta == net, "路径3买家扣款与孤儿收益一致");
    check(buyerDelta + fee + orphanDelta == 0L, "路径3买家+手续费+孤儿托管严格守恒");
    assertBalancedOrphanJournal(db, "escrow:" + proceedsKey, net);
    check(scalar(db, "SELECT count(*) FROM track2_mail WHERE owner=30") == 0L, "硬删卖家不得生成邮件");
    check("SOLD".equals(Phase9Auction.getListing(db, listingId).status()), "路径3挂牌已成交");
    System.out.println("PATH_3_ORPHAN_SELLER_BUYOUT: baseline=BLOCKED guard=RECOVERED");
  }

  private static void testEdgeCasesAndIdempotency(Database db) throws Exception {
    long orphanBefore = queryOrphanGold(db);
    long journalBefore = scalar(db, "SELECT count(*) FROM economy_double_entry_journal");

    // 1. amount == 0 与负数提前返回
    Outcome[] skipped =
        TradeModels.runImmediate(
            db,
            conn ->
                new Outcome[] {
                  L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
                      conn, 999L, 0L, "", "t", "c"),
                  L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
                      conn, 999L, -50L, null, "t", "c")
                });
    check(skipped[0] == Outcome.SKIPPED && skipped[1] == Outcome.SKIPPED, "amount<=0 必须提前返回");
    check(queryOrphanGold(db) == orphanBefore, "amount<=0 不得变动孤儿托管余额");
    check(scalar(db, "SELECT count(*) FROM economy_double_entry_journal") == journalBefore, "无账本写入");

    // 2. 空 sourceKey 与超 32 位上限拒绝
    expectThrows(
        IllegalArgumentException.class,
        () ->
            TradeModels.runImmediate(
                db,
                conn ->
                    L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
                        conn, 999L, 100L, "   ", "t", "c")),
        "空白 sourceKey 必须被拒绝以保障幂等键唯一性");
    expectThrows(
        IllegalArgumentException.class,
        () ->
            TradeModels.runImmediate(
                db,
                conn ->
                    L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
                        conn, 999L, (long) Integer.MAX_VALUE + 1L, "auction:overflow:1", "t", "c")),
        "超过 Integer.MAX_VALUE 的金额必须被拒绝");

    // 3. 存活角色钱包满额转邮件不改变原契约
    exec(db, "UPDATE game_character SET gold=" + Integer.MAX_VALUE + " WHERE id=1");
    Outcome capOutcome =
        TradeModels.runImmediate(
            db,
            conn ->
                L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
                    conn, 1L, 888L, "auction:buyout-proceeds:cap-1", "拍卖售出结算", "满额转邮件"));
    check(capOutcome == Outcome.MAIL_DELIVERED, "钱包满额存活角色应走邮件入账");
    check(goldOf(db, 1L) == Integer.MAX_VALUE, "满额角色钱包保持上限不变");
    check(queryOrphanGold(db) == orphanBefore, "满额角色不得误判为孤儿");
    var capMails =
        new MailService(db).listDetailed(1L).stream()
            .filter(m -> "拍卖行".equals(m.senderName()) && "AUCTION".equals(m.mailKind()))
            .toList();
    check(capMails.size() == 1 && capMails.getFirst().message().gold() == 888, "满额邮件金额精确为 888");
    exec(db, "UPDATE game_character SET gold=50000 WHERE id=1");

    // 4. 软删除宽限期角色仍存在，不误判为孤儿
    addCharacter(db, 40L, "soft_del_40", "SoftDel40", 1_000L, "2026-12-31");
    Outcome softOutcome =
        TradeModels.runImmediate(
            db,
            conn ->
                L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
                    conn, 40L, 400L, "auction:refund:soft:400", "拍卖竞价退回", "软删角色正常入账"));
    check(softOutcome == Outcome.WALLET_CREDITED && goldOf(db, 40L) == 1_400L, "软删角色应正常入账");

    // 5. forfeitToOrphanEscrow 幂等键唯一性验证
    String dupKey = "auction:refund:idemp:777";
    Outcome first =
        TradeModels.runImmediate(
            db,
            conn ->
                L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
                    conn, 999L, 777L, dupKey, "拍卖竞价退回", "孤儿首次入账"));
    check(first == Outcome.FORFEITED_TO_ORPHAN, "首次孤儿入账成功");
    expectThrows(
        BusinessRejectionException.class,
        () ->
            TradeModels.runImmediate(
                db,
                conn ->
                    L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
                        conn, 999L, 777L, dupKey, "拍卖竞价退回", "孤儿重复入账")),
        "重复 sourceKey 必须触发 Duplicate settlement 幂等拦截");
    check(queryOrphanGold(db) == orphanBefore + 777L, "重复拦截后孤儿托管仅入账一次");
  }

  private static void testRandomizedConservationFuzz(Database db) throws Exception {
    Random rng = new Random(0x680068L);
    long baseCharId = 1_000L;
    long totalOrphanExpected = queryOrphanGold(db);
    long totalFeesExpected = 0L;
    long totalWalletAndMailExpected = sumAllLiveGoldAndMail(db);

    for (int round = 0; round < 30; round++) {
      long recipientId = baseCharId + round;
      int mode = rng.nextInt(4); // 0: live wallet, 1: wallet cap mail, 2: soft-deleted, 3: hard-deleted
      long initialGold = mode == 1 ? Integer.MAX_VALUE : 10_000L + rng.nextInt(50_000);
      long amount = 100L + rng.nextInt(5_000);
      long fee = Phase9Auction.calculateFee(amount, 500);
      long net = amount - fee;

      if (mode != 3) {
        String deleteAt = mode == 2 ? "2027-01-01" : null;
        addCharacter(db, recipientId, "fuzz_" + round, "Fuzz" + round, initialGold, deleteAt);
        totalWalletAndMailExpected += initialGold;
      }

      String key = "auction:fuzz:round:" + round + ":" + net;
      Outcome outcome =
          TradeModels.runImmediate(
              db,
              conn -> {
                TradeModels.adjustCharacterCurrency(conn, 3L, "gold", -amount);
                return L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
                    conn, recipientId, net, key, "拍卖结算", "模糊测试结算");
              });

      totalWalletAndMailExpected -= amount;
      totalFeesExpected += fee;
      if (mode == 3) {
        check(outcome == Outcome.FORFEITED_TO_ORPHAN, "fuzz round " + round + " 孤儿应进托管");
        totalOrphanExpected += net;
      } else if (mode == 1) {
        check(outcome == Outcome.MAIL_DELIVERED, "fuzz round " + round + " 满额应转邮件");
        totalWalletAndMailExpected += net;
      } else {
        check(outcome == Outcome.WALLET_CREDITED, "fuzz round " + round + " 存活/软删应进钱包");
        totalWalletAndMailExpected += net;
      }
    }

    long actualOrphan = queryOrphanGold(db);
    long actualLive = sumAllLiveGoldAndMail(db);
    check(actualOrphan == totalOrphanExpected, "30轮模糊测试孤儿托管总额精确守恒");
    check(actualLive == totalWalletAndMailExpected, "30轮模糊测试存活钱包+邮件总额精确守恒");
    check(totalFeesExpected > 0L, "30轮模糊测试手续费累计有效");
    System.out.println("FUZZ_30_ROUNDS_CONSERVATION: orphanGold=" + actualOrphan + " fees=" + totalFeesExpected);
  }

  private static Outcome executeGuardedPlaceBid(
      Connection conn,
      long listingId,
      long oldBidderId,
      long oldBid,
      long newBidderId,
      long newBid,
      String sourceKey)
      throws SQLException {
    TradeModels.adjustCharacterCurrency(conn, newBidderId, "gold", -newBid);
    Outcome credit =
        L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
            conn, oldBidderId, oldBid, sourceKey, "拍卖竞价退回", "退回金币");
    updateSql(conn, "UPDATE auction_bids SET status='OUTBID' WHERE listing_id=? AND status='ACTIVE'", listingId);
    updateSql(
        conn,
        "INSERT INTO auction_bids(listing_id,bidder_id,bid_amount,created_at,status) VALUES(?,?,?,?,'ACTIVE')",
        listingId,
        newBidderId,
        newBid,
        BASE_NOW_SEC + 25L);
    updateSql(
        conn,
        "UPDATE auction_listings SET current_bid=?,current_bidder_id=? WHERE listing_id=? AND status='ACTIVE'",
        newBid,
        newBidderId,
        listingId);
    return credit;
  }

  private static Outcome[] executeGuardedBuyout(
      Connection conn,
      long listingId,
      long sellerId,
      long oldBidderId,
      long buyerId,
      long buyoutPrice,
      long oldBid,
      long fee,
      long net,
      String refundKey)
      throws Exception {
    updateSql(conn, "UPDATE auction_listings SET status='SOLD' WHERE listing_id=? AND status='ACTIVE'", listingId);
    TradeModels.adjustCharacterCurrency(conn, buyerId, "gold", -buyoutPrice);
    Outcome refund =
        L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
            conn, oldBidderId, oldBid, refundKey, "拍卖竞价退回", "退回金币");
    Outcome seller =
        L068_AuctionOrphanSettlementGuard.creditOrForfeitOrphan(
            conn, sellerId, net, "auction:buyout-proceeds:" + listingId, "拍卖售出结算", "售出收益");
    if (oldBid > 0L) {
      updateSql(
          conn,
          "UPDATE auction_bids SET status='REFUNDED' WHERE listing_id=? AND status='ACTIVE'",
          listingId);
    }
    EscrowedItemSpec spec = loadListingSpec(conn, listingId);
    TradeModels.insertRestoredItem(conn, buyerId, spec);
    updateSql(
        conn,
        "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at) VALUES(?,?,?,?,?)",
        listingId,
        buyoutPrice,
        fee,
        net,
        BASE_NOW_SEC + 60L);
    return new Outcome[] {refund, seller};
  }

  private static EscrowedItemSpec loadListingSpec(Connection conn, long listingId) throws SQLException {
    String sql =
        "SELECT item_uid,origin_uid,item_id,item_row_id,grade,durability,stack_count,"
            + "enhance_level,option_choice,tab,origin_slot FROM auction_listings WHERE listing_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, listingId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Missing listing spec: " + listingId);
        }
        return new EscrowedItemSpec(
            rs.getLong(1),
            rs.getLong(2),
            rs.getString(3),
            rs.getLong(4),
            rs.getString(5),
            rs.getDouble(6),
            rs.getInt(7),
            rs.getInt(8),
            rs.getString(9),
            rs.getInt(10),
            rs.getInt(11));
      }
    }
  }

  private static void assertBalancedOrphanJournal(Database db, String escrowAccount, long expectedAmount)
      throws Exception {
    long rows =
        scalar(
            db,
            "SELECT count(*) FROM economy_double_entry_journal "
                + "WHERE source_account=? AND sink_account='system:orphan_escrow' AND asset_type='GOLD'",
            escrowAccount);
    long sum =
        scalar(
            db,
            "SELECT coalesce(sum(delta_amount),0) FROM economy_double_entry_journal WHERE source_account=?",
            escrowAccount);
    long credit =
        scalar(
            db,
            "SELECT coalesce(sum(delta_amount),0) FROM economy_double_entry_journal "
                + "WHERE source_account=? AND side=1",
            escrowAccount);
    check(rows == 2L, "孤儿托管必须写入借贷双分录");
    check(sum == 0L, "孤儿托管双分录借贷和必须为 0");
    check(credit == expectedAmount, "孤儿托管贷方分录金额必须精确等于预期值");
  }

  private static void seedBaseSchema(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    addCharacter(db, 1L, "seller_1", "SellerOne", 5_000L, null);
    addCharacter(db, 2L, "bidder_2", "BidderTwo", 5_000L, null);
    addCharacter(db, 3L, "buyer_3", "BuyerThree", 500_000L, null);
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
        "CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
            + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + "mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
    exec(
        db,
        "INSERT INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab) "
            + "VALUES (10,'Equip_Blade_01','Weapon',60,'RARE','NONE','EQUIP_TAB')");
  }

  private static void addCharacter(
      Database db, long id, String login, String name, long gold, String deleteAt) throws Exception {
    try (Connection conn = db.open()) {
      updateSql(conn, "INSERT INTO account(id,login,password_hash) VALUES(?,?,'')", id, login);
      updateSql(
          conn,
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
              + "VALUES(?,?,0,?,1,70,?,?)",
          id,
          id,
          name,
          gold,
          deleteAt);
    }
  }

  private static void insertBlade(Database db, long characterId, int slotIndex, long serial)
      throws Exception {
    try (Connection conn = db.open()) {
      updateSql(
          conn,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
              + "VALUES(?,?,?,?,0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,7)",
          characterId,
          10 + slotIndex,
          slotIndex,
          serial);
    }
  }

  private static long sumAllLiveGoldAndMail(Database db) throws Exception {
    long wallets = scalar(db, "SELECT coalesce(sum(gold),0) FROM game_character");
    long mailGold = scalar(db, "SELECT coalesce(sum(gold),0) FROM track2_mail WHERE claimed=0");
    return wallets + mailGold;
  }

  private static long goldOf(Database db, long characterId) throws Exception {
    return scalar(db, "SELECT gold FROM game_character WHERE id=?", characterId);
  }

  private static long queryOrphanGold(Database db) throws Exception {
    if (scalar(
            db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_system_account'")
        == 0L) {
      return 0L;
    }
    return scalar(
        db,
        "SELECT coalesce(sum(balance),0) FROM economy_system_account "
            + "WHERE account='system:orphan_escrow' AND asset='GOLD'");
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

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L068_AuctionOrphanSettlementFuzzTest failed: " + msg);
    }
    assertions++;
  }

  private static <T extends Throwable> T expectThrows(
      Class<T> expected, ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return expected.cast(caught);
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught, caught);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + label + "]");
  }

  private static void cleanupDir(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception failure) {
      System.err.println("Temp dir cleanup warning: " + failure.getMessage());
    }
  }
}
