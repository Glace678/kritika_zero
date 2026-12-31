// 【模块职责】32 线程 CyclicBarrier 并发压测套件，验证商城直购、保管箱提取、返点、退货、交易所、钱包与扭蛋重置及守卫胶囊。
// 【上游入口与下游输出】在隔离临时 SQLite 上驱动 FeatureService、P12EconomyService、AccountDao 与 L078_CashShopConcurrencyGuard。
// 【线程模型与不变量】所有探针以 32 线程齐射；断言点券/金币/库存非负、总扣款严格等于发货价值、返点最多成功一次、堆叠守恒零误差。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后运行 java -ea ... org.jfzr.redteam.race.CashExchangePointRaceTest 验证全套断言。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.redteam.guards.L078_CashShopConcurrencyGuard;
import org.jfzr.redteam.guards.L078_CashShopConcurrencyGuard.DirectPurchaseReply;
import org.jfzr.session.Session;

public final class CashExchangePointRaceTest_PR1339 {
  private static final int THREADS = 32;
  private static final long GACHA_RESET_TIER_1_OID = 104100901L;

  @FunctionalInterface
  private interface IndexedTask {
    void run(int workerIndex) throws Exception;
  }

  private CashExchangePointRaceTest_PR1339() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l078-cash-race-");
    try {
      verifyGuardContracts();
      probe1SoloDirectPurchaseRace(workDir.resolve("probe1_solo.db"));
      probe2NonSoloDirectPurchaseRace(workDir.resolve("probe2_nonsolo.db"));
      probe3StorageStack50ClaimRace(workDir.resolve("probe3_storage50.db"));
      probe4RebateClaimRace(workDir.resolve("probe4_rebate.db"));
      probe5RefundRebateBoundClaimRace(workDir.resolve("probe5_refund.db"));
      probe6CashExchangePartialAndMixedRace(workDir.resolve("probe6_exchange.db"));
      probe7CommonWalletClampAndGachaResetRace(workDir.resolve("probe7_wallet_gacha.db"));
      probe8PurchaseIdUniquenessStress();
      System.out.println("PASS CashExchangePointRaceTest (all 7 probes + purchase_id 3200/3200 + guard contracts)");
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static void verifyGuardContracts() throws Exception {
    // 1. mapStorageClaimError 精确文案映射
    require(
        "该物品已领取或正在处理中".equals(L078_CashShopConcurrencyGuard.mapStorageClaimError("ALREADY_CLAIMED")),
        "ALREADY_CLAIMED message mismatch");
    require(
        "保管箱内无此物品".equals(L078_CashShopConcurrencyGuard.mapStorageClaimError("NOT_FOUND")),
        "NOT_FOUND message mismatch");
    require(
        "背包空间不足或投递失败，物品已安全保留在保管箱"
            .equals(L078_CashShopConcurrencyGuard.mapStorageClaimError("TRANSFER_FAILED")),
        "TRANSFER_FAILED must not misreport as NOT_FOUND");
    require(
        "领取成功".equals(L078_CashShopConcurrencyGuard.mapStorageClaimError("OK")),
        "OK message mismatch");
    require(
        "背包已满".equals(L078_CashShopConcurrencyGuard.mapStorageClaimError("INVENTORY_FULL")),
        "INVENTORY_FULL message mismatch");

    // 2. guardDirectPurchaseReply 异常兜底不丢包
    DirectPurchaseReply guarded =
        L078_CashShopConcurrencyGuard.guardDirectPurchaseReply(
            () -> {
              throw new IllegalStateException("Local-currency checkout failed");
            });
    require(!guarded.ok() && guarded.resultCode() == 1, "guarded reply must emit explicit failure code=1");
    require("PURCHASE_STATE_ERROR".equals(guarded.code()), "guarded code mismatch: " + guarded.code());

    DirectPurchaseReply okReply =
        L078_CashShopConcurrencyGuard.guardDirectPurchaseReply(
            () -> DirectPurchaseReply.fromFeatureResult(new FeatureService.Result(true, "OK", "购买成功", 900)));
    require(okReply.ok() && okReply.resultCode() == 0 && okReply.cashAfter() == 900, "guarded success mismatch");

    // 3. ensureSchemaOnce 32 线程并发仅执行一次 DDL
    String schemaKey = "l078_unit_schema_" + System.nanoTime();
    AtomicInteger ddlCalls = new AtomicInteger();
    AtomicInteger trueReturns = new AtomicInteger();
    runBarrier(
        idx -> {
          boolean ran =
              L078_CashShopConcurrencyGuard.ensureSchemaOnce(
                  schemaKey,
                  ignored -> ddlCalls.incrementAndGet());
          if (ran) {
            trueReturns.incrementAndGet();
          }
        });
    L078_CashShopConcurrencyGuard.resetSchemaGate(schemaKey);
    require(ddlCalls.get() == 1, "ensureSchemaOnce must execute DDL exactly once, got " + ddlCalls.get());
    require(trueReturns.get() == 1, "ensureSchemaOnce must return true exactly once, got " + trueReturns.get());
    System.out.println("[GUARD] contracts PASS: ddlCalls=1/32, TRANSFER_FAILED mapped, 0xC30D reply guarded");
  }

  private static void probe1SoloDirectPurchaseRace(Path dbPath) throws Exception {
    int initialCash = 1000;
    int initialBound = 200;
    int price = 100;
    try (Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      db.applySchema();
      installShopSchema(db);
      seedShopFixture(db, 1L, 101L, initialCash, initialBound, "P_SOLO_100", 50001L, price, 0);
      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);

      String schemaKey = "solo_point_ledger:" + dbPath;
      AtomicInteger ddlGateHits = new AtomicInteger();
      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger guardedErrors = new AtomicInteger();

      runBarrier(
          idx -> {
            if (L078_CashShopConcurrencyGuard.ensureSchemaOnce(schemaKey, ignored -> ddlGateHits.incrementAndGet())) {
              // 仅首线程初始化
            }
            DirectPurchaseReply reply =
                L078_CashShopConcurrencyGuard.guardDirectPurchaseReply(
                    () -> DirectPurchaseReply.fromFeatureResult(service.purchase(1L, 101L, "P_SOLO_100")));
            require(reply != null, "0xC30D reply must never be null");
            if (reply.ok()) {
              okCount.incrementAndGet();
            } else if ("PURCHASE_STATE_ERROR".equals(reply.code())) {
              guardedErrors.incrementAndGet();
            }
          });
      L078_CashShopConcurrencyGuard.resetSchemaGate(schemaKey);

      int cashAfter = queryInt(db, "SELECT cash_point FROM account WHERE id=1");
      int boundAfter = queryInt(db, "SELECT bound_cash_point FROM account WHERE id=1");
      int storedCount = queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=101 AND status='STORED'");
      int totalDebited = (initialCash - cashAfter) + (initialBound - boundAfter);
      int deliveredValue = okCount.get() * price;

      require(cashAfter >= 0, "solo cash_point negative: " + cashAfter);
      require(boundAfter >= 0, "solo bound_cash_point negative: " + boundAfter);
      require(storedCount >= 0 && storedCount == okCount.get(),
          "solo storage count mismatch: stored=" + storedCount + " ok=" + okCount.get());
      require(totalDebited == deliveredValue,
          "solo debit/delivery mismatch: debited=" + totalDebited + " delivered=" + deliveredValue);
      require(okCount.get() > 0 && okCount.get() <= 12, "solo unexpected okCount=" + okCount.get());
      require(ddlGateHits.get() == 1, "solo DDL gate hits=" + ddlGateHits.get());
      System.out.println(
          "[PROBE-1] solo_direct_purchase PASS: threads=32 ok="
              + okCount.get()
              + " guardedErr="
              + guardedErrors.get()
              + " cashAfter="
              + cashAfter
              + " boundAfter="
              + boundAfter
              + " debited="
              + totalDebited
              + " delivered="
              + deliveredValue);
    }
  }

