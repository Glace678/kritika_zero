// 【模块职责】单元测试验证 L116AuctionMadScorer 与 L116AuctionCoGraphIndex 的全服 MAD 评分、边界处理与共图交叉验证。
// 【上游入口与下游输出】独立运行覆盖 10x 溢价垃圾拍卖、mad==0 边界、小样本冷启动、正常高价防误报、只读库加载与 50,000 笔基准。
// 【线程模型与不变量】单测使用隔离临时 SQLite 与确定性随机种子，不修改正式库或存量业务表。
// 【安全修改指南】以 java -ea org.jfzr.forensics.L116AuctionMadScorerTest 运行，任何阈值或算法变更后必须复测。

package org.jfzr.forensics;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.forensics.L116AuctionCoGraphIndex.CoGraphRelation;
import org.jfzr.forensics.L116AuctionCoGraphIndex.FlowEdge;
import org.jfzr.forensics.L116AuctionMadScorer.AuctionDeal;
import org.jfzr.forensics.L116AuctionMadScorer.BaselineSource;
import org.jfzr.forensics.L116AuctionMadScorer.ItemBaseline;
import org.jfzr.forensics.L116AuctionMadScorer.ScoredAuctionAnomaly;
import org.jfzr.forensics.L116AuctionMadScorer.ScoringReport;

public final class L116AuctionMadScorerTest {
  private static int assertions;

