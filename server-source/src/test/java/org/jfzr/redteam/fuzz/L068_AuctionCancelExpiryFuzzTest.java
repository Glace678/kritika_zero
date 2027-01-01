// 【职责】验证 L068 拍卖撤单过期时间窗守卫胶囊，实弹覆盖 expiresAt-1/expiresAt/expiresAt+1 边界、到期清扫衔接与随机模糊测试。
// 【上下游】在隔离临时 SQLite 上对比基线 Phase9Auction.cancelListing 缺陷与 L068_AuctionCancelExpiryGuard 守卫行为。
// 【线程与不变量】单测独占临时目录并在结束时清理，零修改存量业务表与正式库；验证撤单与到期清扫严格互斥、零 1 秒真空期。
// 【验证入口】编译后以 LC_ALL=C.UTF-8 java -ea org.jfzr.redteam.fuzz.L068_AuctionCancelExpiryFuzzTest 运行。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Auction.ExpiryReport;
import org.jfzr.feature.Phase9Auction.Listing;
import org.jfzr.redteam.guards.L068_AuctionCancelExpiryGuard;

public final class L068_AuctionCancelExpiryFuzzTest {
  private static int assertions;

  private L068_AuctionCancelExpiryFuzzTest() {}

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L068_AuctionCancelExpiryFuzzTest 断言失败: " + label);
    }
  }

  private static void expectIllegalArgument(ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    } catch (Throwable unexpected) {
      throw new AssertionError(
          "[" + label + "] 预期抛出 IllegalArgumentException，实际抛出: " + unexpected, unexpected);
    }
    throw new AssertionError("[" + label + "] 预期抛出 IllegalArgumentException 但未抛出");
  }

  private static void exec(Connection conn, String sql) throws Exception {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(sql);
    }
  }

  private static void seedSellerCharacter(Connection conn, long sellerId) throws Exception {
    MailService.ensureSchema(conn);
    exec(
        conn,
        "CREATE TABLE IF NOT EXISTS p4_mail_delivery ("
            + "owner INTEGER NOT NULL, source_key TEXT NOT NULL,"
            + " mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner, source_key))");
    exec(
        conn,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER,"
            + " slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0,"
            + " item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL,"
            + " stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER,"
            + " enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
    exec(conn, "INSERT OR IGNORE INTO account(id, login) VALUES(9001, 'l068_acc_9001')");
    exec(
        conn,
        "INSERT INTO game_character(id, account_id, slot_index, name, gold, dia, level) "
            + "VALUES(" + sellerId + ", 9001, 0, 'l068_seller_" + sellerId + "', 10000, 0, 60)");
  }

  private static long insertListing(
      Connection conn,
      long sellerId,
      long itemUid,
      long currentBidderId,
      long createdAt,
      long expiresAt,
      String status)
      throws Exception {
    String sql =
        "INSERT INTO auction_listings("
            + "seller_id, item_uid, origin_uid, item_id, item_row_id, category, grade,"
            + " durability, item_level, stack_count, enhance_level, option_choice, tab,"
            + " origin_slot, buyout_price, start_bid, current_bid, current_bidder_id,"
            + " fee_bps, created_at, expires_at, status) "
            + "VALUES(?, ?, ?, 'TestSword_L068', 1, 'WEAPON', 'RARE', 100.0, 60, 1, 0, '',"
            + " 0, 0, 5000, 1000, ?, ?, 500, ?, ?, ?) RETURNING listing_id";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, sellerId);
      ps.setLong(2, itemUid);
      ps.setLong(3, itemUid);
      ps.setLong(4, currentBidderId > 0L ? 1500L : 0L);
      ps.setLong(5, currentBidderId);
      ps.setLong(6, createdAt);
      ps.setLong(7, expiresAt);
      ps.setString(8, status);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "插入测试挂牌应返回 listing_id");
        return rs.getLong(1);
      }
    }
  }

  private static String readListingStatus(Connection conn, long listingId) throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT status FROM auction_listings WHERE listing_id=?")) {
      ps.setLong(1, listingId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "挂牌记录应存在: listingId=" + listingId);
        return rs.getString(1);
      }
    }
  }

  private static boolean matchesExpirySweepQuery(
      Connection conn, long listingId, long nowSec) throws Exception {
    String sql =
        "SELECT 1 FROM auction_listings WHERE listing_id=? AND status='ACTIVE' AND expires_at<=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, listingId);
      ps.setLong(2, nowSec);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void testWindowPartitionAndExtremes() {
    long expiresAt = 1_700_000_000L;
    check(
        L068_AuctionCancelExpiryGuard.canCancelAt(expiresAt - 1L, expiresAt),
        "nowSec == expiresAt - 1 必须允许撤单");
    check(
        !L068_AuctionCancelExpiryGuard.belongsToExpirySweep(expiresAt - 1L, expiresAt),
        "nowSec == expiresAt - 1 不应归属到期清扫");
    check(
        !L068_AuctionCancelExpiryGuard.canCancelAt(expiresAt, expiresAt),
        "nowSec == expiresAt 必须拒绝撤单");
    check(
        L068_AuctionCancelExpiryGuard.belongsToExpirySweep(expiresAt, expiresAt),
        "nowSec == expiresAt 必须归属到期清扫（零 1 秒真空期）");
    check(
        !L068_AuctionCancelExpiryGuard.canCancelAt(expiresAt + 1L, expiresAt),
        "nowSec > expiresAt 必须拒绝撤单");
    check(
        L068_AuctionCancelExpiryGuard.belongsToExpirySweep(expiresAt + 1L, expiresAt),
        "nowSec > expiresAt 必须归属到期清扫");

    long[] probes = {Long.MIN_VALUE, -1L, 0L, 1L, expiresAt - 1L, expiresAt, expiresAt + 1L, Long.MAX_VALUE};
    for (long now : probes) {
      for (long exp : probes) {
        boolean cancelable = L068_AuctionCancelExpiryGuard.canCancelAt(now, exp);
        boolean sweepable = L068_AuctionCancelExpiryGuard.belongsToExpirySweep(now, exp);
        check(cancelable ^ sweepable, "时间窗划分必须严格互斥且无真空期: now=" + now + ", exp=" + exp);
      }
    }
    check(
        L068_AuctionCancelExpiryGuard.CANCEL_CAS_SQL.contains("expires_at>?"),
        "CANCEL_CAS_SQL 必须包含 expires_at>? 约束");
    check(
        L068_AuctionCancelExpiryGuard.CANCEL_OWNED_CAS_SQL.contains("expires_at>?"),
        "CANCEL_OWNED_CAS_SQL 必须包含 expires_at>? 约束");
  }

  private static void testBaselineDefectAndGuardedBoundaries(Path dir) throws Exception {
    Path dbPath = dir.resolve("l068-cancel-expiry-boundary.db");
    long sellerId = 101L;
    long expiresAt = 10_000L;
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      Phase9Auction.installSchema(db);
      long[] ids = seedBoundaryListings(db, sellerId, expiresAt);

      // 1. 复现基线缺陷（Finding 3）：Phase9Auction.cancelListing 丢弃 nowSec，已过期挂牌仍被置为 CANCELLED
      Listing baselineCancelled =
          Phase9Auction.cancelListing(db, sellerId, ids[0], expiresAt + 60L);
      check(
          "CANCELLED".equals(baselineCancelled.status()),
          "基线 Phase9Auction.cancelListing 确存在已过期挂牌被置为 CANCELLED 的缺陷");

      // 2. 守卫边界：expiresAt - 1 放行，expiresAt 与 expiresAt + 1 拒单，随后交由到期清扫流转为 EXPIRED
      verifyAllowedBeforeExpiry(db, ids[1], sellerId, expiresAt - 1L);
      verifyBlockedAtOrAfterExpiry(db, ids[2], sellerId, expiresAt, "nowSec == expiresAt");
      verifyBlockedAtOrAfterExpiry(db, ids[3], sellerId, expiresAt + 1L, "nowSec > expiresAt");
      verifyExpirySweepHandoff(db, expiresAt, ids[1], ids[2], ids[3]);
    }
    System.out.println("L068_AUCTION_CANCEL_EXPIRY_BOUNDARY: guardBlocked=true => VERIFIED");
  }

  private static long[] seedBoundaryListings(Database db, long sellerId, long expiresAt)
      throws Exception {
    try (Connection conn = db.open()) {
      seedSellerCharacter(conn, sellerId);
      return new long[] {
        insertListing(conn, sellerId, 50_001L, 0L, 5_000L, expiresAt, "ACTIVE"),
        insertListing(conn, sellerId, 50_002L, 0L, 5_000L, expiresAt, "ACTIVE"),
        insertListing(conn, sellerId, 50_003L, 0L, 5_000L, expiresAt, "ACTIVE"),
        insertListing(conn, sellerId, 50_004L, 0L, 5_000L, expiresAt, "ACTIVE")
      };
    }
  }

  private static void verifyAllowedBeforeExpiry(
      Database db, long listingId, long sellerId, long nowSec) throws Exception {
    Listing snap = Phase9Auction.getListing(db, listingId);
    L068_AuctionCancelExpiryGuard.requireCancelableListing(snap, sellerId, nowSec);
    try (Connection conn = db.open()) {
      L068_AuctionCancelExpiryGuard.assertCancelCas(conn, listingId, sellerId, nowSec);
      check(
          "CANCELLED".equals(readListingStatus(conn, listingId)),
          "nowSec == expiresAt - 1 守卫撤单后状态应为 CANCELLED");
    }
  }

  private static void verifyBlockedAtOrAfterExpiry(
      Database db, long listingId, long sellerId, long nowSec, String label) throws Exception {
    Listing snap = Phase9Auction.getListing(db, listingId);
    expectIllegalArgument(
        () -> L068_AuctionCancelExpiryGuard.requireCancelableTimeWindow(nowSec, snap.expiresAt()),
        label + " 时间窗校验必须拒绝");
    expectIllegalArgument(
        () -> L068_AuctionCancelExpiryGuard.requireCancelableListing(snap, sellerId, nowSec),
        label + " 挂牌快照校验必须拒绝");
    try (Connection conn = db.open()) {
      expectIllegalArgument(
          () -> L068_AuctionCancelExpiryGuard.assertCancelCas(conn, listingId, sellerId, nowSec),
          label + " 原子 CAS 必须拒绝");
      check("ACTIVE".equals(readListingStatus(conn, listingId)), label + " 拒单后挂牌应保持 ACTIVE");
    }
  }

  private static void verifyExpirySweepHandoff(
      Database db, long expiresAt, long cancelledId, long exactExpiryId, long pastExpiryId)
      throws Exception {
    ExpiryReport report = Phase9Auction.settleExpiredListings(db, expiresAt);
    check(
        report.expiredReturned() == 2,
        "到期清扫应退回 2 笔已过期未出价挂牌，实际=" + report.expiredReturned());
    try (Connection conn = db.open()) {
      check("EXPIRED".equals(readListingStatus(conn, exactExpiryId)), "nowSec == expiresAt 应流转为 EXPIRED");
      check("EXPIRED".equals(readListingStatus(conn, pastExpiryId)), "nowSec > expiresAt 应流转为 EXPIRED");
      check("CANCELLED".equals(readListingStatus(conn, cancelledId)), "已撤单挂牌不受到期清扫影响");
    }
  }

  private static void testInvalidInputsAndStateGuards(Path dir) throws Exception {
    Path dbPath = dir.resolve("l068-cancel-invalid-state.db");
    long sellerId = 201L;
    long expiresAt = 20_000L;
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      Phase9Auction.installSchema(db);
      long activeWithBidId;
      long soldId;
      long activeUnbidId;
      try (Connection conn = db.open()) {
        seedSellerCharacter(conn, sellerId);
        activeWithBidId = insertListing(conn, sellerId, 60_001L, 303L, 10_000L, expiresAt, "ACTIVE");
        soldId = insertListing(conn, sellerId, 60_002L, 0L, 10_000L, expiresAt, "SOLD");
        activeUnbidId = insertListing(conn, sellerId, 60_003L, 0L, 10_000L, expiresAt, "ACTIVE");

        check(
            L068_AuctionCancelExpiryGuard.executeCancelCas(conn, activeWithBidId, sellerId, 15_000L) == 0,
            "已有出价的挂牌 CAS 必须返回 0");
        check(
            L068_AuctionCancelExpiryGuard.executeCancelCas(conn, soldId, sellerId, 15_000L) == 0,
            "非 ACTIVE（SOLD）挂牌 CAS 必须返回 0");
        check(
            L068_AuctionCancelExpiryGuard.executeCancelCas(conn, activeUnbidId, 999L, 15_000L) == 0,
            "非卖家撤单 CAS 必须返回 0");
        expectIllegalArgument(
            () -> L068_AuctionCancelExpiryGuard.executeCancelCas(null, activeUnbidId, sellerId, 15_000L),
            "空连接必须抛出 IllegalArgumentException");
        expectIllegalArgument(
            () -> L068_AuctionCancelExpiryGuard.executeCancelCas(conn, 0L, sellerId, 15_000L),
            "非法 listingId <= 0 必须抛出 IllegalArgumentException");
        expectIllegalArgument(
            () -> L068_AuctionCancelExpiryGuard.executeCancelCas(conn, activeUnbidId, 0L, 15_000L),
            "非法 sellerId <= 0 必须抛出 IllegalArgumentException");
        expectIllegalArgument(
            () -> L068_AuctionCancelExpiryGuard.requireCancelableListing(null, sellerId, 15_000L),
            "空 Listing 快照必须抛出 IllegalArgumentException");
      }
      Listing bidSnap = Phase9Auction.getListing(db, activeWithBidId);
      expectIllegalArgument(
          () -> L068_AuctionCancelExpiryGuard.requireCancelableListing(bidSnap, sellerId, 15_000L),
          "已有出价的快照校验必须拒绝");
      Listing soldSnap = Phase9Auction.getListing(db, soldId);
      expectIllegalArgument(
          () -> L068_AuctionCancelExpiryGuard.requireCancelableListing(soldSnap, sellerId, 15_000L),
          "SOLD 快照校验必须拒绝");
    }
  }

  private static void testRandomizedFuzzMutex(Path dir) throws Exception {
    Path dbPath = dir.resolve("l068-cancel-expiry-fuzz.db");
    Random rng = new Random(0x0680_2027L);
    int rounds = 200;
    int allowedCount = 0;
    int rejectedCount = 0;
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      Phase9Auction.installSchema(db);
      try (Connection conn = db.open()) {
        seedSellerCharacter(conn, 401L);
        for (int i = 0; i < rounds; i++) {
          if (runSingleFuzzRound(conn, rng, i)) {
            allowedCount++;
          } else {
            rejectedCount++;
          }
        }
      }
    }
    System.out.println(
        "L068_AUCTION_CANCEL_EXPIRY_FUZZ: rounds="
            + rounds
            + " allowed="
            + allowedCount
            + " rejected="
            + rejectedCount);
  }

  private static boolean runSingleFuzzRound(Connection conn, Random rng, int round)
      throws Exception {
    long expiresAt = 100_000L + rng.nextInt(50_000);
    long nowSec = switch (round % 5) {
      case 0 -> expiresAt - 1L;
      case 1 -> expiresAt;
      case 2 -> expiresAt + 1L;
      case 3 -> expiresAt - 1L - rng.nextInt(3_600);
      default -> expiresAt + rng.nextInt(3_600);
    };
    boolean hasBidder = (round % 7 == 0);
    boolean wrongSeller = (round % 11 == 0);
    long listingId =
        insertListing(
            conn, 401L, 70_000L + round, hasBidder ? 501L : 0L, expiresAt - 86_400L, expiresAt, "ACTIVE");
    long callerSeller = wrongSeller ? 402L : 401L;
    int updated = L068_AuctionCancelExpiryGuard.executeCancelCas(conn, listingId, callerSeller, nowSec);
    boolean shouldAllow = nowSec < expiresAt && !hasBidder && !wrongSeller;
    if (shouldAllow) {
      check(updated == 1, "第 " + round + " 轮合法未过期撤单必须成功");
      check("CANCELLED".equals(readListingStatus(conn, listingId)), "第 " + round + " 轮状态应为 CANCELLED");
      check(!matchesExpirySweepQuery(conn, listingId, nowSec), "已撤单挂牌不可被清扫命中");
      return true;
    }
    check(updated == 0, "第 " + round + " 轮非法/过期撤单必须被拒绝");
    check("ACTIVE".equals(readListingStatus(conn, listingId)), "第 " + round + " 轮拒单后应保持 ACTIVE");
    check(
        matchesExpirySweepQuery(conn, listingId, nowSec) == (nowSec >= expiresAt),
        "第 " + round + " 轮清扫命中判定必须严格等于 nowSec >= expiresAt");
    return false;
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // 临时目录清理失败不影响单测结果
                }
              });
    } catch (Exception ignored) {
      // 临时目录遍历失败不影响单测结果
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l068-auction-cancel-expiry-");
    try {
      testWindowPartitionAndExtremes();
      testBaselineDefectAndGuardedBoundaries(dir);
      testInvalidInputsAndStateGuards(dir);
      testRandomizedFuzzMutex(dir);
      System.out.println("PASS L068_AuctionCancelExpiryFuzzTest assertions=" + assertions);
    } finally {
      deleteTree(dir);
    }
  }
}
