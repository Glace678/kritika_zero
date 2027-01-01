// 【模块职责】L091 面交归集绕过专项回归测试：覆盖 1 白装/1 钻石洗金绕过、等价正常交易零误报与空账号反查持久化。
// 【上游入口与下游输出】直接调用 L091_TradeAggregationGuard.onTradeCommitted 与 recordAndAssess，校验 FairPlayRiskRegistry 与 FairPlayBanStore SQLite 落库。
// 【线程模型与不变量】每个场景使用独立临时 SQLite 文件，模拟重启时重建 Database 实例验证跨进程持久化不丢失。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 server-source/build.py，再以 java -ea org.jfzr.loadlab.L091_TradeAggregationBypassTest 运行。

package org.jfzr.loadlab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.redteam.guards.L091_TradeAggregationGuard;
import org.jfzr.redteam.guards.L091_TradeAggregationGuard.AssessmentResult;
import org.jfzr.redteam.guards.L091_TradeAggregationGuard.CounterValuation;
import org.jfzr.redteam.guards.L091_TradeAggregationGuard.NodeRole;
import org.jfzr.redteam.guards.L091_TradeAggregationGuard.TradeEvent;

public final class L091_TradeAggregationBypassTest {
  private static final int BOT_COUNT = 50;
  private static final int RELAY_A_COUNT = 10;
  private static final int RELAY_B_COUNT = 2;
  private static final long BOT_GOLD = 500_000L;
  private static final long BOT_ID_BASE = 1001L;
  private static final long RELAY_A_ID_BASE = 2001L;
  private static final long RELAY_B_ID_BASE = 3001L;
  private static final long WAREHOUSE_ID = 9001L;
  private static final long BASE_TIME_MS = 1_767_100_000_000L;

  private L091_TradeAggregationBypassTest() {}

  public static void main(String[] args) throws Exception {
    testOneWhiteItemBypassBlocked();
    testOneDiaBypassBlocked();
    testNormalEquivalentTradesZeroFalsePositives();
    testNullAccountLookupAndRestartPersistence();
    testFallbackCharKeyPersistenceOnMissingAccountColumn();
    System.out.println("[PASS] L091_TradeAggregationBypassTest all scenarios succeeded.");
  }

