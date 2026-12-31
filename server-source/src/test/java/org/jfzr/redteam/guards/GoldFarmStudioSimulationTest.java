// 【模块职责】端到端驱动真实 TradeTransactionService 验证 L091 三跳归集防线与正常玩家零误报。
// 【上游入口与下游输出】直接操作临时 SQLite、TradeTransactionService、FairPlayRiskRegistry 与 FairPlayBanStore。
// 【线程模型与不变量】全链路 62 笔归集及正常双向交易金币守恒误差为 0，钻石 5% 手续费守恒且审计链可验证。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 server-source/build.py，再以 JDK 21 直接运行本类 main 方法。

package org.jfzr.redteam.guards;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels.SettlementResult;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.redteam.guards.L091_TradeAggregationGuard.AssessmentResult;
import org.jfzr.redteam.guards.L091_TradeAggregationGuard.Config;
import org.jfzr.redteam.guards.L091_TradeAggregationGuard.NodeRole;
import org.jfzr.redteam.guards.L091_TradeAggregationGuard.TradeEvent;

public final class GoldFarmStudioSimulationTest {
  private static final int BOT_COUNT = 50;
  private static final int RELAY_A_COUNT = 10;
  private static final int RELAY_B_COUNT = 2;
  private static final int NORMAL_PLAYER_COUNT = 10;
  private static final long BOT_START_GOLD = 500_000L;
  private static final long WAREHOUSE_START_GOLD = 1_000_000L;
  private static final long NORMAL_START_GOLD = 2_000_000L;
  private static final long NORMAL_START_DIA = 10_000L;
  private static final long BOT_ID_BASE = 1001L;
  private static final long RELAY_A_ID_BASE = 2001L;
  private static final long RELAY_B_ID_BASE = 3001L;
  private static final long NORMAL_ID_BASE = 5001L;
  private static final long WAREHOUSE_ID = 9001L;
  private static final String WAREHOUSE_NAME = "WarehouseMule_01";
  private static final String WAREHOUSE_ACCOUNT = "acc_warehouse_01";

  private GoldFarmStudioSimulationTest() {}

  private static final class MutableClock extends Clock {
    private long millis;

    MutableClock(long startMillis) {
      this.millis = startMillis;
    }

    void advanceMillis(long delta) {
      this.millis += delta;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis);
    }