  private L116AuctionMadScorerTest() {}

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L116AuctionMadScorerTest failed: " + label);
    }
  }

  private static AuctionDeal deal(
      long id, String itemId, String cat, String grade, long price, long seller, long buyer) {
    return new AuctionDeal(id, "AUCTION", id, itemId, cat, grade, price, 1, seller, buyer, 1_700_000_000L + id);
  }

  private static void verifyTenXJunkAuctionAndCoGraphTypes() {
    List<FlowEdge> edges = new ArrayList<>();
    long hub = 9001L;
    for (long bot = 1001L; bot <= 1010L; bot++) {
      edges.add(new FlowEdge(bot, hub, 50_000L, "MAIL"));
    }
    edges.add(new FlowEdge(2001L, 2002L, 80_000L, "TRADE"));
    edges.add(new FlowEdge(2002L, 2003L, 80_000L, "TRADE"));
    edges.add(new FlowEdge(2003L, 2001L, 80_000L, "TRADE"));
    edges.add(new FlowEdge(3001L, 3002L, 30_000L, "MAIL"));
    edges.add(new FlowEdge(4001L, 4500L, 40_000L, "TRADE"));
    edges.add(new FlowEdge(4500L, 4002L, 40_000L, "TRADE"));
    L116AuctionCoGraphIndex graph = L116AuctionCoGraphIndex.fromFlowEdges(edges, 8);

    List<AuctionDeal> deals = new ArrayList<>();
    long id = 1L;
    for (int i = 0; i < 20; i++) {
      deals.add(deal(id++, "white_junk_sword", "WHITE_EQUIP", "COMMON", 950L + (i % 5) * 25L, 5000L + i, 6000L + i));
    }
    deals.add(deal(id++, "white_junk_sword", "WHITE_EQUIP", "COMMON", 10_000L, 1001L, 1002L));
    deals.add(deal(id++, "white_junk_sword", "WHITE_EQUIP", "COMMON", 12_000L, 2001L, 2003L));
    deals.add(deal(id++, "white_junk_sword", "WHITE_EQUIP", "COMMON", 11_000L, 3001L, 3002L));
    deals.add(deal(id++, "white_junk_sword", "WHITE_EQUIP", "COMMON", 10_500L, 4001L, 4002L));
    deals.add(deal(id++, "white_junk_sword", "WHITE_EQUIP", "COMMON", 10_200L, 7001L, 7002L));
    deals.add(deal(id++, "white_junk_sword", "WHITE_EQUIP", "COMMON", 10_300L, 7001L, 7002L));
    deals.add(deal(id++, "white_junk_sword", "WHITE_EQUIP", "COMMON", 10_400L, 7001L, 7002L));

    ScoringReport report = new L116AuctionMadScorer().score(deals, graph);
    check(report.anomalies().size() == 7, "all 7 wash deals detected despite 25% wash contamination");
    Map<Long, ScoredAuctionAnomaly> byId = new HashMap<>();
    for (ScoredAuctionAnomaly a : report.anomalies()) {
      byId.put(a.dealId(), a);
    }
    check(byId.get(21L).coGraphRelations().contains(CoGraphRelation.SHARED_WAREHOUSE_HUB), "shared hub detected");
    check(byId.get(21L).sharedAnchorAccountId() == hub, "shared hub anchor id reported");
    check(byId.get(22L).coGraphRelations().contains(CoGraphRelation.SAME_SCC_CYCLE), "SCC cycle detected");
    check(byId.get(23L).coGraphRelations().contains(CoGraphRelation.NON_AUCTION_DIRECT), "direct non-auction detected");
    check(byId.get(24L).coGraphRelations().contains(CoGraphRelation.NON_AUCTION_TWO_HOP), "2-hop non-auction detected");
    check(byId.get(24L).sharedAnchorAccountId() == 4500L, "2-hop relay anchor id reported");
    check(byId.get(25L).coGraphRelations().contains(CoGraphRelation.REPEATED_DIRECTIONAL_DEAL), "repeated deal detected");
  }

  private static void verifySharedIndexContract() {
    Map<Long, List<Long>> dir = Map.of(10L, List.of(20L), 20L, List.of(10L));
    Map<Long, Integer> sccs = Map.of(10L, 7, 20L, 7);
    Set<Long> hubs = Set.of(99L);
    L116AuctionCoGraphIndex shared = L116AuctionCoGraphIndex.fromSharedIndex(dir, null, sccs, hubs, 8);
    check(shared.nodeCount() == 2, "shared index mirrors undirected adjacency");
    check(shared.warehouseHubCount() == 1, "shared index preserves precomputed hubs");
    check(shared.cycleSccNodeCount() == 2, "shared index preserves precomputed SCCs");
    var ev = shared.verify(10L, 20L, 1, 3);
    check(ev.linked() && ev.relations().contains(CoGraphRelation.SAME_SCC_CYCLE), "shared index SCC match");
    check(ev.relations().contains(CoGraphRelation.NON_AUCTION_DIRECT), "shared index direct match");
  }

  private static void verifyMadZeroDegenerateBoundary() {
    L116AuctionCoGraphIndex graph = L116AuctionCoGraphIndex.fromFlowEdges(
        List.of(new FlowEdge(101L, 102L, 10_000L, "MAIL")), 8);
    List<AuctionDeal> deals = new ArrayList<>();
    long id = 1L;
    for (int i = 0; i < 15; i++) {
      deals.add(deal(id++, "fixed_white_mat", "JUNK_MAT", "COMMON", 1_000L, 500L + i, 600L + i));
    }
    deals.add(deal(id++, "fixed_white_mat", "JUNK_MAT", "COMMON", 10_000L, 101L, 102L));
    for (int i = 0; i < 10; i++) {
      deals.add(deal(id++, "penny_scrap", "JUNK_MAT", "COMMON", 1L, 700L + i, 800L + i));
    }
    deals.add(deal(id++, "penny_scrap", "JUNK_MAT", "COMMON", 10L, 101L, 102L));

    ScoringReport report = new L116AuctionMadScorer().score(deals, graph);
    ItemBaseline whiteBase = report.itemBaselines().get("fixed_white_mat");
    ItemBaseline pennyBase = report.itemBaselines().get("penny_scrap");
    check(whiteBase.mad() == 0.0 && whiteBase.madDegenerate(), "mad == 0 detected for fixed_white_mat");
    check(Math.abs(whiteBase.effectiveScale() - 100.0) < 1e-6, "floor scale = median * 0.10");
    check(pennyBase.mad() == 0.0 && pennyBase.madDegenerate(), "mad == 0 detected for penny_scrap");
    check(Math.abs(pennyBase.effectiveScale() - 1.0) < 1e-6, "floor scale clamped to 1.0");
    check(report.anomalies().size() == 2, "both mad==0 10x washes detected without NaN/Inf");
    for (ScoredAuctionAnomaly a : report.anomalies()) {
      check(Double.isFinite(a.modifiedZScore()) && Double.isFinite(a.madMultiple()), "finite scores on mad==0");
    }
  }

  private static void verifyColdStartSmallSampleBoundary() {
    L116AuctionCoGraphIndex graph = L116AuctionCoGraphIndex.fromFlowEdges(
        List.of(new FlowEdge(201L, 202L, 50_000L, "MAIL")), 8);
    List<AuctionDeal> deals = new ArrayList<>();
    long id = 1L;
    for (int i = 0; i < 10; i++) {
      deals.add(deal(id++, "common_mat_anchor", "JUNK_MAT", "COMMON", 500L, 1000L + i, 2000L + i));
    }
    deals.add(deal(id++, "brand_new_junk", "JUNK_MAT", "COMMON", 500L, 3001L, 3002L));
    deals.add(deal(id++, "brand_new_junk", "JUNK_MAT", "COMMON", 6_000L, 201L, 202L));
    deals.add(deal(id++, "unique_mythic_blade", "MYTHIC_WEAPON", "MYTHIC", 500_000L, 3010L, 3011L));
    deals.add(deal(id++, "unique_mythic_blade", "MYTHIC_WEAPON", "MYTHIC", 5_000_000L, 201L, 202L));

    ScoringReport report = new L116AuctionMadScorer().score(deals, graph);
    check(report.coldStartFallbackDeals() == 2, "brand_new_junk used category/grade fallback");
    check(report.lowConfidenceSkippedDeals() == 2, "unique_mythic_blade skipped as low confidence");
    check(report.anomalies().size() == 1, "only fallback wash deal flagged; low-confidence skipped");
    ScoredAuctionAnomaly hit = report.anomalies().get(0);
    check("brand_new_junk".equals(hit.itemId()), "fallback anomaly item matches");
    check(hit.baselineSource() == BaselineSource.CATEGORY_GRADE_FALLBACK, "baseline source recorded");
  }

  private static void verifyNormalRareHighPriceNoFalsePositive() {
    L116AuctionCoGraphIndex graph = L116AuctionCoGraphIndex.fromFlowEdges(
        List.of(new FlowEdge(801L, 802L, 5_000L, "MAIL")), 8);
    List<AuctionDeal> deals = new ArrayList<>();
    long id = 1L;
    for (int i = 0; i < 20; i++) {
      deals.add(deal(id++, "epic_katana", "RARE_EQUIP", "EPIC", 100_000L + (i % 4) * 5_000L, 10L + i, 50L + i));
    }
    deals.add(deal(id++, "epic_katana", "RARE_EQUIP", "EPIC", 1_500_000L, 9001L, 9002L));
    deals.add(deal(id++, "epic_katana", "RARE_EQUIP", "EPIC", 2_000_000L, 9003L, 9004L));
    deals.add(deal(id++, "epic_katana", "RARE_EQUIP", "EPIC", 1_200_000L, 9005L, 9006L));
    deals.add(deal(id++, "epic_katana", "RARE_EQUIP", "EPIC", 180_000L, 801L, 802L));

    ScoringReport report = new L116AuctionMadScorer().score(deals, graph);
    check(report.anomalies().isEmpty(), "normal high-price rare gear & normal fluctuation produce 0 alerts");
    check(report.normalHighPriceFilteredCount() == 3, "all 3 unlinked high-price rare trades filtered");
  }

  private static void assertWritableRejected(Connection conn, long sinceSettledAt, String label) {
    boolean rejected = false;
    try {
      L116AuctionMadScorer.loadDealsReadOnly(conn, sinceSettledAt);
    } catch (SQLException expected) {
      rejected = true;
    }
    check(rejected, label);
  }

  private static void verifyReadOnlySqliteLoader() throws Exception {
    check(L116AuctionMadScorer.loadDealsReadOnly(null, 0L).isEmpty(), "null connection returns empty list");
    Path dbPath = Files.createTempFile("l116-mad-ro-", ".db");
    try {
      String rwUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath();
      String roUrl = "jdbc:sqlite:file:" + dbPath.toAbsolutePath() + "?mode=ro";
      try (Connection conn = DriverManager.getConnection(rwUrl)) {
        assertWritableRejected(conn, 0L, "writable file connection rejected before table exists");
        try (Connection roEmpty = DriverManager.getConnection(roUrl)) {
          List<AuctionDeal> empty = L116AuctionMadScorer.loadDealsReadOnly(roEmpty, 0L);
          check(empty.isEmpty(), "missing table returns empty list without creating table");
        }
        seedMarketDealHistory(conn);
        assertWritableRejected(conn, 1500L, "writable file connection rejected after seeding table");
      }
      try (Connection ro = DriverManager.getConnection(roUrl)) {
        List<AuctionDeal> loaded = L116AuctionMadScorer.loadDealsReadOnly(ro, 1500L);
        check(loaded.size() == 1 && loaded.get(0).unitPrice() == 10_000L, "mode=ro loader filters settled_at");
      }
      try (Connection mem = DriverManager.getConnection("jdbc:sqlite::memory:")) {
        seedMarketDealHistory(mem);
        assertWritableRejected(mem, 1500L, "writable in-memory SQLite connection rejected");
        try (Statement st = mem.createStatement()) {
          st.execute("PRAGMA query_only = ON");
        }
        List<AuctionDeal> loaded = L116AuctionMadScorer.loadDealsReadOnly(mem, 1500L);
        check(loaded.size() == 1 && loaded.get(0).unitPrice() == 10_000L,
            "PRAGMA query_only=ON in-memory connection loads target record");
      }
    } finally {
      Files.deleteIfExists(dbPath);
    }
  }

  private static void seedMarketDealHistory(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE p12_market_deal_history("
          + "deal_id INTEGER PRIMARY KEY AUTOINCREMENT, channel TEXT NOT NULL, ref_id INTEGER NOT NULL,"
          + "item_id TEXT NOT NULL, unit_price INTEGER NOT NULL, quantity INTEGER NOT NULL,"
          + "seller_id INTEGER NOT NULL, buyer_id INTEGER NOT NULL, settled_at INTEGER NOT NULL)");
      st.execute("INSERT INTO p12_market_deal_history(channel,ref_id,item_id,unit_price,quantity,"
          + "seller_id,buyer_id,settled_at) VALUES('AUCTION',11,'junk_01',1000,1,10,20,1000)");
      st.execute("INSERT INTO p12_market_deal_history(channel,ref_id,item_id,unit_price,quantity,"
          + "seller_id,buyer_id,settled_at) VALUES('AUCTION',12,'junk_01',10000,1,10,20,2000)");
    }
  }

  private static void verifyFiftyThousandLedgerBenchmark() {
    Random rng = new Random(2026116L);
    List<FlowEdge> flowEdges = buildSyntheticFlowGraph(rng);
    L116AuctionCoGraphIndex graph = L116AuctionCoGraphIndex.fromFlowEdges(flowEdges, 8);
    List<AuctionDeal> deals = new ArrayList<>(50_000);
    Set<Long> truthWashIds = new HashSet<>(2048);
    Set<Long> normalDealIds = new HashSet<>(65536);
    populateFiftyThousandDeals(rng, deals, truthWashIds, normalDealIds);

    L116AuctionMadScorer scorer = new L116AuctionMadScorer();
    scorer.score(deals, graph);
    ScoringReport report = scorer.score(deals, graph);

    int tp = 0;
    int fp = 0;
    for (ScoredAuctionAnomaly a : report.anomalies()) {
      if (truthWashIds.contains(a.dealId())) {
        tp++;
      } else if (normalDealIds.contains(a.dealId())) {
        fp++;
      }
    }
    double recall = (double) tp / (double) truthWashIds.size();
    double fpr = (double) fp / (double) normalDealIds.size();
    double elapsedMs = report.elapsedNanos() / 1_000_000.0;
    System.out.printf(
        "L116 50k benchmark: deals=%d, washTruth=%d, tp=%d (recall=%.2f%%), fp=%d (fpr=%.4f%%), elapsed=%.2f ms%n",
        report.totalDealsEvaluated(), truthWashIds.size(), tp, recall * 100.0, fp, fpr * 100.0, elapsedMs);
    check(report.totalDealsEvaluated() == 50_000, "evaluated all 50,000 deals");
    check(recall >= 0.98, "10x wash recall >= 98% (actual=" + recall + ")");
    check(fpr <= 0.01, "normal player FPR <= 1.0% (actual=" + fpr + ")");
    check(elapsedMs <= 80.0, "50k scoring + co-graph elapsed <= 80ms (actual=" + elapsedMs + "ms)");
  }

  private static List<FlowEdge> buildSyntheticFlowGraph(Random rng) {
    List<FlowEdge> edges = new ArrayList<>(4096);
    for (int g = 0; g < 10; g++) {
      long hub = 900_000L + g;
      for (int m = 0; m < 25; m++) {
        long bot = 800_000L + g * 100L + m;
        edges.add(new FlowEdge(bot, hub, 100_000L, "MAIL"));
      }
    }
    for (int r = 0; r < 20; r++) {
      long base = 850_000L + r * 10L;
      edges.add(new FlowEdge(base, base + 1, 50_000L, "TRADE"));
      edges.add(new FlowEdge(base + 1, base + 2, 50_000L, "TRADE"));
      edges.add(new FlowEdge(base + 2, base, 50_000L, "TRADE"));
    }
    for (int p = 0; p < 150; p++) {
      long s = 870_000L + p * 3L;
      long mid = s + 1;
      long b = s + 2;
      edges.add(new FlowEdge(s, mid, 20_000L, "TRADE"));
      edges.add(new FlowEdge(mid, b, 20_000L, "MAIL"));
    }
    for (int i = 0; i < 600; i++) {
      long a = 10_000L + rng.nextInt(40_000);
      long b = 10_000L + rng.nextInt(40_000);
      if (a != b) {
        edges.add(new FlowEdge(a, b, 5_000L, "MAIL"));
      }
    }
    return edges;
  }

  private static long basePriceForItem(int itemIdx) {
    if (itemIdx < 20) {
      return 1_000L;
    }
    return itemIdx < 60 ? 5_000L : 50_000L;
  }

  private static String categoryForItem(int itemIdx) {
    if (itemIdx < 20) {
      return "WHITE_EQUIP";
    }
    return itemIdx < 60 ? "JUNK_MAT" : "RARE_EQUIP";
  }

  private static String gradeForItem(int itemIdx) {
    if (itemIdx < 20) {
      return "COMMON";
    }
    return itemIdx < 60 ? "UNCOMMON" : "EPIC";
  }

  private static void populateFiftyThousandDeals(
      Random rng, List<AuctionDeal> deals, Set<Long> truthWashIds, Set<Long> normalDealIds) {
    long id = 1L;
    for (int i = 0; i < 47_000; i++) {
      int itemIdx = i % 100;
      long basePrice = basePriceForItem(itemIdx);
      long price = itemIdx < 20
          ? basePrice
          : Math.max(100L, Math.round(basePrice * (0.85 + rng.nextDouble() * 0.30)));
      long seller = 10_000L + rng.nextInt(40_000);
      long buyer = 10_000L + rng.nextInt(40_000);
      if (buyer == seller) {
        buyer++;
      }
      deals.add(deal(id, "item_" + itemIdx, categoryForItem(itemIdx), gradeForItem(itemIdx), price, seller, buyer));
      normalDealIds.add(id++);
    }
    id = appendNormalHighPriceAndColdStart(rng, id, deals, normalDealIds);
    for (int i = 0; i < 1_000; i++) {
      int itemIdx = i % 60;
      long basePrice = basePriceForItem(itemIdx);
      long price = basePrice * (10L + rng.nextInt(10));
      long[] pair = pickWashAccountPair(i);
      deals.add(deal(id, "item_" + itemIdx, categoryForItem(itemIdx), "COMMON", price, pair[0], pair[1]));
      truthWashIds.add(id++);
    }
  }

  private static long appendNormalHighPriceAndColdStart(
      Random rng, long startId, List<AuctionDeal> deals, Set<Long> normalDealIds) {
    long id = startId;
    for (int i = 0; i < 1_500; i++) {
      String itemId = "item_" + (60 + (i % 40));
      long price = 50_000L * (6L + rng.nextInt(15));
      long seller = 200_000L + i * 2L;
      deals.add(deal(id, itemId, "RARE_EQUIP", "EPIC", price, seller, seller + 1L));
      normalDealIds.add(id++);
    }
    for (int i = 0; i < 500; i++) {
      String itemId = "cold_unique_" + (i / 2);
      long seller = 300_000L + i * 2L;
      long price = 100_000L * (1 + (i % 2) * 10);
      deals.add(deal(id, itemId, "UNIQUE_RELIC", "MYTHIC", price, seller, seller + 1L));
      normalDealIds.add(id++);
    }
    return id;
  }

  private static long[] pickWashAccountPair(int i) {
    int mode = i % 4;
    if (mode == 0) {
      int g = (i / 4) % 10;
      long s = 800_000L + g * 100L + ((i / 40) % 12);
      long b = 800_000L + g * 100L + 12 + ((i / 40) % 12);
      return new long[] {s, b};
    }
    if (mode == 1) {
      int r = (i / 4) % 20;
      long base = 850_000L + r * 10L;
      return new long[] {base, base + 2};
    }
    if (mode == 2) {
      int p = (i / 4) % 150;
      long s = 870_000L + p * 3L;
      return new long[] {s, s + 2};
    }
    int k = (i / 4) % 40;
    return new long[] {890_000L + k * 2L, 890_001L + k * 2L};
  }

  public static void main(String[] args) throws Exception {
    verifyTenXJunkAuctionAndCoGraphTypes();
    verifySharedIndexContract();
    verifyMadZeroDegenerateBoundary();
    verifyColdStartSmallSampleBoundary();
    verifyNormalRareHighPriceNoFalsePositive();
    verifyReadOnlySqliteLoader();
    verifyFiftyThousandLedgerBenchmark();
    System.out.println("L116AuctionMadScorerTest PASSED (" + assertions + " assertions)");
  }
}
