// 【模块职责】L091 刷图抗抖动持久化与单向上溢拍卖防误杀专项对抗回归测试。
// 【上游入口与下游输出】在隔离临时 SQLite 上验证 L091_CadenceAndLootGuard 与 L091_AuctionWashTradeGuard 的检测率、落库闭环与零误杀。
// 【线程模型与不变量】固定随机种子可复现执行，测试独占临时库并清理系统属性与静态状态，不触碰正式存档或存量主线。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.loadlab.L091_CadenceAndAuctionHardeningTest 运行，禁止放宽检出率与零误杀断言。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.P12MarketAudit;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard.CollusionContext;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard.Evaluation;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard.ItemAnchorHint;
import org.jfzr.redteam.guards.L091_AuctionWashTradeGuard.Verdict;
import org.jfzr.redteam.guards.L091_CadenceAndLootGuard;

public final class L091_CadenceAndAuctionHardeningTest {
  private static final int JITTER_BOT_COUNT = 50;
  private static final int HUMAN_COUNT = 10;
  private static final int RUNS_PER_ACTOR = 36;
  private static final long BASE_EPOCH_MS = 1_760_000_000_000L;
  private static final long BASE_TIME_SEC = 1_760_000_000L;

  private static int assertions;

  private L091_CadenceAndAuctionHardeningTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L091_CadenceAndAuctionHardeningTest failed: " + label);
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

  private static void verifyCadenceJitterDetectionAndPersistence(Path dir) throws Exception {
    Path dbPath = dir.resolve("l091-cadence-hardening.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      L091_CadenceAndLootGuard guard = new L091_CadenceAndLootGuard();
      FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
      Random rng = new Random(20260911L);

      Set<String> detectedBots = new HashSet<>();
      Set<String> suspendedBots = new HashSet<>();
      simulateSixPercentJitterBots(db, guard, policy, rng, detectedBots, suspendedBots);

      Set<String> flaggedHumans = new HashSet<>();
      simulateNormalHumans(db, guard, policy, rng, flaggedHumans);

      double detectRate = (detectedBots.size() * 100.0) / JITTER_BOT_COUNT;
      check(detectRate >= 95.0, "expected >= 95% detection on +-6% jitter bots, got "
          + detectedBots.size() + "/" + JITTER_BOT_COUNT);
      check(!suspendedBots.isEmpty(), "expected AUTO_SUSPEND bots to be triggered");
      check(flaggedHumans.isEmpty(), "expected 0/10 human false positives, got " + flaggedHumans);

      int riskHits = 0;
      int banHits = 0;
      for (String account : suspendedBots) {
        long riskRows = queryLong(db,
            "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key = ?", account);
        long banRows = queryLong(db,
            "SELECT COUNT(*) FROM p9_fairplay_bans WHERE active = 1 AND target_type = 'ACCOUNT'"
                + " AND LOWER(target_value) = ?", account);
        if (riskRows > 0L) {
          riskHits++;
        }
        if (banRows > 0L && FairPlayBanStore.isBanned(db, account, 0L, "")) {
          banHits++;
        }
      }
      check(riskHits == suspendedBots.size(),
          "100% AUTO_SUSPEND bots persisted in p9_fairplay_risk_state: " + riskHits + "/" + suspendedBots.size());
      check(banHits == suspendedBots.size(),
          "100% AUTO_SUSPEND bots persisted in p9_fairplay_bans: " + banHits + "/" + suspendedBots.size());

      for (int h = 0; h < HUMAN_COUNT; h++) {
        String humanAcc = "normal_human_" + h;
        check(!FairPlayBanStore.isBanned(db, humanAcc, 50_000L + h, ""),
            "normal human must never be banned: " + humanAcc);
      }

      System.out.printf(
          "CADENCE_HARDENING jitterDetected=%d/%d (%.1f%%) suspended=%d riskPersisted=%d/%d"
              + " banPersisted=%d/%d humanFalsePos=%d/%d%n",
          detectedBots.size(), JITTER_BOT_COUNT, detectRate, suspendedBots.size(),
          riskHits, suspendedBots.size(), banHits, suspendedBots.size(),
          flaggedHumans.size(), HUMAN_COUNT);
    }
  }

