/* 【模块职责】验证 L116ForensicsPipeline 的只读 SQLite 端到端四阶段编排、模型桥接、裁剪保护、确定性与 50k 性能预算。
 * 【上游入口与下游输出】独立 main 入口运行隔离临时 SQLite 账本与 50,000 边内存基准；全部通过退出码 0，失败抛 AssertionError。
 * 【线程模型与不变量】单线程隔离临时库测试，所有取证查询均在 mode=ro 或 PRAGMA query_only=ON 连接上执行，不修改存量文件。
 * 【安全修改指南】运行 python3 server-source/build.py 后编译并执行 org.jfzr.forensics.L116ForensicsPipelineTest。
 */

package org.jfzr.forensics;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.forensics.L116ForensicsPipeline.PipelineConfig;
import org.jfzr.forensics.L116ForensicsPipeline.PipelineResult;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AccountTransferEdge;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AuctionDealMeta;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AuctionPriceEvent;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.Channel;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.LedgerSnapshot;
import org.jfzr.forensics.L116RiskReportExporter.AccountRisk;
import org.jfzr.forensics.L116RiskReportExporter.ExportOptions;

public final class L116ForensicsPipelineTest {
  private static final long BASE_MS = 1_800_000_000_000L;
  private static final int BENCHMARK_EDGES = 50_000;
  private static final long MAX_BENCHMARK_MS = 500L;
  private static final Pattern WRITE_SQL_PATTERN = Pattern.compile(
      "(?i)\\b(INSERT|UPDATE|DELETE|REPLACE|DROP|ALTER)\\b");
  private static int checks;

  private L116ForensicsPipelineTest() {}

  public static void main(String[] args) throws Exception {
    testWritableConnectionRejected();
    testEndToEndFourStageSqlitePipelineAndDeterminism();
    testNonNumericAccountIdsAndPruning();
    testFiftyThousandEdgePerformanceBudget();
    testStaticZeroWriteSqlAndZeroBanDependencies();
    System.out.printf(Locale.ROOT, "PASS L116ForensicsPipelineTest checks=%d%n", checks);
  }