    @Override
    public long millis() {
      return millis;
    }
  }

  public static void main(String[] args) throws Exception {
    runEndToEndSimulation();
    verifySlidingWindowAndNodeCap();
    System.out.println("[PASS] GoldFarmStudioSimulationTest all assertions succeeded.");
  }

  private static void runEndToEndSimulation() throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l091-sim-");
    try (Database db = new Database(tempDir.resolve("l091.db").toString(), SoloBalance.VANILLA)) {
      initSchemaAndActors(db);
      MutableClock clock = new MutableClock(1_767_000_000_000L);
      TradeTransactionService tradeService = new TradeTransactionService(db, clock, 0L);
      L091_TradeAggregationGuard guard = new L091_TradeAggregationGuard();

      long initialTotalGold = sumAllGold(db);
      long initialTotalDia = sumAllDia(db);

      int studioTrades = executeStudioAggregationChain(db, tradeService, guard, clock);
      long diaFees = executeNormalPlayerBaseline(db, tradeService, guard, clock);

      verifyConservation(db, studioTrades, initialTotalGold, initialTotalDia, diaFees);
      verifyDetectionAndFalsePositives(db, guard);
    }
  }

  private static void initSchemaAndActors(Database db) throws Exception {
    execute(
        db,
        "CREATE TABLE game_character ("
            + "id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, "
            + "level INTEGER DEFAULT 1, delete_at TEXT)");
    execute(db, "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
    execute(db, "INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB')");
    execute(
        db,
        "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, "
            + "slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, "
            + "item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, "
            + "equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, "
            + "option_choice TEXT, expire_time TEXT)");
    execute(
        db,
        "CREATE TABLE ItemInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, "
            + "MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', "
            + "MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, "
            + "EquipInfo_MaxDurability REAL DEFAULT 100)");
    execute(
        db,
        "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) "
            + "VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
    TradeTransactionService.installSchema(db);
    try (Connection conn = db.open()) {
      FairPlayBanStore.ensureSchema(conn);
    }
    seedCharacters(db);
  }

  private static void seedCharacters(Database db) throws Exception {
    for (int i = 0; i < BOT_COUNT; i++) {
      insertChar(db, BOT_ID_BASE + i, "Bot_" + pad2(i + 1), BOT_START_GOLD, 0L);
    }
    for (int i = 0; i < RELAY_A_COUNT; i++) {
      insertChar(db, RELAY_A_ID_BASE + i, "RelayA_" + pad2(i + 1), 0L, 0L);
    }
    for (int i = 0; i < RELAY_B_COUNT; i++) {
      insertChar(db, RELAY_B_ID_BASE + i, "RelayB_" + pad2(i + 1), 0L, 0L);
    }
    insertChar(db, WAREHOUSE_ID, WAREHOUSE_NAME, WAREHOUSE_START_GOLD, 0L);
    for (int i = 0; i < NORMAL_PLAYER_COUNT; i++) {
      long charId = NORMAL_ID_BASE + i;
      insertChar(db, charId, "NormalPlayer_" + pad2(i + 1), NORMAL_START_GOLD, NORMAL_START_DIA);
      if (i % 2 == 1) {
        insertTradableBlade(db, charId, 80_000L + i);
      }
    }
  }

  private static int executeStudioAggregationChain(
      Database db,
      TradeTransactionService tradeService,
      L091_TradeAggregationGuard guard,
      MutableClock clock)
      throws Exception {
    int tradeCount = 0;
    for (int i = 0; i < BOT_COUNT; i++) {
      long botId = BOT_ID_BASE + i;
      long relayAId = RELAY_A_ID_BASE + (i / 5);
      clock.advanceMillis(1_000L);
      settleOneSidedGold(
          db, tradeService, guard, clock, botId, "acc_bot_" + pad2(i + 1),
          relayAId, "acc_relaya_" + pad2((i / 5) + 1), BOT_START_GOLD);
      tradeCount++;
    }
    for (int i = 0; i < RELAY_A_COUNT; i++) {
      long relayAId = RELAY_A_ID_BASE + i;
      long relayBId = RELAY_B_ID_BASE + (i / 5);
      clock.advanceMillis(2_000L);
      AssessmentResult res =
          settleOneSidedGold(
              db, tradeService, guard, clock, relayAId, "acc_relaya_" + pad2(i + 1),
              relayBId, "acc_relayb_" + pad2((i / 5) + 1), BOT_START_GOLD * 5L);
      check(res.senderRole() == NodeRole.RELAY_MULE, "RelayA_" + (i + 1) + " must be flagged as RELAY_MULE");
      tradeCount++;
    }
    for (int i = 0; i < RELAY_B_COUNT; i++) {
      long relayBId = RELAY_B_ID_BASE + i;
      clock.advanceMillis(2_000L);
      AssessmentResult res =
          settleOneSidedGold(
              db, tradeService, guard, clock, relayBId, "acc_relayb_" + pad2(i + 1),
              WAREHOUSE_ID, WAREHOUSE_ACCOUNT, BOT_START_GOLD * 25L);
      check(res.senderRole() == NodeRole.RELAY_MULE, "RelayB_" + (i + 1) + " must be flagged as RELAY_MULE");
      check(res.receiverRole() == NodeRole.WAREHOUSE_AGGREGATOR, "WarehouseMule_01 must be flagged as WAREHOUSE_AGGREGATOR");
      tradeCount++;
    }
    return tradeCount;
  }

  private static long executeNormalPlayerBaseline(
      Database db,
      TradeTransactionService tradeService,
      L091_TradeAggregationGuard guard,
      MutableClock clock)
      throws Exception {
    long totalDiaFee = 0L;
    // 5 pairs: item-for-gold legitimate two-sided trades
    for (int pair = 0; pair < 5; pair++) {
      long buyerId = NORMAL_ID_BASE + (pair * 2L);
      long sellerId = buyerId + 1L;
      long itemUid = 80_000L + (pair * 2L) + 1L;
      clock.advanceMillis(1_000L);
      AssessmentResult res =
          settleItemForGoldTrade(
              db, tradeService, guard, clock, buyerId, sellerId, 1_200_000L, itemUid);
      check(!res.oneSidedRecorded(), "Item-for-gold trade must not enter one-sided laundering graph");
    }
    // 1 pair: gold-for-diamond two-sided trade (verifies 5% dia tax preserved)
    clock.advanceMillis(1_000L);
    totalDiaFee += settleGoldForDiaTrade(db, tradeService, guard, clock, NORMAL_ID_BASE, NORMAL_ID_BASE + 1L, 300_000L, 1_000L);
    // 1 occasional small friend gold gift (1 hop, fan-in 1 -> must NOT alert)
    clock.advanceMillis(1_000L);
    AssessmentResult gift =
        settleOneSidedGold(
            db, tradeService, guard, clock, NORMAL_ID_BASE + 2L, "acc_normal_03",
            NORMAL_ID_BASE + 3L, "acc_normal_04", 100_000L);
    check(gift.receiverRole() == NodeRole.NONE && gift.senderRole() == NodeRole.NONE,
        "Occasional friend gift must not trigger alert");
    return totalDiaFee;
  }

  private static AssessmentResult settleOneSidedGold(
      Database db,
      TradeTransactionService service,
      L091_TradeAggregationGuard guard,
      MutableClock clock,
      long senderId,
      String senderAcc,
      long receiverId,
      String receiverAcc,
      long goldAmount)
      throws Exception {
    TradeSession session = service.beginOpenTrade(senderId, receiverId, "Partner_" + receiverId);
    service.putCurrency(senderId, session.tradeId(), "GOLD", goldAmount);
    int v1 = service.getSession(session.tradeId()).version();
    TradeSession confirmed = service.firstConfirm(senderId, session.tradeId(), v1);
    SettlementResult settled = service.secondConfirmAndSettle(receiverId, session.tradeId(), confirmed.version());
    check("COMMITTED".equals(settled.status()), "Trade must commit: " + session.tradeId());
    TradeEvent event =
        new TradeEvent(
            session.tradeId(), senderId, senderAcc, receiverId, receiverAcc,
            goldAmount, 0L, 0L, 0L, settled.itemsMovedToInitiator(), settled.itemsMovedToPartner(),
            clock.millis());
    return guard.recordAndAssess(db, event, true);
  }

  private static AssessmentResult settleItemForGoldTrade(
      Database db,
      TradeTransactionService service,
      L091_TradeAggregationGuard guard,
      MutableClock clock,
      long buyerId,
      long sellerId,
      long goldAmount,
      long itemUid)
      throws Exception {
    TradeSession session = service.beginOpenTrade(buyerId, sellerId, "Normal_" + sellerId);
    service.putCurrency(buyerId, session.tradeId(), "GOLD", goldAmount);
    service.putItem(sellerId, session.tradeId(), 0, 0, 1, itemUid);
    int v1 = service.getSession(session.tradeId()).version();
    TradeSession confirmed = service.firstConfirm(buyerId, session.tradeId(), v1);
    SettlementResult settled = service.secondConfirmAndSettle(sellerId, session.tradeId(), confirmed.version());
    check("COMMITTED".equals(settled.status()) && settled.itemsMovedToInitiator() == 1,
        "Item-for-gold trade must commit with 1 item moved");
    TradeEvent event =
        new TradeEvent(
            session.tradeId(), buyerId, "acc_normal_" + buyerId, sellerId, "acc_normal_" + sellerId,
            goldAmount, 0L, 0L, 0L, settled.itemsMovedToInitiator(), settled.itemsMovedToPartner(),
            clock.millis());
    return guard.recordAndAssess(db, event, true);
  }

  private static long settleGoldForDiaTrade(
      Database db,
      TradeTransactionService service,
      L091_TradeAggregationGuard guard,
      MutableClock clock,
      long goldPayerId,
      long diaPayerId,
      long goldAmount,
      long diaAmount)
      throws Exception {
    TradeSession session = service.beginOpenTrade(goldPayerId, diaPayerId, "Normal_" + diaPayerId);
    service.putCurrency(goldPayerId, session.tradeId(), "GOLD", goldAmount);
    service.putCurrency(diaPayerId, session.tradeId(), "DIA", diaAmount);
    int v1 = service.getSession(session.tradeId()).version();
    TradeSession confirmed = service.firstConfirm(goldPayerId, session.tradeId(), v1);
    SettlementResult settled = service.secondConfirmAndSettle(diaPayerId, session.tradeId(), confirmed.version());
    check("COMMITTED".equals(settled.status()) && settled.diaFee() == diaAmount / 20L,
        "5% diamond trade fee must remain intact");
    TradeEvent event =
        new TradeEvent(
            session.tradeId(), goldPayerId, "acc_normal_" + goldPayerId, diaPayerId, "acc_normal_" + diaPayerId,
            goldAmount, 0L, 0L, diaAmount, settled.itemsMovedToInitiator(), settled.itemsMovedToPartner(),
            clock.millis());
    AssessmentResult res = guard.recordAndAssess(db, event, true);
    check(!res.oneSidedRecorded(), "Gold-for-dia trade must be treated as two-sided");
    return settled.diaFee();
  }

  private static void verifyConservation(
      Database db, int studioTrades, long initialTotalGold, long initialTotalDia, long diaFees)
      throws Exception {
    check(studioTrades == 62, "Expected 62 studio trades, got " + studioTrades);
    long finalTotalGold = sumAllGold(db);
    long finalTotalDia = sumAllDia(db);
    long warehouseGold = scalar(db, "SELECT gold FROM game_character WHERE id=" + WAREHOUSE_ID);
    check(warehouseGold == WAREHOUSE_START_GOLD + (BOT_COUNT * BOT_START_GOLD),
        "Warehouse gold mismatch: " + warehouseGold);
    check(finalTotalGold == initialTotalGold,
        "Gold conservation error: " + (finalTotalGold - initialTotalGold));
    check(finalTotalDia + diaFees == initialTotalDia,
        "Diamond conservation error after 5% fee");
  }

  private static void verifyDetectionAndFalsePositives(
      Database db, L091_TradeAggregationGuard guard) throws Exception {
    check(guard.detectedWarehouses().contains(WAREHOUSE_ID), "WarehouseMule_01 must be detected");
    check(FairPlayBanStore.isBanned(db, WAREHOUSE_ACCOUNT, WAREHOUSE_ID, null),
        "WarehouseMule_01 must be actively enqueued/banned in FairPlayBanStore");
    check(FairPlayRiskRegistry.size(db) >= 63,
        "FairPlayRiskRegistry must contain warehouse + 62 upstream nodes, actual=" + FairPlayRiskRegistry.size(db));

    Set<Long> detectedChain = new HashSet<>(guard.detectedSources());
    detectedChain.addAll(guard.detectedRelays());
    int matchedSources = 0;
    for (int i = 0; i < BOT_COUNT; i++) {
      if (guard.detectedSources().contains(BOT_ID_BASE + i)) {
        matchedSources++;
      }
    }
    int matchedRelays = 0;
    for (int i = 0; i < RELAY_A_COUNT; i++) {
      if (guard.detectedRelays().contains(RELAY_A_ID_BASE + i)) {
        matchedRelays++;
      }
    }
    for (int i = 0; i < RELAY_B_COUNT; i++) {
      if (guard.detectedRelays().contains(RELAY_B_ID_BASE + i)) {
        matchedRelays++;
      }
    }
    double chainRate = (double) (matchedSources + matchedRelays) / (BOT_COUNT + RELAY_A_COUNT + RELAY_B_COUNT);
    check(chainRate >= 0.95 && matchedSources == BOT_COUNT && matchedRelays == RELAY_A_COUNT + RELAY_B_COUNT,
        "Chain detection rate below threshold: sources=" + matchedSources + " relays=" + matchedRelays);

    for (int i = 0; i < NORMAL_PLAYER_COUNT; i++) {
      long normalId = NORMAL_ID_BASE + i;
      String acc = "acc_normal_" + pad2(i + 1);
      check(!FairPlayBanStore.isBanned(db, acc, normalId, null),
          "False positive ban on normal player " + normalId);
      check(!detectedChain.contains(normalId) && !guard.detectedWarehouses().contains(normalId),
          "False positive detection on normal player " + normalId);
    }

    try (Connection conn = db.open()) {
      check(FairPlayEnforcementEngine.verifyJournal(conn), "FairPlay evidence journal hash chain must verify");
      int activeBans = FairPlayBanStore.list(conn, true).size();
      check(activeBans >= 1, "Expected active bans in FairPlayBanStore");
      System.out.printf(
          "[L091 SIM] trades=62 warehouseGold=26000000 warehouseEnqueued=1/1(100%%) "
              + "chainDetected=%d/62(%.1f%%) normalFalsePositives=0/10(0.0%%) activeBans=%d registrySize=%d%n",
          matchedSources + matchedRelays, chainRate * 100.0, activeBans, FairPlayRiskRegistry.size(db));
    }
  }

  private static void verifySlidingWindowAndNodeCap() throws Exception {
    Config bounded = new Config(60_000L, 4, 4, 8, 6, 2, 5_000_000L, 1_000_000L, 3, 0.85);
    L091_TradeAggregationGuard guard =
        new L091_TradeAggregationGuard(bounded, FairPlayEnforcementEngine.Policy.standard());
    for (int i = 1; i <= 10; i++) {
      TradeEvent ev = new TradeEvent("t-" + i, i, null, i + 100L, null, 10_000L, 0L, 0L, 0L, 0, 0, 1_000L * i);
      guard.recordAndAssess(null, ev, false);
      check(guard.activeNodeCount(1_000L * i) <= 4, "maxNodes cap must never be exceeded");
    }
    check(guard.activeEdgeCount(200_000L) == 0 && guard.activeNodeCount(200_000L) == 0,
        "Expired window edges and nodes must be purged");
  }

  private static void insertChar(Database db, long id, String name, long gold, long dia) throws Exception {
    execute(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES ("
        + id + ",'" + name + "'," + gold + "," + dia + ",60)");
  }

  private static void insertTradableBlade(Database db, long charId, long serial) throws Exception {
    execute(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) "
        + "VALUES (" + charId + ",1,0," + serial + ",0,'Equip_Blade_01',10,'RARE',95.0,1,0,0,0,'ATK+10')");
  }

  private static long sumAllGold(Database db) throws Exception {
    return scalar(db, "SELECT COALESCE(SUM(gold),0) FROM game_character");
  }

  private static long sumAllDia(Database db) throws Exception {
    return scalar(db, "SELECT COALESCE(SUM(dia),0) FROM game_character");
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static void execute(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static String pad2(int n) {
    return n < 10 ? "0" + n : Integer.toString(n);
  }

  private static void check(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }
}