  private static void simulateSixPercentJitterBots(
      Database db,
      L091_CadenceAndLootGuard guard,
      FairPlayEnforcementEngine.Policy policy,
      Random rng,
      Set<String> detectedBots,
      Set<String> suspendedBots) {
    long[] clocks = new long[JITTER_BOT_COUNT];
    for (int b = 0; b < JITTER_BOT_COUNT; b++) {
      clocks[b] = b < 25 ? BASE_EPOCH_MS + (b % 5) * 60L : BASE_EPOCH_MS + b * 2_117L;
    }
    for (int run = 0; run < RUNS_PER_ACTOR; run++) {
      for (int b = 0; b < JITTER_BOT_COUNT; b++) {
        String account = "jitter_bot_" + b;
        long charId = 30_000L + b;
        double jitterFactor = 1.0 + (rng.nextDouble() * 0.12 - 0.06);
        long intervalMs = Math.max(10_000L, Math.round(45_000.0 * jitterFactor));
        clocks[b] += intervalMs;
        long goldDelta = Math.round(18_000.0 * (1.0 + (rng.nextDouble() * 0.06 - 0.03)));
        L091_CadenceAndLootGuard.Assessment res = guard.observe(
            db, account, charId, clocks[b],
            EconomyAndProtocolValidator.Source.LOOT, goldDelta, intervalMs, policy);
        if (res.flagged()) {
          detectedBots.add(account);
          if (res.decision() != null
              && res.decision().grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND) {
            suspendedBots.add(account);
          }
        }
      }
    }
  }

  private static void simulateNormalHumans(
      Database db,
      L091_CadenceAndLootGuard guard,
      FairPlayEnforcementEngine.Policy policy,
      Random rng,
      Set<String> flaggedHumans) {
    for (int h = 0; h < HUMAN_COUNT; h++) {
      String account = "normal_human_" + h;
      long charId = 50_000L + h;
      double baseMeanMs = (h < 3) ? 33_000.0 : 48_000.0 + h * 1_800.0;
      double cvTarget = 0.17 + (h % 5) * 0.03;
      long clockMs = BASE_EPOCH_MS + 7_000L + h * 5_321L;
      for (int run = 0; run < RUNS_PER_ACTOR; run++) {
        double pause = (run % 10 == 6) ? 1.50 : 1.0;
        long intervalMs = Math.max(12_000L,
            Math.round((baseMeanMs + rng.nextGaussian() * (baseMeanMs * cvTarget)) * pause));
        clockMs += intervalMs;
        long baseGold = (h < 3) ? 42_000L : 18_000L;
        long goldDelta = Math.max(4_000L,
            Math.round(baseGold + rng.nextGaussian() * (baseGold * 0.20)));
        L091_CadenceAndLootGuard.Assessment res = guard.observe(
            db, account, charId, clockMs,
            EconomyAndProtocolValidator.Source.LOOT, goldDelta, intervalMs, policy);
        if (res.flagged()) {
          flaggedHumans.add(account);
        }
      }
    }
  }

