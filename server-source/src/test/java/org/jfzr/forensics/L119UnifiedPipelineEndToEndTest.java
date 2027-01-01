// 【模块职责】端到端验证 L119UnifiedForensicsPipeline 与 L119SnapshotTelemetryAdapter 的全链路取证与基准指标。
// 【上游入口与下游输出】无 JUnit 独立 main 测试驱动，覆盖 SQLite 只读快照、500 账号基准与网吧高熵对抗三条主路径。
// 【线程模型与不变量】固定随机种子可复现，所有临时 SQLite 文件在临时目录隔离创建并在 finally 中彻底清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽精度/召回/网吧误报/耗时阈值或可写连接拒绝断言；运行保持 0 退出码。

package org.jfzr.forensics;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.forensics.L119ForensicsModels.AccountTelemetry;
import org.jfzr.forensics.L119ForensicsModels.ActionEvent;
import org.jfzr.forensics.L119ForensicsModels.ActionType;
import org.jfzr.forensics.L119ForensicsModels.BotClusterReport;
import org.jfzr.forensics.L119ForensicsModels.CorrelatorConfig;
import org.jfzr.forensics.L119ForensicsModels.TransferEdge;
import org.jfzr.forensics.L119SnapshotTelemetryAdapter.AccountNetworkMeta;
import org.jfzr.forensics.L119SnapshotTelemetryAdapter.AdaptedSnapshot;
import org.jfzr.forensics.L119UnifiedForensicsPipeline.UnifiedPipelineReport;

public final class L119UnifiedPipelineEndToEndTest {
  private static final long BASE_EPOCH_MS = 1_735_689_600_000L;
  private static int assertions;

  public static void main(String[] args) throws Exception {
    testAdapterActionMappingAndTransferFiltering();
    testSqliteReadOnlySnapshotEndToEnd();
    testBenchmark500Accounts();
    testCybercafeHighEntropyAdversarial();
    System.out.println("PASS L119UnifiedPipelineEndToEndTest (" + assertions + " assertions)");
  }

  private static void testAdapterActionMappingAndTransferFiltering() {
    List<L119BehaviorFingerprintExtractor.ActionEvent> rawEvents = new ArrayList<>();
    String[] codes = {
      "DUNGEON_ENTER", "DUNGEON_EXIT", "QUEST_ACCEPT", "QUEST_COMPLETE",
      "QUEST_SUBMIT", "MERCHANT_SALE", "UNKNOWN_OP"
    };
    for (int i = 0; i < codes.length; i++) {
      rawEvents.add(new L119BehaviorFingerprintExtractor.ActionEvent(BASE_EPOCH_MS + i * 1000L, codes[i]));
    }
    var acc = new L119ReadOnlySnapshotReader.AccountTelemetry(1001L, rawEvents);
    List<L119ReadOnlySnapshotReader.TransferEdge> rawEdges = List.of(
        new L119ReadOnlySnapshotReader.TransferEdge(1001L, 1002L, "GOLD", 100_000L, BASE_EPOCH_MS, "t1"),
        new L119ReadOnlySnapshotReader.TransferEdge(1001L, 1002L, "GOLD", 250_000L, BASE_EPOCH_MS + 500L, "t2"),
        new L119ReadOnlySnapshotReader.TransferEdge(1001L, 1001L, "GOLD", 50_000L, BASE_EPOCH_MS + 600L, "t3"),
        new L119ReadOnlySnapshotReader.TransferEdge(1002L, 1001L, "GOLD", 0L, BASE_EPOCH_MS + 700L, "t4"));

    var snapshot = new L119ReadOnlySnapshotReader.SnapshotData(Map.of(1001L, acc), rawEdges);
    AdaptedSnapshot adapted = L119SnapshotTelemetryAdapter.adaptSnapshot(snapshot, Map.of());

    assertTrue(adapted.accounts().size() == 1, "adapted should contain 1 account");
    assertTrue(adapted.accounts().getFirst().events().size() == 6, "6 known action codes mapped");
    assertTrue(adapted.skippedActionCount() == 1, "1 unknown action code skipped");
    assertTrue(adapted.transfers().size() == 1, "valid transfers aggregated into 1 edge");
    assertTrue(adapted.transfers().getFirst().goldAmount() == 350_000L, "sum gold = 350000");
    assertTrue(adapted.transfers().getFirst().transferCount() == 2, "transferCount = 2");
    assertTrue(adapted.skippedTransferCount() == 2, "self and zero-amount transfers skipped");
  }