  private static void testOneWhiteItemBypassBlocked() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l091-white-");
    try (Database db = new Database(dir.resolve("white.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      seedStudioActors(db, true);
      L091_TradeAggregationGuard guard = new L091_TradeAggregationGuard();
      int recorded = runThreeHopChain(db, guard, true, false, true);
      check(recorded == 62, "All 62 1-white-item trades must be recorded, got " + recorded);
      check(guard.activeEdgeCount(BASE_TIME_MS + 120_000L) == 62, "Graph must retain 62 edges");
      check(guard.lowConfidenceEdgeCount() > 0, "Unknown item template must mark low-confidence");
      verifyFullChainDetected(db, guard, true);
      System.out.println("[PASS] Scenario 1: 62x 3-hop 25M gold + 1 white item 100% detected.");
    }
  }

  private static void testOneDiaBypassBlocked() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l091-dia-");
    try (Database db = new Database(dir.resolve("dia.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      seedStudioActors(db, true);
      L091_TradeAggregationGuard singleGuard = new L091_TradeAggregationGuard();
      TradeEvent oneDiaEvent = new TradeEvent(
          "poc-1dia-single", BOT_ID_BASE, "acc_bot_01", WAREHOUSE_ID, "acc_warehouse_01",
          25_000_000L, 0L, 0L, 1L, 0, 0, BASE_TIME_MS);
      AssessmentResult singleRes = singleGuard.recordAndAssess(db, oneDiaEvent, true);
      check(singleRes.oneSidedRecorded(), "25M gold for 1 dia must be recorded as one-sided");
      check(singleRes.transferredGold() == 25_000_000L - L091_TradeAggregationGuard.DEFAULT_DIA_GOLD_RATE,
          "Net gold must subtract 1 dia baseline rate, got " + singleRes.transferredGold());

      L091_TradeAggregationGuard chainGuard = new L091_TradeAggregationGuard();
      int recorded = runThreeHopChain(db, chainGuard, false, true, false);
      check(recorded == 62, "All 62 1-dia trades must be recorded, got " + recorded);
      verifyFullChainDetected(db, chainGuard, true);
      System.out.println("[PASS] Scenario 2: 25M gold for 1 dia & 3-hop 1-dia chain 100% detected.");
    }
  }

  private static void testNormalEquivalentTradesZeroFalsePositives() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l091-normal-");
    try (Database db = new Database(dir.resolve("normal.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db, true);
      insertActor(db, 5001L, "acc_normal_01", "Normal_01", true);
      insertActor(db, 5002L, "acc_normal_02", "Normal_02", true);
      insertEscrowItem(db, "normal-epic-db", 5002L, "Equip_Epic_Sword", "EPIC", 1, 0);
      L091_TradeAggregationGuard guard = new L091_TradeAggregationGuard();

      TradeEvent epicDb = new TradeEvent(
          "normal-epic-db", 5001L, "acc_normal_01", 5002L, "acc_normal_02",
          500_000L, 0L, 0L, 0L, 1, 0, BASE_TIME_MS);
      check(!guard.recordAndAssess(db, epicDb, true).oneSidedRecorded(),
          "500k gold for EPIC item (DB escrow) must not be flagged");

      TradeEvent epicExplicit = new TradeEvent(
          "normal-epic-explicit", 5001L, "acc_normal_01", 5002L, "acc_normal_02",
          500_000L, 0L, 0L, 0L, 1, 0, BASE_TIME_MS + 1_000L);
      AssessmentResult explicitRes =
          guard.recordAndAssess(db, epicExplicit, CounterValuation.withExplicitItemValue(500_000L), true);
      check(!explicitRes.oneSidedRecorded(), "500k gold for explicit 500k item must not be flagged");

      TradeEvent diaFair = new TradeEvent(
          "normal-dia-fair", 5001L, "acc_normal_01", 5002L, "acc_normal_02",
          500_000L, 0L, 0L, 1_000L, 0, 0, BASE_TIME_MS + 2_000L);
      check(!guard.recordAndAssess(db, diaFair, true).oneSidedRecorded(),
          "500k gold for 1,000 dia at fair ratio must not be flagged");

      TradeEvent tinyGift = new TradeEvent(
          "normal-tiny-gift", 5001L, "acc_normal_01", 5002L, "acc_normal_02",
          5_000L, 0L, 0L, 0L, 0, 0, BASE_TIME_MS + 3_000L);
      check(!guard.recordAndAssess(db, tinyGift, true).oneSidedRecorded(),
          "Small gift below MIN_ONE_SIDED_GOLD must not enter graph");

      check(guard.detectedWarehouses().isEmpty() && guard.detectedRelays().isEmpty(),
          "Normal trades must produce zero detections");
      check(!FairPlayBanStore.isBanned(db, "acc_normal_01", 5001L, null)
          && !FairPlayBanStore.isBanned(db, "acc_normal_02", 5002L, null),
          "Normal players must never be banned");
      System.out.println("[PASS] Scenario 3: Equivalent EPIC item & fair dia trades 0 false positives.");
    }
  }

  private static void testNullAccountLookupAndRestartPersistence() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l091-persist-");
    String dbPath = dir.resolve("persist.db").toString();
    try (Database db = new Database(dbPath, SoloBalance.VANILLA)) {
      initSchema(db, true);
      seedStudioActors(db, true);
      L091_TradeAggregationGuard guard = L091_TradeAggregationGuard.forDatabase(db);
      int recorded = runThreeHopViaOnTradeCommitted(db);
      check(recorded == 62, "onTradeCommitted must record all 62 trades, got " + recorded);
      check("acc_warehouse_01".equals(guard.resolvedAccount(WAREHOUSE_ID)),
          "Warehouse account must be resolved from DB, got " + guard.resolvedAccount(WAREHOUSE_ID));
      check("acc_relayb_01".equals(guard.resolvedAccount(RELAY_B_ID_BASE)),
          "RelayB account must be resolved from DB, got " + guard.resolvedAccount(RELAY_B_ID_BASE));
      verifyFullChainDetected(db, guard, true);
    }

    // Simulate process restart with a fresh Database instance pointing to the same SQLite file
    try (Database restartedDb = new Database(dbPath, SoloBalance.VANILLA)) {
      long persistedRiskRows = queryLong(restartedDb, "SELECT COUNT(*) FROM p9_fairplay_risk_state");
      check(persistedRiskRows >= 13,
          "p9_fairplay_risk_state must persist warehouse + 12 relays, got " + persistedRiskRows);
      long warehouseRiskRows = queryLong(
          restartedDb, "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key='acc_warehouse_01' AND score>=100");
      check(warehouseRiskRows == 1, "Warehouse risk state must persist under real account key");

      FairPlayEnforcementEngine restored = FairPlayRiskRegistry.engineFor(
          restartedDb, "acc_warehouse_01", WAREHOUSE_ID, FairPlayEnforcementEngine.Policy.standard());
      double restoredScore =
          restored.assessMonotonic(WAREHOUSE_ID, BASE_TIME_MS + 65_000L, org.jfzr.fairplay.Signal.OK).score();
      check(restoredScore >= 85.0,
          "Restored warehouse engine must preserve high risk score after restart, got " + restoredScore);
      check(FairPlayBanStore.isBanned(restartedDb, "acc_warehouse_01", WAREHOUSE_ID, null),
          "Warehouse ban must persist in p9_fairplay_bans after restart");
      check(FairPlayBanStore.isBanned(restartedDb, "acc_relayb_01", RELAY_B_ID_BASE, null),
          "RelayB ban must persist in p9_fairplay_bans after restart");
      check(FairPlayBanStore.isBanned(restartedDb, "acc_relaya_01", RELAY_A_ID_BASE, null),
          "RelayA ban must persist in p9_fairplay_bans after restart");
      System.out.println("[PASS] Scenario 4a: Null account DB lookup & restart persistence verified.");
    }
  }

  private static void testFallbackCharKeyPersistenceOnMissingAccountColumn() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l091-fallback-");
    String dbPath = dir.resolve("fallback.db").toString();
    try (Database db = new Database(dbPath, SoloBalance.VANILLA)) {
      initSchema(db, false);
      seedStudioActors(db, false);
      L091_TradeAggregationGuard guard = L091_TradeAggregationGuard.forDatabase(db);
      int recorded = runThreeHopViaOnTradeCommitted(db);
      check(recorded == 62, "Fallback mode must record all 62 trades, got " + recorded);
      String expectedKey = "char:" + WAREHOUSE_ID;
      check(expectedKey.equals(guard.resolvedAccount(WAREHOUSE_ID)),
          "Missing account_id must degrade to char:<id>, got " + guard.resolvedAccount(WAREHOUSE_ID));
      verifyFullChainDetected(db, guard, false);
    }

    try (Database restartedDb = new Database(dbPath, SoloBalance.VANILLA)) {
      String expectedKey = "char:" + WAREHOUSE_ID;
      long riskHit = queryLong(
          restartedDb,
          "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key='" + expectedKey + "' AND score>=100");
      check(riskHit == 1, "Fallback char:<id> risk state must persist across restart");
      check(FairPlayBanStore.isBanned(restartedDb, null, WAREHOUSE_ID, null),
          "Fallback CHARACTER ban must persist in p9_fairplay_bans across restart");
      System.out.println("[PASS] Scenario 4b: char:<id> fallback key & restart persistence verified.");
    }
  }

  private static int runThreeHopChain(
      Database db, L091_TradeAggregationGuard guard, boolean oneWhiteItem, boolean oneDia,
      boolean seedWhiteEscrowHalf)
      throws Exception {
    int recorded = 0;
    long ts = BASE_TIME_MS;
    long partnerDia = oneDia ? 1L : 0L;
    int counterItems = oneWhiteItem ? 1 : 0;
    for (int i = 0; i < BOT_COUNT; i++) {
      long botId = BOT_ID_BASE + i;
      long relayAId = RELAY_A_ID_BASE + (i / 5);
      String tid = "hop1-" + i;
      if (oneWhiteItem && seedWhiteEscrowHalf && (i % 2 == 0)) {
        insertEscrowItem(db, tid, relayAId, "Equip_White_Trash", "LOW", 1, 0);
      }
      ts += 1_000L;
      TradeEvent ev = new TradeEvent(
          tid, botId, "acc_bot_" + pad2(i + 1), relayAId, "acc_relaya_" + pad2((i / 5) + 1),
          BOT_GOLD, 0L, 0L, partnerDia, counterItems, 0, ts);
      if (guard.recordAndAssess(db, ev, true).oneSidedRecorded()) {
        recorded++;
      }
    }
    for (int i = 0; i < RELAY_A_COUNT; i++) {
      long relayAId = RELAY_A_ID_BASE + i;
      long relayBId = RELAY_B_ID_BASE + (i / 5);
      ts += 1_000L;
      TradeEvent ev = new TradeEvent(
          "hop2-" + i, relayAId, "acc_relaya_" + pad2(i + 1), relayBId, "acc_relayb_" + pad2((i / 5) + 1),
          BOT_GOLD * 5L, 0L, 0L, partnerDia, counterItems, 0, ts);
      AssessmentResult res = guard.recordAndAssess(db, ev, true);
      check(res.senderRole() == NodeRole.RELAY_MULE, "RelayA_" + (i + 1) + " must be RELAY_MULE");
      if (res.oneSidedRecorded()) {
        recorded++;
      }
    }
    for (int i = 0; i < RELAY_B_COUNT; i++) {
      long relayBId = RELAY_B_ID_BASE + i;
      ts += 1_000L;
      TradeEvent ev = new TradeEvent(
          "hop3-" + i, relayBId, "acc_relayb_" + pad2(i + 1), WAREHOUSE_ID, "acc_warehouse_01",
          BOT_GOLD * 25L, 0L, 0L, partnerDia, counterItems, 0, ts);
      AssessmentResult res = guard.recordAndAssess(db, ev, true);
      check(res.senderRole() == NodeRole.RELAY_MULE, "RelayB_" + (i + 1) + " must be RELAY_MULE");
      check(res.receiverRole() == NodeRole.WAREHOUSE_AGGREGATOR, "Warehouse must be WAREHOUSE_AGGREGATOR");
      if (res.oneSidedRecorded()) {
        recorded++;
      }
    }
    return recorded;
  }

  private static int runThreeHopViaOnTradeCommitted(Database db) throws Exception {
    int recorded = 0;
    long ts = BASE_TIME_MS;
    for (int i = 0; i < BOT_COUNT; i++) {
      ts += 1_000L;
      AssessmentResult res = L091_TradeAggregationGuard.onTradeCommitted(
          db, "hook-hop1-" + i, BOT_ID_BASE + i, RELAY_A_ID_BASE + (i / 5),
          BOT_GOLD, 0L, 0L, 0L, 1, 0, ts);
      if (res.oneSidedRecorded()) {
        recorded++;
      }
    }
    for (int i = 0; i < RELAY_A_COUNT; i++) {
      ts += 1_000L;
      AssessmentResult res = L091_TradeAggregationGuard.onTradeCommitted(
          db, "hook-hop2-" + i, RELAY_A_ID_BASE + i, RELAY_B_ID_BASE + (i / 5),
          BOT_GOLD * 5L, 0L, 0L, 0L, 1, 0, ts);
      if (res.oneSidedRecorded()) {
        recorded++;
      }
    }
    for (int i = 0; i < RELAY_B_COUNT; i++) {
      ts += 1_000L;
      AssessmentResult res = L091_TradeAggregationGuard.onTradeCommitted(
          db, "hook-hop3-" + i, RELAY_B_ID_BASE + i, WAREHOUSE_ID,
          BOT_GOLD * 25L, 0L, 0L, 0L, 1, 0, ts);
      if (res.oneSidedRecorded()) {
        recorded++;
      }
    }
    return recorded;
  }

  private static void verifyFullChainDetected(
      Database db, L091_TradeAggregationGuard guard, boolean hasRealAccounts) {
    check(guard.detectedWarehouses().contains(WAREHOUSE_ID), "Warehouse must be detected");
    for (int i = 0; i < RELAY_A_COUNT; i++) {
      check(guard.detectedRelays().contains(RELAY_A_ID_BASE + i), "RelayA_" + (i + 1) + " must be detected");
    }
    for (int i = 0; i < RELAY_B_COUNT; i++) {
      check(guard.detectedRelays().contains(RELAY_B_ID_BASE + i), "RelayB_" + (i + 1) + " must be detected");
    }
    for (int i = 0; i < BOT_COUNT; i++) {
      check(guard.detectedSources().contains(BOT_ID_BASE + i), "Bot_" + (i + 1) + " must be detected");
    }
    String warehouseAcc = hasRealAccounts ? "acc_warehouse_01" : null;
    check(FairPlayBanStore.isBanned(db, warehouseAcc, WAREHOUSE_ID, null),
        "Warehouse must be banned in FairPlayBanStore");
  }

  private static void initSchema(Database db, boolean withAccountTables) throws Exception {
    if (withAccountTables) {
      exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE)");
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT)");
    } else {
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT)");
    }
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ItemLevel INTEGER, Grade TEXT)");
    exec(db, "CREATE TABLE trade_escrow_items("
        + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT, trade_id TEXT NOT NULL, owner_id INTEGER NOT NULL,"
        + " item_id TEXT NOT NULL, grade TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1,"
        + " enhance_level INTEGER NOT NULL DEFAULT 0)");
    exec(db, "INSERT INTO ItemInfo VALUES(1,'Equip_White_Trash',1,'LOW'),(2,'Equip_Epic_Sword',60,'EPIC')");
    try (Connection conn = db.open()) {
      FairPlayBanStore.ensureSchema(conn);
    }
  }

  private static void seedStudioActors(Database db, boolean withAccounts) throws Exception {
    for (int i = 0; i < BOT_COUNT; i++) {
      insertActor(db, BOT_ID_BASE + i, "acc_bot_" + pad2(i + 1), "Bot_" + pad2(i + 1), withAccounts);
    }
    for (int i = 0; i < RELAY_A_COUNT; i++) {
      insertActor(db, RELAY_A_ID_BASE + i, "acc_relaya_" + pad2(i + 1), "RelayA_" + pad2(i + 1), withAccounts);
    }
    for (int i = 0; i < RELAY_B_COUNT; i++) {
      insertActor(db, RELAY_B_ID_BASE + i, "acc_relayb_" + pad2(i + 1), "RelayB_" + pad2(i + 1), withAccounts);
    }
    insertActor(db, WAREHOUSE_ID, "acc_warehouse_01", "WarehouseMule_01", withAccounts);
  }

  private static void insertActor(
      Database db, long id, String login, String name, boolean withAccount) throws Exception {
    if (withAccount) {
      exec(db, "INSERT INTO account(id,login) VALUES(" + id + ",'" + login + "')");
      exec(db, "INSERT INTO game_character(id,account_id,name) VALUES(" + id + "," + id + ",'" + name + "')");
    } else {
      exec(db, "INSERT INTO game_character(id,name) VALUES(" + id + ",'" + name + "')");
    }
  }

  private static void insertEscrowItem(
      Database db, String tradeId, long ownerId, String itemId, String grade, int stack, int enhance)
      throws Exception {
    String sql = "INSERT INTO trade_escrow_items(trade_id,owner_id,item_id,grade,stack_count,enhance_level)"
        + " VALUES(?,?,?,?,?,?)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tradeId);
      ps.setLong(2, ownerId);
      ps.setString(3, itemId);
      ps.setString(4, grade);
      ps.setInt(5, stack);
      ps.setInt(6, enhance);
      ps.executeUpdate();
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String pad2(int n) {
    return n < 10 ? "0" + n : Integer.toString(n);
  }

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("L091_TradeAggregationBypassTest failed: " + message);
    }
  }
}
