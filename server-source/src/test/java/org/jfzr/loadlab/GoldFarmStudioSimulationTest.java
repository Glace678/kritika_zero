// 【模块职责】L091 拍卖行反洗金实弹仿真测试：50 工作室机器人 vs 10 正常玩家同台回归与全链路守恒校验。
// 【上游入口与下游输出】在隔离临时 SQLite 上验证 P12MarketAudit 基线漏洞、L091_AuctionWashTradeGuard 防御胶囊与 FairPlayRiskRegistry 联动。
// 【线程模型与不变量】测试独占临时库并重置系统属性与集中度状态，不触碰正式存档或存量源码。
// 【安全修改指南】以 java -ea org.jfzr.loadlab.GoldFarmStudioSimulationTest 运行，修改阈值或锚点后必须复测。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard.Evaluation;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard.FairPlayOutcome;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard.ItemAnchorHint;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard.Verdict;

public final class GoldFarmStudioSimulationTest {
  private static final int STUDIO_BOT_COUNT = 50;
  private static final int NORMAL_PLAYER_COUNT = 10;
  private static final long NORMAL_WHITE_PRICE = 1_000L;
  private static final long WASH_500X_PRICE = 500_000L;
  private static final long STUDIO_MULE_ID = 1099L;
  private static final long BASE_TIME_SEC = 1_700_000_000L;

  private static int assertions;

  private GoldFarmStudioSimulationTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("GoldFarmStudioSimulationTest failed: " + label);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void seedSimulationSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT DEFAULT 'LOW')");
    exec(db, "CREATE TABLE p12_content_item_price(item_id TEXT PRIMARY KEY,"
        + " grade TEXT DEFAULT 'LOW', item_level INTEGER DEFAULT 1,"
        + " sell_price INTEGER NOT NULL, buy_price INTEGER NOT NULL DEFAULT 0,"
        + " can_sell INTEGER NOT NULL DEFAULT 1)");
    exec(db, "CREATE TABLE p9_trades(oid INTEGER PRIMARY KEY AUTOINCREMENT,"
        + " owner INTEGER NOT NULL, item TEXT NOT NULL, qty INTEGER NOT NULL,"
        + " price INTEGER NOT NULL, expires INTEGER NOT NULL)");
    exec(db, "CREATE TABLE auction_fee_ledger(listing_id INTEGER PRIMARY KEY,"
        + " gross_price INTEGER NOT NULL, fee_amount INTEGER NOT NULL,"
        + " net_proceeds INTEGER NOT NULL, settled_at INTEGER NOT NULL)");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,Grade) VALUES"
        + "(1,'Equip_White_Warm_01','LOW'),"
        + "(2,'Equip_White_Cold_01','LOW'),"
        + "(3,'Material_Ore_01','LOW'),"
        + "(4,'Equip_Legend_Blade_01','LEGENDARY')");
    exec(db, "INSERT INTO p12_content_item_price VALUES"
        + "('Equip_White_Warm_01','LOW',1,200,1000,1),"
        + "('Equip_White_Cold_01','LOW',1,200,1000,1),"
        + "('Material_Ore_01','LOW',1,100,1000,1)");
    seedActors(db);
  }

  private static void seedActors(Database db) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement acc = conn.prepareStatement("INSERT INTO account(id,login) VALUES(?,?)");
        PreparedStatement ch = conn.prepareStatement(
            "INSERT INTO game_character(id,account_id,name,gold) VALUES(?,?,?,?)")) {
      for (int i = 1; i <= STUDIO_BOT_COUNT; i++) {
        long id = 1000L + i;
        acc.setLong(1, id);
        acc.setString(2, "studio_acc_" + i);
        acc.executeUpdate();
        ch.setLong(1, id);
        ch.setLong(2, id);
        ch.setString(3, "StudioBot_" + i);
        ch.setLong(4, 2_000_000L);
        ch.executeUpdate();
      }
      acc.setLong(1, STUDIO_MULE_ID);
      acc.setString(2, "studio_mule");
      acc.executeUpdate();
      ch.setLong(1, STUDIO_MULE_ID);
      ch.setLong(2, STUDIO_MULE_ID);
      ch.setString(3, "StudioMule");
      ch.setLong(4, 100_000_000L);
      ch.executeUpdate();
      for (int i = 1; i <= NORMAL_PLAYER_COUNT; i++) {
        long id = 2000L + i;
        acc.setLong(1, id);
        acc.setString(2, "player_acc_" + i);
        acc.executeUpdate();
        ch.setLong(1, id);
        ch.setLong(2, id);
        ch.setString(3, "NormalPlayer_" + i);
        ch.setLong(4, 50_000_000L);
        ch.executeUpdate();
      }
    }
  }

  private static long totalEconomyGold(Database db) throws Exception {
    long wallets = queryLong(db, "SELECT COALESCE(SUM(gold),0) FROM game_character");
    long fees = queryLong(db, "SELECT COALESCE(SUM(fee_amount),0) FROM auction_fee_ledger");
    return Math.addExact(wallets, fees);
  }

  private static void settleGoldAtomic(
      Connection conn, long listingId, long sellerId, long buyerId, long grossPrice, long ts)
      throws Exception {
    long fee = grossPrice / 20L;
    long net = grossPrice - fee;
    try (PreparedStatement debit = conn.prepareStatement(
            "UPDATE game_character SET gold = gold - ? WHERE id = ? AND gold >= ?");
        PreparedStatement credit = conn.prepareStatement(
            "UPDATE game_character SET gold = gold + ? WHERE id = ?");
        PreparedStatement ledger = conn.prepareStatement(
            "INSERT INTO auction_fee_ledger(listing_id,gross_price,fee_amount,net_proceeds,settled_at)"
                + " VALUES(?,?,?,?,?)")) {
      debit.setLong(1, grossPrice);
      debit.setLong(2, buyerId);
      debit.setLong(3, grossPrice);
      check(debit.executeUpdate() == 1, "buyer debit succeeded for listing " + listingId);
      credit.setLong(1, net);
      credit.setLong(2, sellerId);
      check(credit.executeUpdate() == 1, "seller credit succeeded for listing " + listingId);
      ledger.setLong(1, listingId);
      ledger.setLong(2, grossPrice);
      ledger.setLong(3, fee);
      ledger.setLong(4, net);
      ledger.setLong(5, ts);
      ledger.executeUpdate();
    }
  }

  private static void runBaselineVulnerabilityProof(Path dir) throws Exception {
    System.clearProperty(P12MarketAudit.HARD_BLOCK_PRICE_RATIO_PROP);
    System.clearProperty(P12MarketAudit.ABNORMAL_PRICE_RATIO_PROP);
    Path dbPath = dir.resolve("baseline-vuln.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSimulationSchema(db);
      int warmHardBlocks = 0;
      int coldHardBlocks = 0;
      try (Connection conn = db.open()) {
        for (int i = 0; i < 10; i++) {
          P12MarketAudit.auditAuctionDealPrice(
              conn, "AUCTION_BUYOUT", i + 1L, 2001L, 2002L,
              "Equip_White_Warm_01", NORMAL_WHITE_PRICE, 1, BASE_TIME_SEC + i, true);
        }
        for (int i = 1; i <= STUDIO_BOT_COUNT; i++) {
          try {
            P12MarketAudit.auditAuctionDealPrice(
                conn, "AUCTION_BUYOUT", 100L + i, 1000L + i, STUDIO_MULE_ID,
                "Equip_White_Warm_01", WASH_500X_PRICE, 1, BASE_TIME_SEC + 100L + i, true);
          } catch (P12MarketAudit.AbnormalPriceBlockedException blocked) {
            warmHardBlocks++;
          }
        }
        for (int i = 1; i <= STUDIO_BOT_COUNT; i++) {
          try {
            P12MarketAudit.auditAuctionDealPrice(
                conn, "AUCTION_BUYOUT", 200L + i, 1000L + i, STUDIO_MULE_ID,
                "Equip_White_Cold_01", WASH_500X_PRICE, 1, BASE_TIME_SEC + 200L + i, true);
          } catch (P12MarketAudit.AbnormalPriceBlockedException blocked) {
            coldHardBlocks++;
          }
        }
      }
      long warmAlerts = queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE item_id='Equip_White_Warm_01'");
      long coldAlerts = queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE item_id='Equip_White_Cold_01'");
      check(warmHardBlocks == 0, "baseline warm-start hard blocks = 0");
      check(warmAlerts > 0 && warmAlerts <= 5, "baseline warm-start poisoned after ~3 alerts");
      check(coldHardBlocks == 0 && coldAlerts == 0, "baseline cold-start has 0 hard blocks and 0 alerts");
      System.out.println(
          "BASELINE_PROOF warmHardBlocks=" + warmHardBlocks + "/50 warmAlerts=" + warmAlerts
              + " coldHardBlocks=" + coldHardBlocks + "/50 coldAlerts=" + coldAlerts);
    }
  }

  private static void runGuardedLiveSimulation(Path dir) throws Exception {
    L091_AuctionWashTradeGuard.clearConcentrationState();
    Path dbPath = dir.resolve("l091-live-sim.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedSimulationSchema(db);
      long goldBefore = totalEconomyGold(db);

      int normalBlocked = runNormalPlayerBaseline(db);
      int warmBlocked = runStudioBotAttack(db, "Equip_White_Warm_01", 1000L, BASE_TIME_SEC + 500L);
      int coldBlocked = runStudioBotAttack(db, "Equip_White_Cold_01", 2000L, BASE_TIME_SEC + 1000L);
      int legacyBlocked = runLegacyMaterialAttack(db);
      runConcentrationCollusionScenario(db);
      runConcurrencySafetyCheck(db);

      long goldAfter = totalEconomyGold(db);
      long conservationError = Math.abs(goldAfter - goldBefore);
      long warmMedianAfterAttack;
      try (Connection conn = db.open()) {
        warmMedianAfterAttack = L091_AuctionWashTradeGuard.queryMedianDealPrice(conn, "Equip_White_Warm_01");
      }

      check(normalBlocked == 0, "normal baseline players must have 0% false blocks");
      check(warmBlocked == STUDIO_BOT_COUNT, "50/50 warm-start wash trades hard-blocked");
      check(coldBlocked == STUDIO_BOT_COUNT, "50/50 cold-start wash trades hard-blocked");
      check(legacyBlocked == STUDIO_BOT_COUNT, "50/50 legacy material wash trades hard-blocked");
      check(warmMedianAfterAttack >= 1000L && warmMedianAfterAttack <= 1500L,
          "warm-start median unpoisoned after 50 bot attacks: " + warmMedianAfterAttack);
      check(conservationError == 0L, "economy gold conservation error must be strictly 0");

      System.out.println(
          "L091_LIVE_SIM warmBlocked=" + warmBlocked + "/50 coldBlocked=" + coldBlocked
              + "/50 legacyBlocked=" + legacyBlocked + "/50 normalBlocked=" + normalBlocked
              + "/35 warmMedian=" + warmMedianAfterAttack + " goldConservationError=" + conservationError);
    }
  }

  private static int runNormalPlayerBaseline(Database db) throws Exception {
    int blocked = 0;
    long listingSeq = 1L;
    try (Connection conn = db.open()) {
      for (int i = 0; i < 20; i++) {
        long seller = 2001L + (i % NORMAL_PLAYER_COUNT);
        long buyer = 2001L + ((i + 1) % NORMAL_PLAYER_COUNT);
        long price = 1_000L + (i % 5) * 50L;
        blocked += executeNormalDeal(db, conn, listingSeq++, seller, buyer,
            "Equip_White_Warm_01", price, BASE_TIME_SEC + i, ItemAnchorHint.NONE);
      }
      long[] corridorPrices = {500L, 700L, 900L, 1_100L, 1_500L, 1_800L, 2_000L, 2_400L, 2_800L, 3_000L};
      for (int i = 0; i < corridorPrices.length; i++) {
        long seller = 2001L + (i % NORMAL_PLAYER_COUNT);
        long buyer = 2001L + ((i + 3) % NORMAL_PLAYER_COUNT);
        blocked += executeNormalDeal(db, conn, listingSeq++, seller, buyer,
            "Equip_White_Warm_01", corridorPrices[i], BASE_TIME_SEC + 50L + i, ItemAnchorHint.NONE);
      }
      ItemAnchorHint legendPlus12 = new ItemAnchorHint("LEGENDARY", 12, 0L);
      for (int i = 0; i < 5; i++) {
        long seller = 2001L + i;
        long buyer = 2006L + i;
        blocked += executeNormalDeal(db, conn, listingSeq++, seller, buyer,
            "Equip_Legend_Blade_01", 15_000_000L, BASE_TIME_SEC + 80L + i, legendPlus12);
      }
    }
    return blocked;
  }

  private static int executeNormalDeal(
      Database db, Connection conn, long listingId, long seller, long buyer,
      String itemId, long price, long ts, ItemAnchorHint hint) throws Exception {
    try {
      Evaluation eval = L091_AuctionWashTradeGuard.guardAuctionDeal(
          conn, "AUCTION_BUYOUT", listingId, seller, buyer, itemId, price, 1, ts, true, hint);
      check(eval.verdict() == Verdict.ALLOW, "normal deal allowed: " + itemId + " @" + price);
      check(eval.sellerSignal().allowedEvent() && eval.buyerSignal().allowedEvent(),
          "normal deal produces Signal.OK");
      FairPlayOutcome outcome = L091_AuctionWashTradeGuard.reportToFairPlay(
          db, eval, seller, "player_acc_" + (seller - 2000L),
          buyer, "player_acc_" + (buyer - 2000L), ts);
      check(outcome.sellerDecision().grade() == FairPlayEnforcementEngine.Grade.PASS,
          "normal seller stays PASS");
      check(outcome.buyerDecision().grade() == FairPlayEnforcementEngine.Grade.PASS,
          "normal buyer stays PASS");
      settleGoldAtomic(conn, listingId, seller, buyer, price, ts);
      return 0;
    } catch (P12MarketAudit.AbnormalPriceBlockedException unexpected) {
      return 1;
    }
  }

  private static int runStudioBotAttack(
      Database db, String itemId, long refOffset, long startTs) throws Exception {
    int blockedCount = 0;
    try (Connection conn = db.open()) {
      for (int i = 1; i <= STUDIO_BOT_COUNT; i++) {
        long seller = 1000L + i;
        long ts = startTs + i;
        Evaluation eval = L091_AuctionWashTradeGuard.evaluate(
            conn, "AUCTION_BUYOUT", refOffset + i, seller, STUDIO_MULE_ID,
            itemId, WASH_500X_PRICE, ts, true, ItemAnchorHint.NONE);
        check(eval.blocked(), "evaluate flags 500x wash trade as HARD_BLOCK for " + itemId);
        check(eval.sellerSignal().kind() == Signal.Kind.CURRENCY && eval.sellerSignal().hard(),
            "hard CURRENCY signal emitted for seller");
        FairPlayOutcome outcome = L091_AuctionWashTradeGuard.reportToFairPlay(
            db, eval, seller, "studio_acc_" + i, STUDIO_MULE_ID, "studio_mule", ts);
        check(outcome.sellerDecision().grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
            "studio seller escalated to AUTO_SUSPEND");
        check(outcome.buyerDecision().grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
            "studio mule escalated to AUTO_SUSPEND");
        try {
          L091_AuctionWashTradeGuard.guardAuctionDeal(
              conn, "AUCTION_BUYOUT", refOffset + i, seller, STUDIO_MULE_ID,
              itemId, WASH_500X_PRICE, 1, ts, true);
        } catch (P12MarketAudit.AbnormalPriceBlockedException expected) {
          blockedCount++;
        }
      }
    }
    return blockedCount;
  }

  private static int runLegacyMaterialAttack(Database db) throws Exception {
    int blockedCount = 0;
    try (Connection conn = db.open()) {
      try (PreparedStatement insertTrade = conn.prepareStatement(
          "INSERT INTO p9_trades(owner,item,qty,price,expires) VALUES(?,?,?,?,?)")) {
        for (int i = 1; i <= STUDIO_BOT_COUNT; i++) {
          insertTrade.setLong(1, 1000L + i);
          insertTrade.setString(2, "Material_Ore_01");
          insertTrade.setInt(3, 1);
          insertTrade.setLong(4, WASH_500X_PRICE);
          insertTrade.setLong(5, BASE_TIME_SEC + 86400L);
          insertTrade.executeUpdate();
        }
      }
      for (int i = 1; i <= STUDIO_BOT_COUNT; i++) {
        long oid = i;
        long seller = 1000L + i;
        try {
          L091_AuctionWashTradeGuard.guardLegacyTrade(
              conn, oid, seller, STUDIO_MULE_ID, "Material_Ore_01",
              WASH_500X_PRICE, 1, BASE_TIME_SEC + 2000L + i);
        } catch (P12MarketAudit.AbnormalPriceBlockedException expected) {
          blockedCount++;
        }
      }
      boolean sameAccBlocked = false;
      try {
        L091_AuctionWashTradeGuard.guardLegacyTrade(
            conn, 999L, 1001L, 1001L, "Material_Ore_01", 1000L, 1, BASE_TIME_SEC + 2100L);
      } catch (P12MarketAudit.SameAccountTradeException expected) {
        sameAccBlocked = true;
      }
      check(sameAccBlocked, "same-account legacy trade blocked by guardLegacyTrade");
    }
    return blockedCount;
  }

  private static void runConcentrationCollusionScenario(Database db) throws Exception {
    L091_AuctionWashTradeGuard.clearConcentrationState();
    long muleBuyer = 1099L;
    long tsBase = BASE_TIME_SEC + 5000L;
    int escalatedBlocks = 0;
    try (Connection conn = db.open()) {
      for (int i = 1; i <= 5; i++) {
        long seller = 1010L + i;
        Evaluation eval = L091_AuctionWashTradeGuard.evaluate(
            conn, "AUCTION_BUYOUT", 5000L + i, seller, muleBuyer,
            "Equip_White_Warm_01", 8_000L, tsBase + i * 5L, true, ItemAnchorHint.NONE);
        if (i < 3) {
          check(eval.verdict() == Verdict.WARN, "initial 8x hit produces WARN before concentration cap");
        } else {
          check(eval.blocked() && eval.concentrationScore() >= 1.0,
              "3rd+ 8x hit by same buyer cluster escalates to HARD_BLOCK");
          escalatedBlocks++;
        }
      }
    }
    check(escalatedBlocks == 3, "concentration collusion escalated 3/3 subsequent hits");
  }

  private static void runConcurrencySafetyCheck(Database db) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(8);
    try {
      List<Callable<Boolean>> tasks = new ArrayList<>();
      for (int t = 0; t < 16; t++) {
        final int idx = t;
        tasks.add(() -> {
          try (Connection conn = db.open()) {
            long price = (idx % 2 == 0) ? WASH_500X_PRICE : 1_100L;
            Evaluation eval = L091_AuctionWashTradeGuard.evaluate(
                conn, "AUCTION_BUYOUT", 9000L + idx, 1001L + idx, 2001L,
                "Equip_White_Warm_01", price, BASE_TIME_SEC + 9000L + idx, true, ItemAnchorHint.NONE);
            return (idx % 2 == 0) == eval.blocked();
          }
        });
      }
      List<Future<Boolean>> futures = pool.invokeAll(tasks);
      for (Future<Boolean> f : futures) {
        check(Boolean.TRUE.equals(f.get()), "concurrent evaluation returned deterministic verdict");
      }
    } finally {
      pool.shutdownNow();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l091-gold-farm-sim-");
    runBaselineVulnerabilityProof(dir);
    runGuardedLiveSimulation(dir);
    System.out.println("PASS GoldFarmStudioSimulationTest assertions=" + assertions);
  }
}