  private static void testSqliteReadOnlySnapshotEndToEnd() throws Exception {
    Path workDir = Files.createTempDirectory("l119-unified-e2e-");
    try {
      Path fullDbPath = workDir.resolve("e2e_full.db");
      Map<String, AccountNetworkMeta> networkMeta = seedE2eSnapshotDb(fullDbPath);
      L119UnifiedForensicsPipeline pipeline = new L119UnifiedForensicsPipeline();

      verifySqliteFullRead(fullDbPath, networkMeta, pipeline);
      verifyWritableConnectionRejected(fullDbPath, pipeline);
      verifyMissingTableDegradedRead(workDir, pipeline);
    } finally {
      deleteTree(workDir);
    }
  }

  private static void verifySqliteFullRead(
      Path dbPath, Map<String, AccountNetworkMeta> networkMeta, L119UnifiedForensicsPipeline pipeline)
      throws Exception {
    try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
        Connection conn = roDb.open()) {
      UnifiedPipelineReport report = pipeline.analyzeSnapshot(conn, networkMeta);
      assertTrue(report.totalAccountsAnalyzed() == 40, "SQLite E2E should analyze 40 accounts");
      assertTrue(report.clusters().size() == 1, "SQLite E2E should detect exactly 1 studio cluster");

      Set<String> flagged = new HashSet<>(report.clusters().getFirst().members());
      int studioHit = countRangeHits(flagged, 1001, 20);
      int cafeHit = countRangeHits(flagged, 2001, 20);
      assertTrue(studioHit == 20, "SQLite E2E should catch all 20 studio accounts, got " + studioHit);
      assertTrue(cafeHit == 0, "SQLite E2E cybercafe false positives must be 0, got " + cafeHit);
      assertTrue(report.accountFingerprints().size() == 40, "40 guard fingerprints expected");
      System.out.printf(
          Locale.ROOT,
          "SQLITE E2E: accounts=%d, clusters=%d, studioTP=%d/20, cafeFP=%d/20, auditedPairs=%d%n",
          report.totalAccountsAnalyzed(),
          report.clusters().size(),
          studioHit,
          cafeHit,
          report.guardAudit().candidatePairsAudited());
    }
  }

  private static int countRangeHits(Set<String> flagged, int startId, int count) {
    int hits = 0;
    for (int i = 0; i < count; i++) {
      if (flagged.contains(String.valueOf(startId + i))) {
        hits++;
      }
    }
    return hits;
  }

  private static void verifyWritableConnectionRejected(
      Path dbPath, L119UnifiedForensicsPipeline pipeline) throws Exception {
    try (Database writableDb = new Database(dbPath.toString());
        Connection conn = writableDb.open()) {
      boolean rejected = false;
      try {
        pipeline.analyzeSnapshot(conn);
      } catch (IllegalStateException expected) {
        rejected = true;
      }
      assertTrue(rejected, "writable SQLite connection must be rejected with IllegalStateException");
    }
  }

  private static void verifyMissingTableDegradedRead(
      Path workDir, L119UnifiedForensicsPipeline pipeline) throws Exception {
    Path emptyDbPath = workDir.resolve("e2e_empty.db");
    try (Database initDb = new Database(emptyDbPath.toString())) {
      assertTrue(Files.exists(emptyDbPath), "empty sqlite file initialized");
    }
    try (Database roDb = Database.readOnlySnapshot(emptyDbPath, SoloBalance.VANILLA);
        Connection conn = roDb.open()) {
      UnifiedPipelineReport emptyReport = pipeline.analyzeSnapshot(conn);
      assertTrue(emptyReport.clusters().isEmpty(), "missing-table snapshot must degrade to 0 clusters");
      assertTrue(emptyReport.totalAccountsAnalyzed() == 0, "missing-table snapshot analyzes 0 accounts");
    }
  }

  private static void testBenchmark500Accounts() {
    Random rng = new Random(20261230L);
    List<AccountTelemetry> accounts = new ArrayList<>(500);
    List<TransferEdge> transfers = new ArrayList<>();
    Set<String> trueBots = new HashSet<>();
    Set<String> cybercafe = new HashSet<>();

    addBotStudio(accounts, transfers, trueBots, rng, "studioA", 20, "10.10.1.0/24", "dev_A", BASE_EPOCH_MS + 10_000L, 45_000L, 35, "stage_ruins_01");
    addBotStudio(accounts, transfers, trueBots, rng, "studioB", 20, "10.20.2.0/24", "dev_B", BASE_EPOCH_MS + 27_300L, 52_000L, 48, "stage_crypt_04");
    addBotStudio(accounts, transfers, trueBots, rng, "studioC", 20, "10.30.3.0/24", "dev_C", BASE_EPOCH_MS + 41_900L, 60_000L, 55, "stage_mine_07");
    addCybercafeFriends(accounts, transfers, cybercafe, rng, 20);
    addCasualSoloPlayers(accounts, rng, 420);
    assertTrue(accounts.size() == 500, "benchmark must contain 500 accounts");

    accounts = injectGlobalBroadcastLogin(accounts, rng, 120);
    L119UnifiedForensicsPipeline pipeline = new L119UnifiedForensicsPipeline();

    UnifiedPipelineReport warmup = pipeline.analyzeTelemetry(accounts, transfers);
    long startNs = System.nanoTime();
    UnifiedPipelineReport run1 = pipeline.analyzeTelemetry(accounts, transfers);
    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    UnifiedPipelineReport run2 = pipeline.analyzeTelemetry(accounts, transfers);

    assertTrue(run1.equals(warmup), "warmup and run1 reports must be equal");
    assertTrue(run1.equals(run2), "deterministic re-run must produce equal UnifiedPipelineReport");
    assertTrue(elapsedMs <= 300L, "500-account unified pipeline took " + elapsedMs + "ms (> 300ms)");

    verifyBenchmarkMetrics(run1, trueBots, cybercafe, elapsedMs);
  }

  private static void verifyBenchmarkMetrics(
      UnifiedPipelineReport report, Set<String> trueBots, Set<String> cybercafe, long elapsedMs) {
    Set<String> flagged = new HashSet<>();
    for (BotClusterReport cluster : report.clusters()) {
      flagged.addAll(cluster.members());
    }
    int tp = 0;
    int fp = 0;
    int cafeFp = 0;
    for (String id : flagged) {
      if (trueBots.contains(id)) {
        tp++;
      } else {
        fp++;
        if (cybercafe.contains(id)) {
          cafeFp++;
        }
      }
    }
    double precision = flagged.isEmpty() ? 0.0 : (double) tp / flagged.size();
    double recall = (double) tp / trueBots.size();
    double cybercafeFpr = (double) cafeFp / cybercafe.size();

    System.out.printf(
        Locale.ROOT,
        "UNIFIED BENCHMARK 500 accounts: clusters=%d, elapsedMs=%d, TP=%d, FP=%d, precision=%.4f, recall=%.4f, cybercafeFPR=%.4f, auditedPairs=%d%n",
        report.clusters().size(), elapsedMs, tp, fp, precision, recall, cybercafeFpr,
        report.guardAudit().candidatePairsAudited());

    assertTrue(report.clusters().size() == 3, "expected 3 studio clusters, got " + report.clusters().size());
    assertTrue(precision >= 0.98, "precision below 98%: " + precision);
    assertTrue(recall >= 0.96, "recall below 96%: " + recall);
    assertTrue(cybercafeFpr <= 0.005, "cybercafeFPR above 0.5%: " + cybercafeFpr);
  }

  private static void testCybercafeHighEntropyAdversarial() {
    Random rng = new Random(998877L);
    List<AccountTelemetry> cafeAccounts = new ArrayList<>(20);
    List<TransferEdge> transfers = new ArrayList<>();
    Map<String, AccountNetworkMeta> meta = new HashMap<>();

    for (int i = 0; i < 20; i++) {
      String id = String.format(Locale.ROOT, "adv_cafe_%02d", i);
      List<ActionEvent> events = generateHighEntropyCafeEvents(rng, BASE_EPOCH_MS + rng.nextInt(15_000), 220);
      for (int burst = 0; burst < 10; burst++) {
        long burstTs = BASE_EPOCH_MS + 5_000_000L + burst * 120_000L + rng.nextInt(40);
        events.add(new ActionEvent(burstTs, ActionType.ENTER_STAGE, "boss_crimson"));
      }
      cafeAccounts.add(
          new AccountTelemetry(id, "203.0.113.0/24", "cafe_shared_pc", events, generateHourlyPattern(rng, 4, 19)));
      meta.put(id, new AccountNetworkMeta("203.0.113.0/24", "203.0.113.42", "cafe_shared_pc"));
      if (i >= 1 && i <= 5) {
        transfers.add(new TransferEdge(id, "adv_cafe_00", 200_000L, 1));
      }
    }

    UnifiedPipelineReport defaultReport =
        new L119UnifiedForensicsPipeline().analyzeTelemetry(cafeAccounts, transfers, meta);
    assertTrue(defaultReport.clusters().isEmpty(), "default pipeline must yield 0 clusters for cybercafe adversarial cohort");

    CorrelatorConfig relaxedUpstream = new CorrelatorConfig(40L, 80L, 64, 5, 0.05, 0.02, 0.0, 3, 10, 20);
    UnifiedPipelineReport guardReport =
        new L119UnifiedForensicsPipeline(relaxedUpstream, L119CybercafeGuardPolicy.defaults())
            .analyzeTelemetry(cafeAccounts, transfers, meta);

    assertTrue(guardReport.clusters().isEmpty(), "guard second-stage must block all high-entropy cybercafe clusters");
    assertTrue(guardReport.guardAudit().pairsBlockedByEntropyGate() > 0, "expected pairsBlockedByEntropyGate > 0");
    assertTrue(guardReport.guardAudit().clustersFilteredByGuard() > 0, "expected clustersFilteredByGuard > 0");
    System.out.printf(
        Locale.ROOT,
        "CYBERCAFE ADVERSARIAL: defaultClusters=%d, guardClusters=%d, entropyBlockedPairs=%d, filteredClusters=%d%n",
        defaultReport.clusters().size(), guardReport.clusters().size(),
        guardReport.guardAudit().pairsBlockedByEntropyGate(), guardReport.guardAudit().clustersFilteredByGuard());
  }

  private static Map<String, AccountNetworkMeta> seedE2eSnapshotDb(Path dbPath) throws Exception {
    Random rng = new Random(119119L);
    Map<String, AccountNetworkMeta> networkMeta = new HashMap<>();
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open()) {
      conn.setAutoCommit(false);
      createSnapshotSchema(conn);
      seedStudioRows(conn, rng, networkMeta);
      seedCybercafeRows(conn, rng, networkMeta);
      conn.commit();
    }
    return networkMeta;
  }

  private static void createSnapshotSchema(Connection conn) throws Exception {
    try (Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL)");
      stmt.execute("CREATE TABLE character_dungeon_entry(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, stage_id TEXT NOT NULL, entered_at TEXT NOT NULL)");
      stmt.execute("CREATE TABLE character_quest_history(character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, accepted_at TEXT, completed_at TEXT, submitted_at TEXT)");
      stmt.execute("CREATE TABLE track2_merchant_sale(id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, vendor TEXT NOT NULL, created_at TEXT)");
      stmt.execute("CREATE TABLE trade_sessions(trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL, status TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      stmt.execute("CREATE TABLE trade_escrow_currency(trade_id TEXT NOT NULL, owner_id INTEGER NOT NULL, asset TEXT NOT NULL, amount INTEGER NOT NULL, state TEXT NOT NULL)");
    }
  }

  private static void seedStudioRows(
      Connection conn, Random rng, Map<String, AccountNetworkMeta> networkMeta) throws Exception {
    try (PreparedStatement psChar = conn.prepareStatement("INSERT INTO game_character VALUES(?, ?, ?)");
        PreparedStatement psDung = conn.prepareStatement("INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) VALUES(?, ?, ?)");
        PreparedStatement psQuest = conn.prepareStatement("INSERT INTO character_quest_history VALUES(?, ?, ?, ?, ?)");
        PreparedStatement psSale = conn.prepareStatement("INSERT INTO track2_merchant_sale(owner, vendor, created_at) VALUES(?, ?, ?)");
        PreparedStatement psTrade = conn.prepareStatement("INSERT INTO trade_sessions VALUES(?, ?, ?, 'COMMITTED', ?)");
        PreparedStatement psEscrow = conn.prepareStatement("INSERT INTO trade_escrow_currency VALUES(?, ?, 'GOLD', ?, 'SETTLED')")) {
      for (int i = 0; i < 20; i++) {
        long id = 1001L + i;
        batchCharacter(psChar, id, "StudioBot_" + i);
        networkMeta.put(String.valueOf(id), new AccountNetworkMeta("10.10.1.0/24", "10.10.1.10", "vm_studio_1"));
        addStudioCycles(psDung, psQuest, psSale, id, rng);
        if (i > 0) {
          batchStudioTrade(psTrade, psEscrow, "tr_studio_" + i, id, 1001L, BASE_EPOCH_MS + 10_000_000L + i * 1_000L);
        }
      }
      psChar.executeBatch();
      psDung.executeBatch();
      psQuest.executeBatch();
      psSale.executeBatch();
      psTrade.executeBatch();
      psEscrow.executeBatch();
    }
  }

  private static void batchCharacter(PreparedStatement psChar, long id, String name) throws Exception {
    psChar.setLong(1, id);
    psChar.setLong(2, id);
    psChar.setString(3, name);
    psChar.addBatch();
  }

  private static void batchStudioTrade(
      PreparedStatement psTrade, PreparedStatement psEscrow, String tradeId, long fromId, long toId, long ts)
      throws Exception {
    psTrade.setString(1, tradeId);
    psTrade.setLong(2, fromId);
    psTrade.setLong(3, toId);
    psTrade.setLong(4, ts);
    psTrade.addBatch();
    psEscrow.setString(1, tradeId);
    psEscrow.setLong(2, fromId);
    psEscrow.setLong(3, 500_000L);
    psEscrow.addBatch();
  }

  private static void addStudioCycles(
      PreparedStatement psDung, PreparedStatement psQuest, PreparedStatement psSale, long charId, Random rng)
      throws Exception {
    for (int hour = 0; hour < 20; hour++) {
      long t0 = BASE_EPOCH_MS + hour * 3_600_000L + rng.nextInt(30);
      psDung.setLong(1, charId);
      psDung.setString(2, "Stg_Ruins");
      psDung.setString(3, String.valueOf(t0));
      psDung.addBatch();

      psQuest.setLong(1, charId);
      psQuest.setString(2, "Q_Farm");
      psQuest.setString(3, String.valueOf(t0 + 10_000L + rng.nextInt(25)));
      psQuest.setString(4, String.valueOf(t0 + 20_000L + rng.nextInt(25)));
      psQuest.setString(5, String.valueOf(t0 + 25_000L + rng.nextInt(25)));
      psQuest.addBatch();

      psSale.setLong(1, charId);
      psSale.setString(2, "NpcShop");
      psSale.setString(3, String.valueOf(t0 + 30_000L + rng.nextInt(25)));
      psSale.addBatch();
    }
  }

  private static void seedCybercafeRows(
      Connection conn, Random rng, Map<String, AccountNetworkMeta> networkMeta) throws Exception {
    try (PreparedStatement psChar = conn.prepareStatement("INSERT INTO game_character VALUES(?, ?, ?)");
        PreparedStatement psDung = conn.prepareStatement("INSERT INTO character_dungeon_entry(character_id, stage_id, entered_at) VALUES(?, ?, ?)");
        PreparedStatement psSale = conn.prepareStatement("INSERT INTO track2_merchant_sale(owner, vendor, created_at) VALUES(?, ?, ?)")) {
      for (int i = 0; i < 20; i++) {
        long id = 2001L + i;
        batchCharacter(psChar, id, "CafeFriend_" + i);
        networkMeta.put(String.valueOf(id), new AccountNetworkMeta("203.0.113.0/24", "203.0.113.42", "cafe_pc_" + (i % 5)));
        long ts = BASE_EPOCH_MS + 18 * 3_600_000L + rng.nextInt(60_000);
        for (int e = 0; e < 120; e++) {
          ts += 150L + rng.nextInt(3_200) + (long) (rng.nextDouble() * 800.0);
          PreparedStatement target = e % 2 == 0 ? psDung : psSale;
          target.setLong(1, id);
          target.setString(2, e % 2 == 0 ? "Stg_Party_" + rng.nextInt(8) : "NpcTown");
          target.setString(3, String.valueOf(ts));
          target.addBatch();
        }
      }
      psChar.executeBatch();
      psDung.executeBatch();
      psSale.executeBatch();
    }
  }

  private static void addBotStudio(
      List<AccountTelemetry> accounts, List<TransferEdge> transfers, Set<String> trueBots, Random rng,
      String prefix, int size, String subnet, String devicePrefix,
      long startMs, long cycleMs, int maxJitterMs, String stageName) {
    String muleId = String.format(Locale.ROOT, "%s_%02d", prefix, 0);
    double[] studioHourly = new double[24];
    for (int h = 0; h < 20; h++) {
      studioHourly[h] = 8.0 + (h % 3);
    }
    for (int i = 0; i < size; i++) {
      String id = String.format(Locale.ROOT, "%s_%02d", prefix, i);
      trueBots.add(id);
      List<ActionEvent> events = new ArrayList<>(120);
      for (int c = 0; c < 30; c++) {
        long t0 = startMs + c * cycleMs + rng.nextInt(maxJitterMs);
        events.add(new ActionEvent(t0, ActionType.ENTER_STAGE, stageName));
        events.add(new ActionEvent(t0 + 12_000L + rng.nextInt(maxJitterMs), ActionType.COMPLETE_QUEST, stageName + "_q"));
        events.add(new ActionEvent(t0 + 24_000L + rng.nextInt(maxJitterMs), ActionType.EXIT_STAGE, stageName));
        events.add(new ActionEvent(t0 + 30_000L + rng.nextInt(maxJitterMs), ActionType.SELL_VENDOR, "npc_shop"));
      }
      double[] hourly = studioHourly.clone();
      hourly[rng.nextInt(20)] += 0.5;
      String device = i < size / 2 ? devicePrefix + "_1" : devicePrefix + "_2";
      accounts.add(new AccountTelemetry(id, subnet, device, events, hourly));
      if (i > 0) {
        transfers.add(new TransferEdge(id, muleId, 500_000L, 4));
      }
    }
  }

  private static void addCybercafeFriends(
      List<AccountTelemetry> accounts, List<TransferEdge> transfers, Set<String> cybercafe, Random rng, int count) {
    for (int i = 0; i < count; i++) {
      String id = String.format(Locale.ROOT, "cafe_%02d", i);
      cybercafe.add(id);
      List<ActionEvent> events = generateHighEntropyCafeEvents(rng, BASE_EPOCH_MS + rng.nextInt(600_000), 90);
      for (int p = 0; p < 5; p++) {
        long partyTs = BASE_EPOCH_MS + 1_200_000L + p * 310_000L + 120L + rng.nextInt(780);
        events.add(new ActionEvent(partyTs, ActionType.ENTER_STAGE, "stage_party_" + (p % 3)));
      }
      accounts.add(new AccountTelemetry(id, "203.0.113.0/24", "cafe_pc_" + (i % 10), events, generateHourlyPattern(rng, 4 + rng.nextInt(3), 18)));
      if (i > 0 && i % 4 == 0) {
        transfers.add(new TransferEdge(id, String.format(Locale.ROOT, "cafe_%02d", i - 1), 15_000L, 1));
      }
    }
  }

  private static void addCasualSoloPlayers(List<AccountTelemetry> accounts, Random rng, int count) {
    for (int i = 0; i < count; i++) {
      String id = String.format(Locale.ROOT, "solo_%03d", i);
      List<ActionEvent> events = generateHumanEvents(rng, BASE_EPOCH_MS + rng.nextInt(3_600_000), 40 + rng.nextInt(60));
      accounts.add(new AccountTelemetry(id, "198.51." + (i / 10) + ".0/24", "dev_solo_" + i, events, generateHourlyPattern(rng, 2 + rng.nextInt(5), rng.nextInt(24))));
    }
  }

  private static List<ActionEvent> generateHighEntropyCafeEvents(Random rng, long startMs, int count) {
    ActionType[] types = {ActionType.ENTER_STAGE, ActionType.EXIT_STAGE, ActionType.ACCEPT_QUEST, ActionType.COMPLETE_QUEST, ActionType.SELL_VENDOR};
    List<ActionEvent> events = new ArrayList<>(count);
    long ts = startMs;
    for (int i = 0; i < count; i++) {
      ts += 150L + rng.nextInt(3_200) + (long) (rng.nextDouble() * 800.0);
      events.add(new ActionEvent(ts, types[rng.nextInt(types.length)], "cafe_target_" + rng.nextInt(20)));
    }
    return events;
  }

  private static List<ActionEvent> generateHumanEvents(Random rng, long startMs, int count) {
    ActionType[] types = {ActionType.ENTER_STAGE, ActionType.EXIT_STAGE, ActionType.ACCEPT_QUEST, ActionType.COMPLETE_QUEST, ActionType.SELL_VENDOR, ActionType.TRADE};
    List<ActionEvent> events = new ArrayList<>(count);
    long ts = startMs;
    for (int i = 0; i < count; i++) {
      ts += (long) Math.exp(Math.log(150.0) + rng.nextDouble() * (Math.log(180_000.0) - Math.log(150.0)));
      events.add(new ActionEvent(ts, types[rng.nextInt(types.length)], "target_" + rng.nextInt(25)));
    }
    return events;
  }

  private static double[] generateHourlyPattern(Random rng, int activeHours, int startHour) {
    double[] hourly = new double[24];
    for (int k = 0; k < activeHours; k++) {
      hourly[(startHour + k) % 24] = 1.0 + rng.nextDouble() * 5.0;
    }
    return hourly;
  }

  private static List<AccountTelemetry> injectGlobalBroadcastLogin(
      List<AccountTelemetry> accounts, Random rng, int affectedCount) {
    List<AccountTelemetry> updated = new ArrayList<>(accounts.size());
    long broadcastTs = BASE_EPOCH_MS + 9_000_000L;
    for (int i = 0; i < accounts.size(); i++) {
      AccountTelemetry acc = accounts.get(i);
      if (i < affectedCount) {
        List<ActionEvent> events = new ArrayList<>(acc.events());
        events.add(new ActionEvent(broadcastTs + rng.nextInt(20), ActionType.LOGIN, "global_gate"));
        updated.add(new AccountTelemetry(acc.accountId(), acc.subnetCidr(), acc.deviceHash(), events, acc.hourlyActivity24()));
      } else {
        updated.add(acc);
      }
    }
    return updated;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (IOException failure) {
          throw new UncheckedIOException("Failed to clean temporary test path: " + path, failure);
        }
      });
    }
  }
}