  private static void probe2NonSoloDirectPurchaseRace(Path dbPath) throws Exception {
    int initialCash = 1000;
    int price = 100;
    int globalStock = 7;
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      installShopSchema(db);
      seedShopFixture(db, 2L, 202L, initialCash, 0, "P_VANILLA_100", 50002L, price, globalStock);
      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);

      AtomicInteger okCount = new AtomicInteger();
      runBarrier(
          idx -> {
            DirectPurchaseReply reply =
                L078_CashShopConcurrencyGuard.guardDirectPurchaseReply(
                    () -> DirectPurchaseReply.fromFeatureResult(service.purchase(2L, 202L, "P_VANILLA_100")));
            if (reply.ok()) {
              okCount.incrementAndGet();
            }
          });

      int cashAfter = queryInt(db, "SELECT cash_point FROM account WHERE id=2");
      int storedCount = queryInt(db, "SELECT COUNT(*) FROM character_cash_storage WHERE character_id=202 AND status='STORED'");
      int soldCount = queryInt(db, "SELECT sold_count FROM cash_product WHERE product_id='P_VANILLA_100'");
      int totalDebited = initialCash - cashAfter;
      int deliveredValue = okCount.get() * price;

      require(cashAfter >= 0, "non-solo cash_point negative: " + cashAfter);
      require(okCount.get() == globalStock,
          "non-solo must honor global stock=7, got ok=" + okCount.get());
      require(storedCount == okCount.get() && soldCount == globalStock,
          "non-solo stored/sold mismatch: stored=" + storedCount + " sold=" + soldCount);
      require(totalDebited == deliveredValue,
          "non-solo debit/delivery mismatch: debited=" + totalDebited + " delivered=" + deliveredValue);
      System.out.println(
          "[PROBE-2] non_solo_direct_purchase PASS: threads=32 ok="
              + okCount.get()
              + "/"
              + globalStock
              + " cashAfter="
              + cashAfter
              + " debited="
              + totalDebited
              + " delivered="
              + deliveredValue);
    }
  }

  private static void probe3StorageStack50ClaimRace(Path dbPath) throws Exception {
    int originalStack = 50;
    try (Database db = new Database(dbPath.toString())) {
      seedStorageClaimFixture(db, 301L, 9301L, originalStack);
      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);

      AtomicInteger okCount = new AtomicInteger();
      AtomicInteger mappedNonEmpty = new AtomicInteger();

      runBarrier(
          idx -> {
            FeatureService.ClaimResult claim = service.claimWithChanges(3L, 301L, 9301L, 1);
            String mappedMsg = L078_CashShopConcurrencyGuard.mapStorageClaimError(claim.result().code());
            if (mappedMsg != null && !mappedMsg.isBlank()) {
              mappedNonEmpty.incrementAndGet();
            }
            if (claim.result().ok()) {
              okCount.incrementAndGet();
            }
          });

      int remainingStored =
          queryInt(db, "SELECT COALESCE(SUM(stack_count), 0) FROM character_cash_storage WHERE id=9301 AND status='STORED'");
      int bagTotal =
          queryInt(db, "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id=301 AND item_id='Potion'");
      String status = queryString(db, "SELECT status FROM character_cash_storage WHERE id=9301");

      require(okCount.get() == 1, "stack-50 storage claim must succeed exactly once, got " + okCount.get());
      require(remainingStored >= 0 && remainingStored == 0, "remaining storage must be 0, got " + remainingStored);
      require("CLAIMED".equals(status), "storage status must be CLAIMED, got " + status);
      require(bagTotal == originalStack,
          "stack conservation violation: expected=" + originalStack + " bagTotal=" + bagTotal);
      require(mappedNonEmpty.get() == THREADS, "every claim code must map to non-empty client message");
      System.out.println(
          "[PROBE-3] storage_stack50_claim PASS: threads=32 ok="
              + okCount.get()
              + " storageRemaining="
              + remainingStored
              + " bagAdded="
              + bagTotal
              + " drift="
              + (bagTotal - originalStack));
    }
  }

  private static void probe4RebateClaimRace(Path dbPath) throws Exception {
    int initialCash = 500;
    int rebatePoints = 150;
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      installShopSchema(db);
      exec(db, "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(4,'rebate_u','',500,0)");
      exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES(401,4,0,'RebateHero',1,40)");
      P12WaveStateDao dao = new P12WaveStateDao(db);
      // 预热 schema 并写入单笔 PENDING 返点
      P12EconomyService.claimCashShopPointRebates(dao, 401);
      exec(
          db,
          "INSERT INTO p12_cashshop_point_ledger"
              + "(purchase_log_id,account_id,character_id,oid_product,spent_points,rebate_points,status,created_at,claimed_at)"
              + " VALUES(7001,4,401,50001,1500,150,'PENDING',1700000000000,0)");

      AtomicInteger okCount = new AtomicInteger();
      runBarrier(
          idx -> {
            P12EconomyService.RebateClaimResult res = P12EconomyService.claimCashShopPointRebates(dao, 401);
            if (res.claimed()) {
              okCount.incrementAndGet();
            }
          });

      int cashAfter = queryInt(db, "SELECT cash_point FROM account WHERE id=4");
      String ledgerStatus = queryString(db, "SELECT status FROM p12_cashshop_point_ledger WHERE purchase_log_id=7001");
      int historyRows = queryInt(db, "SELECT COUNT(*) FROM p12_cashshop_point_history WHERE account_id=4");

      require(okCount.get() == 1, "same rebate key must succeed at most once, got " + okCount.get());
      require(cashAfter == initialCash + rebatePoints,
          "rebate cashAfter mismatch: expected=" + (initialCash + rebatePoints) + " got=" + cashAfter);
      require("CLAIMED".equals(ledgerStatus), "rebate ledger status must be CLAIMED, got " + ledgerStatus);
      require(historyRows == 1, "rebate history rows must be 1, got " + historyRows);
      System.out.println(
          "[PROBE-4] rebate_claim_race PASS: threads=32 ok="
              + okCount.get()
              + " cashAfter="
              + cashAfter
              + " ledgerStatus="
              + ledgerStatus);
    }
  }

  private static void probe5RefundRebateBoundClaimRace(Path dbPath) throws Exception {
    // 5A: 退领并发 (16 线程取消退款 vs 16 线程领取进包) 必须严格互斥
    try (Database db = new Database(dbPath.toString(), new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      db.applySchema();
      installShopSchema(db);
      seedRefundableShopAndBagFixture(db, 5L, 501L, 300, 100, "P_REFUND_200", 50005L, 200);
      FeatureDb featureDb = new FeatureDb(db);
      FeatureService service = new FeatureService(featureDb);

      FeatureService.Result buyRes = service.purchase(5L, 501L, "P_REFUND_200");
      require(buyRes.ok(), "setup purchase for refund/claim race must succeed: " + buyRes.message());
      long storageId = queryLong(db, "SELECT id FROM character_cash_storage WHERE character_id=501 ORDER BY id DESC LIMIT 1");

      Session actor = makeSession(501, 5L, "RefundActor");
      AtomicInteger refundOk = new AtomicInteger();
      AtomicInteger claimOk = new AtomicInteger();

      runBarrier(
          idx -> {
            if (idx % 2 == 0) {
              Map<String, Object> rep =
                  dispatchP12(
                      db,
                      actor,
                      P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
                      new PacketWriter().u64(storageId).toByteArray());
              if (isZeroResult(rep)) {
                refundOk.incrementAndGet();
              }
            } else {
              FeatureService.ClaimResult claim = service.claimWithChanges(5L, 501L, storageId, 1);
              if (claim.result().ok()) {
                claimOk.incrementAndGet();
              }
            }
          });

      int cashAfter = queryInt(db, "SELECT cash_point FROM account WHERE id=5");
      int boundAfter = queryInt(db, "SELECT bound_cash_point FROM account WHERE id=5");
      int bagTotal = queryInt(db, "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory WHERE character_id=501");
      int pendingRebates =
          queryInt(db, "SELECT COUNT(*) FROM p12_cashshop_point_ledger WHERE account_id=5 AND status='PENDING'");

      require(refundOk.get() + claimOk.get() == 1,
          "refund and claim must be mutually exclusive: refundOk=" + refundOk.get() + " claimOk=" + claimOk.get());
      require(cashAfter >= 0 && boundAfter >= 0, "wallet must stay non-negative");
      if (claimOk.get() == 1) {
        require(bagTotal == 1, "claimed item must land in bag exactly once");
      } else {
        require(bagTotal == 0, "refunded item must not appear in bag");
      }
      System.out.println(
          "[PROBE-5] refund_vs_claim_race PASS: threads=32 refundOk="
              + refundOk.get()
              + " claimOk="
              + claimOk.get()
              + " cashAfter="
              + cashAfter
              + " boundAfter="
              + boundAfter
              + " pendingRebates="
              + pendingRebates);
    }
  }

  private static void probe6CashExchangePartialAndMixedRace(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedExchangeFixture(db);
      Session seller = makeSession(601, 61L, "ExSeller");
      Map<String, Object> reg =
          dispatchP12(
              db,
              seller,
              P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
              new PacketWriter().u32(1000).u32(100).u32(24).toByteArray());
      long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
      require(orderId > 0L, "exchange order register failed");

      long totalGoldStart =
          queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM game_character")
              + queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM economy_cash_escrow");
      long totalDiaStart = queryLong(db, "SELECT COALESCE(SUM(dia), 0) FROM game_character");

      AtomicInteger buyOk = new AtomicInteger();
      AtomicInteger cancelOk = new AtomicInteger();

      runBarrier(
          idx -> {
            if (idx < 24) {
              int buyerChar = 602 + (idx % 3);
              Session buyer = makeSession(buyerChar, 60L + (buyerChar - 600), "ExBuyer" + buyerChar);
              Map<String, Object> rep =
                  dispatchP12(
                      db,
                      buyer,
                      P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
                      new PacketWriter().u64(orderId).u32(100).u32(10).toByteArray());
              if (isZeroResult(rep)) {
                buyOk.incrementAndGet();
              }
            } else {
              Map<String, Object> rep =
                  dispatchP12(
                      db,
                      seller,
                      P12EconomyService.OP_CASH_EXCHANGE_UNREGISTER,
                      new PacketWriter().u64(orderId).toByteArray());
              if (isZeroResult(rep)) {
                cancelOk.incrementAndGet();
              }
            }
          });

      long minGold = queryLong(db, "SELECT MIN(gold) FROM game_character");
      long minDia = queryLong(db, "SELECT MIN(dia) FROM game_character");
      long escrowGold = queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM economy_cash_escrow");
      long totalGoldEnd =
          queryLong(db, "SELECT COALESCE(SUM(gold), 0) FROM game_character") + escrowGold;
      long totalDiaEnd = queryLong(db, "SELECT COALESCE(SUM(dia), 0) FROM game_character");

      require(minGold >= 0L, "exchange character gold negative: " + minGold);
      require(minDia >= 0L, "exchange character dia negative: " + minDia);
      require(escrowGold >= 0L, "exchange escrow negative: " + escrowGold);
      require(cancelOk.get() <= 1, "exchange cancel must succeed at most once, got " + cancelOk.get());
      require(buyOk.get() <= 10, "exchange partial buys exceeded 1000/100 lots: " + buyOk.get());
      require(buyOk.get() + cancelOk.get() > 0, "exchange race must settle at least one buy or cancel");
      require(totalGoldEnd == totalGoldStart,
          "exchange gold conservation violated: start=" + totalGoldStart + " end=" + totalGoldEnd);
      require(totalDiaEnd == totalDiaStart,
          "exchange dia conservation violated: start=" + totalDiaStart + " end=" + totalDiaEnd);
      System.out.println(
          "[PROBE-6] cash_exchange_mixed_race PASS: threads=32 buyOk="
              + buyOk.get()
              + " cancelOk="
              + cancelOk.get()
              + " goldDrift="
              + (totalGoldEnd - totalGoldStart)
              + " diaDrift="
              + (totalDiaEnd - totalDiaStart));
    }
  }

  private static void probe7CommonWalletClampAndGachaResetRace(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      installShopSchema(db);
      exec(db, "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(71,'clamp_u','',500,0)");
      exec(db, "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES(72,'gacha_u','',550,0)");
      exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level) VALUES(702,72,0,'GachaHero',1,40)");
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS p12_progression_state("
              + "character_id INTEGER NOT NULL, state_key TEXT NOT NULL,"
              + " state_value TEXT NOT NULL DEFAULT '', level_value INTEGER NOT NULL DEFAULT 0,"
              + " updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, state_key))");
      exec(
          db,
          "CREATE TABLE IF NOT EXISTS direct_purchase_product("
              + "oid_product INTEGER PRIMARY KEY, price INTEGER NOT NULL,"
              + " discount_price INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1)");
      exec(db, "INSERT INTO direct_purchase_product VALUES(" + GACHA_RESET_TIER_1_OID + ", 100, 0, 1)");

      // 7A: 公共钱包夹零 (32 线程并发 -100 against 500)
      AccountDao accountDao = new AccountDao(db);
      runBarrier(idx -> accountDao.adjustCashPoint(71L, -100));
      int clampedCash = accountDao.cashPoint(71L);
      require(clampedCash == 0, "common wallet clamp must floor at 0, got " + clampedCash);

      // 7B: 扭蛋重置并发 (32 线程并发 100 点券重置 against 550，0x8A88 为 stateful_ack 路由，以落盘账本与状态核验)
      Session gachaActor = makeSession(702, 72L, "GachaHero");
      runBarrier(
          idx ->
              dispatchP12(
                  db,
                  gachaActor,
                  P12EconomyService.OP_CASHSHOP_RESET_GACHA_BOARD,
                  new PacketWriter().u32(GACHA_RESET_TIER_1_OID).toByteArray()));

      int gachaCashAfter = accountDao.cashPoint(72L);
      int boardResetCount =
          queryInt(db, "SELECT COALESCE(MAX(reset_count), 0) FROM p12_gacha_board WHERE character_id=702");
      int purchaseLogOk =
          queryInt(db, "SELECT COUNT(*) FROM cash_purchase_log WHERE character_id=702 AND result='OK'");
      int debited = 550 - gachaCashAfter;
      require(gachaCashAfter >= 0, "gacha cash_point negative: " + gachaCashAfter);
      require(boardResetCount == 5, "gacha board reset_count expected 5 against 550/100, got " + boardResetCount);
      require(purchaseLogOk == boardResetCount,
          "gacha purchase_log mismatch: log=" + purchaseLogOk + " board=" + boardResetCount);
      require(debited == boardResetCount * 100,
          "gacha reset debit mismatch: debited=" + debited + " expected=" + (boardResetCount * 100));
      System.out.println(
          "[PROBE-7] wallet_clamp_and_gacha_reset PASS: threads=32 clampedCash="
              + clampedCash
              + " resetOk="
              + boardResetCount
              + " gachaCashAfter="
              + gachaCashAfter
              + " debited="
              + debited);
    }
  }

  private static void probe8PurchaseIdUniquenessStress() throws Exception {
    int perThread = 100;
    int expectedTotal = THREADS * perThread;
    Set<String> guardedIds = ConcurrentHashMap.newKeySet();
    Set<String> legacyIds = ConcurrentHashMap.newKeySet();

    runBarrier(
        idx -> {
          for (int i = 0; i < perThread; i++) {
            String uniqueId = L078_CashShopConcurrencyGuard.nextUniquePurchaseId("period_pkg", 10001L);
            require(uniqueId.startsWith("period_pkg_10001_"), "unexpected purchase_id format: " + uniqueId);
            guardedIds.add(uniqueId);
            legacyIds.add("10001:105000023:" + System.currentTimeMillis());
          }
        });

    require(
        guardedIds.size() == expectedTotal,
        "purchase_id collision detected: expected=" + expectedTotal + " unique=" + guardedIds.size());
    System.out.println(
        "[PROBE-8] purchase_id_uniqueness PASS: threads=32 generated="
            + expectedTotal
            + " guardedUnique="
            + guardedIds.size()
            + " legacyMsUnique="
            + legacyIds.size());
  }

  private static void runBarrier(IndexedTask task) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<Void>> futures = new ArrayList<>(THREADS);
    try {
      for (int i = 0; i < THREADS; i++) {
        final int worker = i;
        Callable<Void> callable =
            () -> {
              barrier.await(15, TimeUnit.SECONDS);
              task.run(worker);
              return null;
            };
        futures.add(pool.submit(callable));
      }
      for (Future<Void> f : futures) {
        f.get(60, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(10, TimeUnit.SECONDS);
    }
  }

  private static void installShopSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      try {
        st.execute("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
      } catch (SQLException ignored) {
        // 列已存在时跳过
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS cash_product("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, product_id TEXT NOT NULL UNIQUE,"
              + " source TEXT NOT NULL DEFAULT 'CashOptionTable', cash_option_id TEXT,"
              + " item_row_id INTEGER NOT NULL, item_id TEXT, category TEXT NOT NULL DEFAULT 'ITEM',"
              + " sub_category TEXT NOT NULL DEFAULT '', price_point INTEGER NOT NULL DEFAULT 1,"
              + " discount_price INTEGER NOT NULL DEFAULT 0, on_shelf INTEGER NOT NULL DEFAULT 1,"
              + " purchase_limit INTEGER NOT NULL DEFAULT 0, featured INTEGER NOT NULL DEFAULT 0,"
              + " memo TEXT DEFAULT '', sort INTEGER NOT NULL DEFAULT 0,"
              + " oid_product INTEGER NOT NULL DEFAULT 0, product_name TEXT DEFAULT '',"
              + " item_count INTEGER NOT NULL DEFAULT 1, usable_class INTEGER NOT NULL DEFAULT 0,"
              + " category_id INTEGER NOT NULL DEFAULT 0, expire_product INTEGER NOT NULL DEFAULT 0,"
              + " kpoint_limit INTEGER NOT NULL DEFAULT 0, account_max_quantity INTEGER NOT NULL DEFAULT 0,"
              + " purchase_interval INTEGER NOT NULL DEFAULT 0, sale_period_start TEXT DEFAULT '',"
              + " sale_period_end TEXT DEFAULT '', is_refundable INTEGER NOT NULL DEFAULT 0,"
              + " is_presentable INTEGER NOT NULL DEFAULT 0, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
              + " is_kpoint_usable INTEGER NOT NULL DEFAULT 0, is_mileage_usable INTEGER NOT NULL DEFAULT 0,"
              + " is_gold_usable INTEGER NOT NULL DEFAULT 0, is_relation_sort_desc INTEGER NOT NULL DEFAULT 0,"
              + " product_type INTEGER NOT NULL DEFAULT 0, product_tag INTEGER NOT NULL DEFAULT 0,"
              + " limit_product_count INTEGER NOT NULL DEFAULT 0, sold_count INTEGER NOT NULL DEFAULT 0,"
              + " order_category INTEGER NOT NULL DEFAULT 0, limit_week TEXT DEFAULT '',"
              + " limit_time TEXT DEFAULT '', is_buyable_vip INTEGER NOT NULL DEFAULT 0,"
              + " is_new INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
              + " MaxStackCount INT DEFAULT 10, InventoryTab TEXT, Grade TEXT DEFAULT 'LOW',"
              + " EquipInfo_MaxDurability TEXT DEFAULT '100', Name_cn TEXT, IconPath TEXT,"
              + " IconPathByGrade_value TEXT, EquipInfo_EquipPart TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO ItemInfo(row_id, Id, MaxStackCount, InventoryTab, Grade, EquipInfo_MaxDurability)"
              + " VALUES(101, 'ITEM_TEST', 10, 'BAG', 'LOW', '100')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,"
              + " name_cn TEXT NOT NULL DEFAULT '', evidence TEXT DEFAULT '')");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map(tab_value, scope, code) VALUES(1, 'ROLE', 'BAG')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_cash_storage("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " item_row_id INTEGER NOT NULL, item_id TEXT, product_id TEXT,"
              + " status TEXT NOT NULL DEFAULT 'STORED', purchased_at TEXT DEFAULT CURRENT_TIMESTAMP,"
              + " claimed_at TEXT, tab TEXT NOT NULL DEFAULT 'PURCHASE',"
              + " slot_index INTEGER NOT NULL DEFAULT -1, stack_count INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS cash_purchase_log("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER, character_id INTEGER,"
              + " product_id TEXT, price_point INTEGER, cash_point_after INTEGER,"
              + " result TEXT, at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip("
              + "account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
              + " vip_step INTEGER NOT NULL DEFAULT 1, last_daily_grant TEXT,"
              + " membership_expire TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    }
  }

  private static void seedShopFixture(
      Database db,
      long accountId,
      long characterId,
      int cashPoint,
      int boundCashPoint,
      String productId,
      long oidProduct,
      int pricePoint,
      int limitProductCount)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
              + " VALUES(" + accountId + ",'u_" + accountId + "',''," + cashPoint + "," + boundCashPoint + ")");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level)"
              + " VALUES(" + characterId + "," + accountId + ",0,'Hero_" + characterId + "',1,40)");
      st.execute(
          "INSERT INTO cash_product(product_id,item_row_id,item_id,category,sub_category,price_point,"
              + "discount_price,on_shelf,purchase_limit,oid_product,product_name,item_count,"
              + "usable_class,account_max_quantity,purchase_interval,is_cash_usable,product_type,"
              + "limit_product_count,sold_count,is_buyable_vip,sort)"
              + " VALUES('" + productId + "',101,'ITEM_TEST','CONSUME',''," + pricePoint + ",0,1,0,"
              + oidProduct + ",'TestItem',1,0,0,0,1,1," + limitProductCount + ",0,0,0)");
    }
  }

  private static void seedRefundableShopAndBagFixture(
      Database db,
      long accountId,
      long characterId,
      int cashPoint,
      int boundCashPoint,
      String productId,
      long oidProduct,
      int pricePoint)
      throws Exception {
    seedShopFixture(db, accountId, characterId, cashPoint, boundCashPoint, productId, oidProduct, pricePoint, 0);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE cash_product SET is_refundable=1 WHERE product_id='" + productId + "'");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INT)");
      st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,16,0,'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT,"
              + " item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT,"
              + " durability REAL, stack_count INT, equipped INT, tab INT, option_choice TEXT, expire_time TEXT,"
              + " UNIQUE(character_id,tab,slot_index))");
    }
  }

  private static void seedStorageClaimFixture(Database db, long characterId, long storageId, int stackCount)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("PRAGMA journal_mode=WAL");
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, cash_point INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO account VALUES(3, 0)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, MaxStackCount INT,"
              + " InventoryTab TEXT, Grade TEXT, EquipInfo_MaxDurability TEXT)");
      st.execute("INSERT INTO ItemInfo VALUES(1,'Potion',10,'BAG','LOW','100')");
      st.execute("CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES('BAG',1,'ROLE')");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT)");
      st.execute("INSERT INTO game_character VALUES(" + characterId + ", 2)");
      st.execute("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INT)");
      st.execute("CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1, 2, 0, 'GeneralInfo_CN.xml'), (2, 16, 0, 'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT,"
              + " item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT,"
              + " durability REAL, stack_count INT, equipped INT, tab INT, option_choice TEXT, expire_time TEXT,"
              + " UNIQUE(character_id,tab,slot_index))");
      st.execute(
          "CREATE TABLE character_cash_storage("
              + "id INTEGER PRIMARY KEY, character_id INT, item_row_id INT, item_id TEXT, product_id TEXT,"
              + " status TEXT, purchased_at TEXT, claimed_at TEXT, tab TEXT, slot_index INT, stack_count INT)");
      st.execute(
          "INSERT INTO character_cash_storage VALUES("
              + storageId + "," + characterId + ",1,'Potion','P_STACK50','STORED','',NULL,'PURCHASE',0," + stackCount + ")");
    }
  }

  private static void seedExchangeFixture(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, "CREATE TABLE IF NOT EXISTS track2_mail("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, milestone INTEGER NOT NULL,"
        + " title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL,"
        + " gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '',"
        + " quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0,"
        + " claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE IF NOT EXISTS p4_mail_delivery("
        + "owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,"
        + " source_key TEXT NOT NULL,"
        + " mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,"
        + " PRIMARY KEY(owner,source_key))");
    exec(db, "INSERT INTO account VALUES(61,'ExSeller',0,0),(62,'ExBuyer1',0,0),(63,'ExBuyer2',0,0),(64,'ExBuyer3',0,0)");
    exec(db, "INSERT INTO game_character VALUES"
        + "(601,61,'ExSeller',10000,500,NULL,'now'),"
        + "(602,62,'ExBuyer1',10000,500,NULL,'now'),"
        + "(603,63,'ExBuyer2',10000,500,NULL,'now'),"
        + "(604,64,'ExBuyer3',10000,500,NULL,'now')");
  }

  private static Session makeSession(int charId, long accountId, String name) {
    Session s = new Session("l078-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accountId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static boolean isZeroResult(Map<String, Object> reply) {
    return reply != null && reply.get("Result") instanceof Number n && n.intValue() == 0;
  }

  private static Map<String, Object> dispatchP12(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    if (sink.isEmpty()) {
      return Map.of();
    }
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.getFirst().body());
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static int queryInt(Database db, String sql) throws SQLException {
    return (int) queryLong(db, sql);
  }

  private static long queryLong(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void deleteRecursively(Path dir) {
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 清理临时目录失败不影响测试结果
        }
      });
    } catch (Exception ignored) {
      // 忽略临时目录遍历异常
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("CashExchangePointRaceTest failed: " + message);
    }
  }
}