  private static void testWritableConnectionRejected() throws Exception {
    Path dbFile = Files.createTempFile("l116-pipe-ro-", ".db");
    try {
      try (Connection rw = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
        installSchemas(rw);
        boolean rejected = false;
        try {
          L116ForensicsPipeline.runReadOnly(rw, BASE_MS, BASE_MS + 10_000L);
        } catch (SQLException expected) {
          rejected = true;
        }
        check(rejected, "Writable connection must be rejected by L116ForensicsPipeline.runReadOnly");
      }
      try (Connection ro = DriverManager.getConnection("jdbc:sqlite:file:" + dbFile + "?mode=ro")) {
        PipelineResult res = L116ForensicsPipeline.runReadOnly(ro, BASE_MS, BASE_MS + 10_000L);
        check(res.reportJson().contains("\"schemaVersion\":\"l116.risk-report.v1\""),
            "mode=ro connection produces valid l116.risk-report.v1 JSON on empty ledger");
      }
      try (Connection mem = DriverManager.getConnection("jdbc:sqlite::memory:")) {
        installSchemas(mem);
        try (Statement st = mem.createStatement()) {
          st.execute("PRAGMA query_only = ON");
        }
        PipelineResult res = L116ForensicsPipeline.runReadOnly(mem, BASE_MS, BASE_MS + 10_000L);
        check(res.riskReport().accounts().isEmpty(), "PRAGMA query_only=ON succeeds on empty ledger");
      }
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testEndToEndFourStageSqlitePipelineAndDeterminism() throws Exception {
    Path dbFile = createSeededEndToEndDb();
    try (Connection ro = DriverManager.getConnection("jdbc:sqlite:file:" + dbFile + "?mode=ro")) {
      long endMs = BASE_MS + 3_600_000L;
      PipelineResult run1 = L116ForensicsPipeline.runReadOnly(ro, BASE_MS, endMs);
      PipelineResult run2 = L116ForensicsPipeline.runReadOnly(ro, BASE_MS, endMs);

      // Byte-for-byte determinism across repeated runs.
      check(run1.reportJson().equals(run2.reportJson()),
          "Repeated runReadOnly calls must produce byte-identical JSON");
      check(run1.reportJson().startsWith("{\"schemaVersion\":\"l116.risk-report.v1\",\"readOnlyGuarantee\":true"),
          "JSON must emit l116.risk-report.v1 schema and readOnlyGuarantee=true");

      // 1. Star farming hub detected.
      boolean hubDetected = run1.forensicsReport().starHubs().stream()
          .anyMatch(h -> "account:3900".equals(h.hubAccount()));
      check(hubDetected, "Star farming hub account:3900 must be detected");

      // 2. 4-hop cross-channel wash cycle (TRADE->MAIL->AUCTION->GUILD) detected.
      Set<String> expectedCycle = Set.of("account:4001", "account:4002", "account:4003", "account:4004");
      boolean cycleDetected = run1.forensicsReport().washCycles().stream()
          .anyMatch(c -> new HashSet<>(c.accounts()).containsAll(expectedCycle));
      check(cycleDetected, "4-hop cross-channel wash cycle must be detected end-to-end");

      // 3. 10x overpriced junk auction detected by BOTH graph engine and L116AuctionMadScorer.
      boolean graphAuctionDetected = run1.forensicsReport().auctionOutliers().stream()
          .anyMatch(a -> "account:5001".equals(a.buyerAccount()) && "account:5002".equals(a.sellerAccount()));
      check(graphAuctionDetected, "10x overpriced junk auction detected in ForensicsReport");
      boolean madAuctionDetected = run1.auctionReport().anomalies().stream()
          .anyMatch(a -> a.buyerId() == 5001L && a.sellerId() == 5002L);
      check(madAuctionDetected, "10x overpriced junk auction detected in L116AuctionMadScorer");

      // 4. Risk fusion includes all 3 patterns + downstream cashout + excludes innocent isolated typo.
      Map<String, AccountRisk> riskByAcc = indexRisks(run1.riskReport().accounts());
      check(riskByAcc.containsKey("account:3900")
          && riskByAcc.get("account:3900").matchedOperators().contains("STAR_HUB"),
          "RiskReport fuses STAR_HUB for account:3900");
      check(riskByAcc.containsKey("account:3999")
          && riskByAcc.get("account:3999").matchedOperators().contains("TAINT_DOWNSTREAM"),
          "RiskReport captures downstream cashout taint for account:3999");
      check(riskByAcc.containsKey("account:4001")
          && riskByAcc.get("account:4001").matchedOperators().contains("WASH_CYCLE"),
          "RiskReport fuses WASH_CYCLE for account:4001");
      check(riskByAcc.containsKey("account:5001")
          && riskByAcc.get("account:5001").matchedOperators().contains("AUCTION_MAD_ANOMALY"),
          "RiskReport fuses AUCTION_MAD_ANOMALY for account:5001");
      check(!riskByAcc.containsKey("account:6100") && !riskByAcc.containsKey("account:6101"),
          "Isolated unlinked high-price auction players must not be falsely flagged");

      // 5. Stage clear legitimate gold read and preserved in snapshot.
      check(run1.snapshot().legitimateGoldByAccount().getOrDefault("account:6001", 0L) == 50_000L,
          "Legitimate stage_clear gold captured in LedgerSnapshot");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testNonNumericAccountIdsAndPruning() {
    List<AccountTransferEdge> edges = new ArrayList<>();
    List<AuctionPriceEvent> deals = new ArrayList<>();
    String weirdBuyer = "weird!@#buyer";
    String weirdSeller = "account:999999999999999999999999";
    String charRelayer = "character:Alice";

    // Co-graph link between weirdBuyer and weirdSeller via charRelayer.
    edges.add(new AccountTransferEdge(
        charRelayer, weirdBuyer, Channel.MAIL, "GOLD", 0L, 5_000L, BASE_MS + 100L, 1L, false, null));
    edges.add(new AccountTransferEdge(
        charRelayer, weirdSeller, Channel.TRADE, "GOLD", 0L, 5_000L, BASE_MS + 200L, 2L, false, null));

    // 10 normal baseline deals + 1 overpriced deal with non-numeric IDs.
    for (int i = 0; i < 10; i++) {
      String b = "account:" + (7001 + i);
      String s = "account:" + (7101 + i);
      deals.add(new AuctionPriceEvent(
          100L + i, "AUCTION", 100L + i, "white_pebble", 1_000L, 1, 1_000L, s, b, i, i, BASE_MS + 300L + i));
    }
    deals.add(new AuctionPriceEvent(
        200L, "AUCTION", 200L, "white_pebble", 15_000L, 1, 15_000L,
        weirdSeller, weirdBuyer, 0L, 0L, BASE_MS + 500L));
    edges.add(new AccountTransferEdge(
        weirdBuyer, weirdSeller, Channel.AUCTION, "GOLD", 0L, 15_000L, BASE_MS + 500L, 0L, false,
        new AuctionDealMeta(200L, "AUCTION", "white_pebble", 15_000L, 1, 15_000L)));

    // Add 16 feeders to a non-numeric hub so pruning can be tested cleanly.
    String weirdHub = "hub:non_numeric_boss";
    for (int i = 0; i < 16; i++) {
      edges.add(new AccountTransferEdge(
          "bot_alpha_" + i, weirdHub, Channel.MAIL, "GOLD", 0L, 20_000L, BASE_MS + 1000L + i * 10L,
          300L + i, false, null));
    }

    LedgerSnapshot snapshot = new LedgerSnapshot(edges, deals, List.of(), List.of(), Map.of());
    PipelineConfig prunedCfg = new PipelineConfig(
        L116ForensicsModels.ForensicsConfig.defaults(),
        L116AuctionMadScorer.Config.defaults(),
        new ExportOptions(6, 3, 6),
        8,
        "pruned-test",
        BASE_MS + 9999L);

    PipelineResult res = L116ForensicsPipeline.runOnSnapshot(snapshot, BASE_MS, BASE_MS + 10_000L, prunedCfg);
    Map<String, AccountRisk> riskByAcc = indexRisks(res.riskReport().accounts());
    check(riskByAcc.containsKey(weirdBuyer) && riskByAcc.containsKey(weirdSeller),
        "Non-numeric and overflow account IDs safely mapped and preserved in RiskReport");
    check(riskByAcc.containsKey(weirdHub), "Non-numeric hub account detected");
    check(res.reportJson().contains("\"exportedNodes\":6"),
        "Exported nodes pruned to maxNodes=6");
    check(res.reportJson().contains("\"exportedEdges\":3"),
        "Exported edges pruned to maxEdges=3");
    check(res.reportJson().contains("\"truncated\":true"),
        "Pruned report marks truncated=true");
  }

  private static void testFiftyThousandEdgePerformanceBudget() {
    LedgerSnapshot snapshot = buildFiftyThousandSnapshot(new Random(2026116L));
    check(snapshot.transfers().size() == BENCHMARK_EDGES,
        "Benchmark snapshot must contain exactly 50,000 edges");

    // JIT warm-up
    PipelineResult warmup = L116ForensicsPipeline.runOnSnapshot(
        snapshot, BASE_MS, BASE_MS + 86_400_000L, PipelineConfig.defaults());

    long startNs = System.nanoTime();
    PipelineResult timed = L116ForensicsPipeline.runOnSnapshot(
        snapshot, BASE_MS, BASE_MS + 86_400_000L, PipelineConfig.defaults());
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;

    System.out.printf(Locale.ROOT,
        "BENCHMARK L116ForensicsPipeline 50k: elapsed=%dms, accounts=%d, nodes=%d, edges=%d, jsonBytes=%d%n",
        elapsedMs,
        timed.riskReport().accounts().size(),
        timed.riskReport().nodes().size(),
        timed.riskReport().edges().size(),
        timed.reportJson().length());

    check(warmup.reportJson().equals(timed.reportJson()),
        "50k benchmark warm-up and timed runs must produce byte-identical JSON");
    check(elapsedMs <= MAX_BENCHMARK_MS,
        "50k end-to-end orchestration exceeded 500ms budget: " + elapsedMs + "ms");
  }

  private static void testStaticZeroWriteSqlAndZeroBanDependencies() throws Exception {
    Path src = Path.of("server-source/src/main/java/org/jfzr/forensics/L116ForensicsPipeline.java");
    if (!Files.exists(src)) {
      src = Path.of("src/main/java/org/jfzr/forensics/L116ForensicsPipeline.java");
    }
    check(Files.exists(src), "L116ForensicsPipeline.java source found for static scan");
    String code = Files.readString(src, StandardCharsets.UTF_8);
    check(!WRITE_SQL_PATTERN.matcher(code).find(),
        "L116ForensicsPipeline.java must contain 0 write SQL keywords");
    check(!code.contains("FairPlayBanStore") && !code.contains("enforceDecision"),
        "L116ForensicsPipeline.java must contain 0 ban enforcement dependencies");
  }

  private static Path createSeededEndToEndDb() throws Exception {
    Path dbFile = Files.createTempFile("l116-pipe-e2e-", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      installSchemas(conn);
      seedStarFarmingRing(conn);
      seedFourHopWashCycle(conn);
      seedAuctionMarketAndOverpricedDeal(conn);
      seedNormalPlayersAndStageClear(conn);
    }
    return dbFile;
  }

  private static void seedStarFarmingRing(Connection conn) throws SQLException {
    insertChar(conn, 3900, "StarHub", 3900);
    insertChar(conn, 3999, "Cashout", 3999);
    for (int i = 1; i <= 20; i++) {
      long id = 3000L + i;
      insertChar(conn, id, "Bot" + i, id);
      long ts = BASE_MS + 10_000L + i * 1_000L;
      long txSend = insertTx(conn, ts, 0x59D4, "ordinary-mail:send:3900:" + i);
      insertPair(conn, txSend, ts, "character:" + id, "escrow:mail:3900:" + i, "GOLD", 0, 100_000, 0x59D4, 1);
      long txClaim = insertTx(conn, ts + 200L, 0x3096, "ordinary-mail:claim:3900:" + i);
      insertPair(conn, txClaim, ts + 200L, "escrow:mail:3900:" + i, "character:3900", "GOLD", 0, 100_000, 0x3096, 1);
    }
    // Hub sends part of funds to cashout (keeping netInflowRatio >= 0.55).
    long tsOut = BASE_MS + 50_000L;
    long txOut = insertTx(conn, tsOut, 0x5005, "trade:star_cashout");
    insertPair(conn, txOut, tsOut, "character:3900", "trade:star_cashout", "GOLD", 0, 400_000, 0x5005, 1);
    insertPair(conn, txOut, tsOut, "trade:star_cashout", "character:3999", "GOLD", 0, 400_000, 0x5005, 2);
  }

  private static void seedFourHopWashCycle(Connection conn) throws SQLException {
    for (long id = 4001L; id <= 4004L; id++) {
      insertChar(conn, id, "Wash" + id, id);
    }
    // Hop 1 (TRADE): 4001 -> 4002 (500,000)
    long t1 = BASE_MS + 100_000L;
    long tx1 = insertTx(conn, t1, 0x5005, "trade:wash1");
    insertPair(conn, tx1, t1, "character:4001", "trade:wash1", "GOLD", 0, 500_000, 0x5005, 1);
    insertPair(conn, tx1, t1, "trade:wash1", "character:4002", "GOLD", 0, 500_000, 0x5005, 2);

    // Hop 2 (MAIL): 4002 -> 4003 (480,000)
    long t2 = BASE_MS + 160_000L;
    long tx2a = insertTx(conn, t2, 0x59D4, "ordinary-mail:send:4003:801");
    insertPair(conn, tx2a, t2, "character:4002", "escrow:mail:4003:801", "GOLD", 0, 480_000, 0x59D4, 1);
    long tx2b = insertTx(conn, t2 + 500L, 0x3096, "ordinary-mail:claim:4003:801");
    insertPair(conn, tx2b, t2 + 500L, "escrow:mail:4003:801", "character:4003", "GOLD", 0, 480_000, 0x3096, 1);

    // Hop 3 (AUCTION): 4003 -> 4004 (460,000)
    long t3 = BASE_MS + 220_000L;
    long tx3 = insertTx(conn, t3, 0x3356, "auction:release:901:1");
    insertPair(conn, tx3, t3, "character:4003", "character:4004", "GOLD", 0, 460_000, 0x3356, 1);
    insertDeal(conn, "AUCTION_ESCROW", 901, "wash_token", 460_000, 1, 4004, 4003, t3 / 1000L);

    // Hop 4 (GUILD 2-hop): 4004 -> guild:88 -> 4001 (440,000)
    long t4 = BASE_MS + 280_000L;
    long tx4a = insertTx(conn, t4, 0x7001, "guild:deposit:4004");
    insertPair(conn, tx4a, t4, "character:4004", "guild:88", "GOLD", 0, 440_000, 0x7001, 1);
    long tx4b = insertTx(conn, t4 + 500L, 0x7002, "guild:gold:dist:4001");
    insertPair(conn, tx4b, t4 + 500L, "guild:88", "character:4001", "GOLD", 0, 440_000, 0x7002, 1);
  }

  private static void seedAuctionMarketAndOverpricedDeal(Connection conn) throws SQLException {
    insertChar(conn, 5001, "RmtBuyer", 5001);
    insertChar(conn, 5002, "RmtSeller", 5002);
    for (int i = 1; i <= 30; i++) {
      insertChar(conn, 6000L + i, "Player" + i, 6000L + i);
    }
    insertChar(conn, 6100, "InnocentBuyer", 6100);
    insertChar(conn, 6101, "InnocentSeller", 6101);

    // 15 normal baseline market deals for junk_stone_01 at ~1,000 gold.
    for (int i = 0; i < 15; i++) {
      long ts = BASE_MS + 400_000L + i * 2_000L;
      long seller = 6001L + i;
      long buyer = 6016L + i;
      long price = 950L + (i % 5) * 25L;
      insertDeal(conn, "AUCTION_BUYOUT", 1000L + i, "junk_stone_01", price, 1, seller, buyer, ts / 1000L);
    }

    // Co-graph non-auction MAIL link between 5001 and 5002.
    long tMail = BASE_MS + 450_000L;
    long txM1 = insertTx(conn, tMail, 0x59D4, "ordinary-mail:send:5002:901");
    insertPair(conn, txM1, tMail, "character:5001", "escrow:mail:5002:901", "GOLD", 0, 5_000, 0x59D4, 1);
    long txM2 = insertTx(conn, tMail + 500L, 0x3096, "ordinary-mail:claim:5002:901");
    insertPair(conn, txM2, tMail + 500L, "escrow:mail:5002:901", "character:5002", "GOLD", 0, 5_000, 0x3096, 1);

    // 10x overpriced junk auction deal between co-graph linked 5001 (buyer) and 5002 (seller).
    long tAuc = BASE_MS + 460_000L;
    long txAuc = insertTx(conn, tAuc, 0x3356, "auction:release:2001:1");
    insertPair(conn, txAuc, tAuc, "character:5001", "character:5002", "GOLD", 0, 12_000, 0x3356, 1);
    insertDeal(conn, "AUCTION_ESCROW", 2001, "junk_stone_01", 12_000, 1, 5002, 5001, tAuc / 1000L);

    // Isolated unlinked 10x typo between innocent players (must not be flagged).
    long tTypo = BASE_MS + 470_000L;
    insertDeal(conn, "AUCTION_BUYOUT", 2002, "junk_stone_01", 12_000, 1, 6101, 6100, tTypo / 1000L);
  }

  private static void seedNormalPlayersAndStageClear(Connection conn) throws SQLException {
    long tStage = BASE_MS + 5_000L;
    long txStage = insertTx(conn, tStage, 0x3BBF, "stage:clear-gold:6001:1");
    insertPair(conn, txStage, tStage, "system:stage_clear", "character:6001", "GOLD", 0, 50_000, 0x3BBF, 1);

    // Normal player trade.
    long tNorm = BASE_MS + 500_000L;
    long txNorm = insertTx(conn, tNorm, 0x5005, "trade:normal_1");
    insertPair(conn, txNorm, tNorm, "character:6001", "trade:normal_1", "GOLD", 0, 3_000, 0x5005, 1);
    insertPair(conn, txNorm, tNorm, "trade:normal_1", "character:6002", "GOLD", 0, 3_000, 0x5005, 2);
  }

  private static LedgerSnapshot buildFiftyThousandSnapshot(Random rng) {
    List<AccountTransferEdge> edges = new ArrayList<>(BENCHMARK_EDGES);
    List<AuctionPriceEvent> deals = new ArrayList<>(1_100);
    long txSeq = 1L;
    long dealSeq = 1L;

    // 1 star hub with 40 feeders.
    for (int i = 0; i < 40; i++) {
      edges.add(new AccountTransferEdge(
          "account:" + (10_000 + i), "account:90001", Channel.MAIL, "GOLD", 0L,
          80_000L + rng.nextInt(10_000), BASE_MS + i * 1_000L, txSeq++, false, null));
    }
    edges.add(new AccountTransferEdge(
        "account:90001", "account:90002", Channel.TRADE, "GOLD", 0L,
        500_000L, BASE_MS + 100_000L, txSeq++, false, null));

    // 500 auction baseline deals + 5 overpriced co-graph linked deals.
    for (int i = 0; i < 500; i++) {
      long b = 20_000L + rng.nextInt(1_500);
      long s = 20_000L + rng.nextInt(1_500);
      if (b == s) {
        s++;
      }
      long price = 950L + rng.nextInt(100);
      long ts = BASE_MS + 200_000L + i * 100L;
      deals.add(new AuctionPriceEvent(
          dealSeq++, "AUCTION", dealSeq, "bench_junk_" + (i % 5), price, 1, price,
          "account:" + s, "account:" + b, s, b, ts));
      edges.add(new AccountTransferEdge(
          "account:" + b, "account:" + s, Channel.AUCTION, "GOLD", 0L, price, ts, txSeq++, false,
          new AuctionDealMeta(dealSeq, "AUCTION", "bench_junk_" + (i % 5), price, 1, price)));
    }
    for (int k = 0; k < 5; k++) {
      long b = 80_001L + k * 2L;
      long s = 80_002L + k * 2L;
      long ts = BASE_MS + 500_000L + k * 10_000L;
      edges.add(new AccountTransferEdge(
          "account:" + b, "account:" + s, Channel.MAIL, "GOLD", 0L, 4_000L, ts - 1_000L, txSeq++, false, null));
      deals.add(new AuctionPriceEvent(
          dealSeq++, "AUCTION", dealSeq, "bench_junk_" + k, 15_000L, 1, 15_000L,
          "account:" + s, "account:" + b, s, b, ts));
      edges.add(new AccountTransferEdge(
          "account:" + b, "account:" + s, Channel.AUCTION, "GOLD", 0L, 15_000L, ts, txSeq++, false,
          new AuctionDealMeta(dealSeq, "AUCTION", "bench_junk_" + k, 15_000L, 1, 15_000L)));
    }

    // Fill remaining edges with normal player transfers.
    while (edges.size() < BENCHMARK_EDGES) {
      int u = rng.nextInt(2_000);
      int v = (u + 1 + rng.nextInt(1_999)) % 2_000;
      edges.add(new AccountTransferEdge(
          "account:" + (20_000 + u), "account:" + (20_000 + v), Channel.TRADE, "GOLD", 0L,
          500L + rng.nextInt(8_000), BASE_MS + rng.nextInt(86_400_000), txSeq++, false, null));
    }
    return new LedgerSnapshot(edges, deals, List.of(), List.of(), Map.of());
  }

  private static Map<String, AccountRisk> indexRisks(List<AccountRisk> accounts) {
    Map<String, AccountRisk> map = new java.util.HashMap<>(accounts.size() * 2);
    for (AccountRisk r : accounts) {
      map.put(r.accountId(), r);
    }
    return map;
  }

  private static void installSchemas(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA foreign_keys = ON");
      st.execute("""
          CREATE TABLE IF NOT EXISTS game_character (
            id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL,
            gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0
          )
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS economy_ledger_tx (
            tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,
            reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),
            request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)
          ) STRICT
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS economy_double_entry_journal (
            tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,
            source_account TEXT NOT NULL, sink_account TEXT NOT NULL,
            asset_type TEXT NOT NULL, item_uid INTEGER NOT NULL,
            delta_amount INTEGER NOT NULL, reason_opcode INTEGER NOT NULL,
            balance_after INTEGER NOT NULL, pair_no INTEGER NOT NULL,
            side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),
            PRIMARY KEY(tx_id, pair_no, side),
            FOREIGN KEY(tx_id, timestamp_ms, reason_opcode)
              REFERENCES economy_ledger_tx(tx_id, timestamp_ms, reason_opcode)
          ) STRICT, WITHOUT ROWID
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS p12_market_deal_history (
            deal_id INTEGER PRIMARY KEY AUTOINCREMENT,
            channel TEXT NOT NULL, ref_id INTEGER NOT NULL, item_id TEXT NOT NULL,
            unit_price INTEGER NOT NULL, quantity INTEGER NOT NULL,
            seller_id INTEGER NOT NULL, buyer_id INTEGER NOT NULL, settled_at INTEGER NOT NULL
          )
          """);
    }
  }

  private static void insertChar(Connection conn, long id, String name, long accountId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO game_character(id, name, account_id) VALUES(?,?,?)")) {
      ps.setLong(1, id);
      ps.setString(2, name);
      ps.setLong(3, accountId);
      ps.executeUpdate();
    }
  }

  private static long insertTx(Connection conn, long tsMs, int opcode, String key) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO economy_ledger_tx(timestamp_ms, reason_opcode, request_key) VALUES(?,?,?) RETURNING tx_id")) {
      ps.setLong(1, tsMs);
      ps.setInt(2, opcode);
      ps.setString(3, key);
      try (var rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void insertPair(
      Connection conn, long txId, long tsMs, String source, String sink, String asset,
      long itemUid, long amount, int opcode, int pairNo) throws SQLException {
    String sql = "INSERT INTO economy_double_entry_journal"
        + "(tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,"
        + "delta_amount,reason_opcode,balance_after,pair_no,side) VALUES(?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int side : new int[] {-1, 1}) {
        ps.setLong(1, txId);
        ps.setLong(2, tsMs);
        ps.setString(3, source);
        ps.setString(4, sink);
        ps.setString(5, asset);
        ps.setLong(6, itemUid);
        ps.setLong(7, side * amount);
        ps.setInt(8, opcode);
        ps.setLong(9, Math.max(0L, side * amount));
        ps.setInt(10, pairNo);
        ps.setInt(11, side);
        ps.executeUpdate();
      }
    }
  }

  private static void insertDeal(
      Connection conn, String channel, long refId, String itemId, long unitPrice,
      int qty, long sellerId, long buyerId, long settledAt) throws SQLException {
    String sql = "INSERT INTO p12_market_deal_history"
        + "(channel,ref_id,item_id,unit_price,quantity,seller_id,buyer_id,settled_at)"
        + " VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, channel);
      ps.setLong(2, refId);
      ps.setString(3, itemId);
      ps.setLong(4, unitPrice);
      ps.setInt(5, qty);
      ps.setLong(6, sellerId);
      ps.setLong(7, buyerId);
      ps.setLong(8, settledAt);
      ps.executeUpdate();
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    checks++;
  }
}