  private static void seedAuctionSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT DEFAULT 'LOW')");
    exec(db, "CREATE TABLE p12_content_item_price(item_id TEXT PRIMARY KEY,"
        + " grade TEXT DEFAULT 'LOW', item_level INTEGER DEFAULT 1,"
        + " sell_price INTEGER NOT NULL, buy_price INTEGER NOT NULL DEFAULT 0,"
        + " can_sell INTEGER NOT NULL DEFAULT 1)");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,Grade) VALUES"
        + "(1,'Equip_White_Wash_01','LOW'),"
        + "(2,'Equip_Epic_Firesale_01','EPIC')");
    exec(db, "INSERT INTO p12_content_item_price VALUES"
        + "('Equip_White_Wash_01','LOW',1,200,1000,1)");
    exec(db, "INSERT INTO game_character(id,account_id,name,gold) VALUES"
        + "(1001,1001,'WashSeller',1000000),(1099,1099,'WashBuyer',50000000),"
        + "(2001,2001,'NormalSeller',5000000),(2002,2002,'NormalBuyer',5000000)");
  }

  private static void verifyAuctionWashRollbackAuditAndFiresale(Path dir) throws Exception {
    L091_AuctionWashTradeGuard.clearConcentrationState();
    AtomicInteger callbackHits = new AtomicInteger();
    L091_AuctionWashTradeGuard.setBlockedAuditCallback(ignored -> callbackHits.incrementAndGet());
    Path dbPath = dir.resolve("l091-auction-hardening.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedAuctionSchema(db);
      int blockedCount = runTxWashTradeRollbackCases(db);
      L091_AuctionWashTradeGuard.flushPendingAudits();
      long persistedAuditRows = queryLong(db,
          "SELECT COUNT(*) FROM p12_market_audit_log WHERE item_id='Equip_White_Wash_01' AND blocked=1");
      check(blockedCount == 20, "all 20 500x wash trades must be hard-blocked, got " + blockedCount);
      check(callbackHits.get() == blockedCount,
          "non-tx audit callback count matches blocked count: " + callbackHits.get());
      check(persistedAuditRows == blockedCount,
          "p12_market_audit_log retained 100% after tx rollback: " + persistedAuditRows + "/" + blockedCount);

      verifyNormalEpicFiresaleZeroFalseBlock(db);
      verifyCollusiveLowPriceDumpEscalatesToWarn(db);

      System.out.printf(
          "AUCTION_HARDENING washBlocked=%d/20 txAuditPersisted=%d/%d callbackHits=%d epicFiresaleBlocked=0%n",
          blockedCount, persistedAuditRows, blockedCount, callbackHits.get());
    } finally {
      L091_AuctionWashTradeGuard.setBlockedAuditCallback(null);
    }
  }

  private static int runTxWashTradeRollbackCases(Database db) throws Exception {
    int blocked = 0;
    // 10 transactions with read-only before guard + rollback
    for (int i = 1; i <= 10; i++) {
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        try {
          L091_AuctionWashTradeGuard.guardAuctionDeal(
              conn, "AUCTION_BUYOUT", 1000L + i, 1001L, 1099L,
              "Equip_White_Wash_01", 500_000L, 1, BASE_TIME_SEC + i, true);
        } catch (P12MarketAudit.AbnormalPriceBlockedException expected) {
          blocked++;
          conn.rollback();
        }
      }
    }
    // 10 transactions that already hold a SQLite write lock before guard + rollback
    for (int i = 11; i <= 20; i++) {
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        try (PreparedStatement ps = conn.prepareStatement(
            "UPDATE game_character SET gold = gold - 1 WHERE id = 1099")) {
          ps.executeUpdate();
        }
        try {
          L091_AuctionWashTradeGuard.guardAuctionDeal(
              conn, "AUCTION_BUYOUT", 1000L + i, 1001L, 1099L,
              "Equip_White_Wash_01", 500_000L, 1, BASE_TIME_SEC + i, true);
        } catch (P12MarketAudit.AbnormalPriceBlockedException expected) {
          blocked++;
          conn.rollback();
        }
      }
    }
    return blocked;
  }

  private static void verifyNormalEpicFiresaleZeroFalseBlock(Database db) throws Exception {
    ItemAnchorHint epicHint = new ItemAnchorHint("EPIC", 0, 250_000L);
    List<Evaluation> results = new ArrayList<>();
    try (Connection conn = db.open()) {
      for (int i = 0; i < HUMAN_COUNT; i++) {
        long seller = 2001L;
        long buyer = 2002L;
        Evaluation eval = L091_AuctionWashTradeGuard.guardAuctionDeal(
            conn, "AUCTION_BUYOUT", 5000L + i, seller, buyer,
            "Equip_Epic_Firesale_01", 10_000L, 1, BASE_TIME_SEC + 500L + i, true, epicHint);
        results.add(eval);
      }
    }
    for (Evaluation eval : results) {
      check(!eval.blocked(), "normal EPIC firesale (10k vs 250k) must NOT be hard-blocked");
      check(eval.verdict() == Verdict.ALLOW,
          "normal EPIC firesale verdict must be ALLOW, got " + eval.verdict());
      check(eval.sellerSignal() == Signal.OK && eval.buyerSignal() == Signal.OK,
          "normal EPIC firesale must emit Signal.OK");
    }
  }

  private static void verifyCollusiveLowPriceDumpEscalatesToWarn(Database db) throws Exception {
    ItemAnchorHint epicHint = new ItemAnchorHint("EPIC", 0, 250_000L);
    CollusionContext sameIpSnipe = new CollusionContext(
        "203.0.113.77", "203.0.113.77", "dev-a", "dev-b", "", "", 800L);
    try (Connection conn = db.open()) {
      Evaluation eval = L091_AuctionWashTradeGuard.guardAuctionDeal(
          conn, "AUCTION_BUYOUT", 6001L, 1001L, 1099L,
          "Equip_Epic_Firesale_01", 10_000L, 1, BASE_TIME_SEC + 900L, true, epicHint, sameIpSnipe);
      check(!eval.blocked(), "collusive low-price dump must escalate to non-blocking WARN, not HARD_BLOCK");
      check(eval.verdict() == Verdict.WARN, "collusive low-price dump must produce Verdict.WARN");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l091-hardening-");
    verifyCadenceJitterDetectionAndPersistence(dir);
    verifyAuctionWashRollbackAuditAndFiresale(dir);
    System.out.println("PASS L091_CadenceAndAuctionHardeningTest assertions=" + assertions);
  }
}
