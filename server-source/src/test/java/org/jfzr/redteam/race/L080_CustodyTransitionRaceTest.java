/* 【模块职责】验证 L080_CustodyTransitionGuard 的三类原子托管状态机契约、基线冲突证据及双账本 32 线程并发守恒。
 * 【上游入口与下游输出】独立临时 SQLite WAL 库驱动胶囊校验、基线回归探针、模拟接线闭环与 32 线程 CyclicBarrier 齐射。
 * 【线程模型与不变量】所有写操作均在 BEGIN IMMEDIATE 事务内执行；断言单 UID 终结数 <= 1、并发回购/恢复 <= 1、托管计数与金/料零漂移。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L080_CustodyTransitionGuard 或托管表结构后重跑本套件确认退出码为 0。
 */

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L080_CustodyTransitionGuard;
import org.jfzr.redteam.guards.L080_CustodyTransitionGuard.CustodySnapshot;
import org.jfzr.redteam.guards.L080_CustodyTransitionGuard.CustodyTarget;

public final class L080_CustodyTransitionRaceTest {
  private static final int THREADS = 32;
  private static final int RACE_ROUNDS = Integer.getInteger("l080.custody.rounds", 16);
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR_ID = "EQ_BlueSpring_75_01_Sword_00";
  private static final String POTION_ID = "Consume_HpPotion_01";
  private static final String CRYSTAL_ID = "Mat_Disassemble_Crystal_01";
  private static final String BONUS_STONE_ID = "Event_Bind_EnhanceStone";
  private static final long GEAR_PRICE = 500L;
  private static final long POTION_PRICE = 25L;
  private static final int CRYSTAL_YIELD = 3;
  private static final int SALVAGE_FEE = 100;
  private static final long INITIAL_GOLD = 5_000_000L;
  private static final AtomicLong SERIAL_SEQ = new AtomicLong(700_000L);

  private L080_CustodyTransitionRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path resourceSrc = resolveResourceRoot(args);
    Path workDir = Files.createTempDirectory("l080-custody-guard-");
    String prevFallback = System.getProperty("jfzr.ledger.legacyFallback");
    String prevSalvageVault = System.getProperty("jfzr.p14.salvageRecoveryVault");
    String prevMerchantVault = System.getProperty("jfzr.p14.merchantRecoveryVault");
    try {
      Path resourceDir = prepareResourceDir(resourceSrc, workDir.resolve("resource"));
      SalvageFormulas formulas = new SalvageFormulas(resourceDir);
      SalvageFormulas.Quote quote =
          formulas.quote(GEAR_ID, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
      String recipeKey = quote.outputKey();

      long startMs = System.currentTimeMillis();
      verifyGuardUnitContracts(workDir);
      verifyBaselineStockIdentityRegression(workDir, resourceDir, formulas, recipeKey);
      for (boolean ledgerEnabled : new boolean[] {true, false}) {
        setLedgerMode(ledgerEnabled);
        verifyWiredLifecycle(workDir, ledgerEnabled);
        verifyConcurrentFourWayAndRestoreRaces(workDir, ledgerEnabled);
      }
      long elapsedMs = System.currentTimeMillis() - startMs;
      System.out.printf(
          "PASS L080_CustodyTransitionRaceTest (ledger=true&false, rounds=%d x 32T, violations=0, elapsed=%dms)%n",
          RACE_ROUNDS, elapsedMs);
    } finally {
      restoreProp("jfzr.ledger.legacyFallback", prevFallback);
      restoreProp("jfzr.p14.salvageRecoveryVault", prevSalvageVault);
      restoreProp("jfzr.p14.merchantRecoveryVault", prevMerchantVault);
      deleteTree(workDir);
    }
  }

  private static void verifyGuardUnitContracts(Path workDir) throws Exception {
    try (Database db = openMinimalCustodyDb(workDir.resolve("unit.db"), true)) {
      verifyValidSingleAndZeroCustody(db);
      verifyDuplicateAndDanglingRejected(db);
      verifyMerchantVaultPairAndRestoreContracts(db);
    }
    try (Database db = openMinimalCustodyDb(workDir.resolve("minimal_no_ext.db"), false)) {
      verifyMinimalDbWithoutExternalTables(db);
    }
    System.out.println("[UNIT] guard contracts PASS (allow=100%, reject_dup_and_dangling=100%)");
  }

  private static void verifyValidSingleAndZeroCustody(Database db) throws Exception {
    long uid1 = SERIAL_SEQ.incrementAndGet();
    long uid2 = SERIAL_SEQ.incrementAndGet();
    long uid3 = SERIAL_SEQ.incrementAndGet();
    inWriteTx(db, c -> {
      insertMerchantSaleRow(c, OWNER, VENDOR, uid1, GEAR_ID, 1, GEAR_PRICE, 1);
      L080_CustodyTransitionGuard.assertInventoryClearedAndSingleCustody(
          c, OWNER, uid1, GEAR_ID, CustodyTarget.MERCHANT_SALE);
      insertSalvageRow(c, OWNER, uid2, GEAR_ID, 1001L, 0);
      L080_CustodyTransitionGuard.assertInventoryClearedAndSingleCustody(
          c, OWNER, uid2, GEAR_ID, CustodyTarget.SALVAGE_RECOVERY);
      L080_CustodyTransitionGuard.assertInventoryClearedAndZeroCustody(c, OWNER, uid3, GEAR_ID);
      return null;
    });
  }

  private static void verifyDuplicateAndDanglingRejected(Database db) throws Exception {
    long uidDangling = SERIAL_SEQ.incrementAndGet();
    long uidDupCustody = SERIAL_SEQ.incrementAndGet();
    long uidWrongTarget = SERIAL_SEQ.incrementAndGet();
    long uidAuctionDup = SERIAL_SEQ.incrementAndGet();
    inWriteTx(db, c -> {
      insertInvRow(c, OWNER, 0, 1, uidDangling, GEAR_ID, 1);
      insertMerchantSaleRow(c, OWNER, VENDOR, uidDangling, GEAR_ID, 1, GEAR_PRICE, 1);
      expectRejected(() -> L080_CustodyTransitionGuard.assertInventoryClearedAndSingleCustody(
          c, OWNER, uidDangling, GEAR_ID, CustodyTarget.MERCHANT_SALE), "dangling inv must reject");
      expectRejected(() -> L080_CustodyTransitionGuard.assertInventoryClearedAndZeroCustody(
          c, OWNER, uidDangling, GEAR_ID), "zero custody must reject dangling inv");

      insertMerchantSaleRow(c, OWNER, VENDOR, uidDupCustody, GEAR_ID, 1, GEAR_PRICE, 1);
      insertSalvageRow(c, OWNER, uidDupCustody, GEAR_ID, 2001L, 1);
      expectRejected(() -> L080_CustodyTransitionGuard.assertInventoryClearedAndSingleCustody(
          c, OWNER, uidDupCustody, GEAR_ID, CustodyTarget.MERCHANT_SALE), "dup custody>=2 must reject");

      insertSalvageRow(c, OWNER, uidWrongTarget, GEAR_ID, 2002L, 2);
      expectRejected(() -> L080_CustodyTransitionGuard.assertInventoryClearedAndSingleCustody(
          c, OWNER, uidWrongTarget, GEAR_ID, CustodyTarget.MERCHANT_SALE), "wrong target must reject");

      insertMerchantSaleRow(c, OWNER, VENDOR, uidAuctionDup, GEAR_ID, 1, GEAR_PRICE, 1);
      exec(c, "INSERT INTO economy_auction_escrow(item_uid) VALUES(?)", uidAuctionDup);
      expectRejected(() -> L080_CustodyTransitionGuard.assertInventoryClearedAndSingleCustody(
          c, OWNER, uidAuctionDup, GEAR_ID, CustodyTarget.MERCHANT_SALE), "auction dup must reject");
      return null;
    });
  }

  private static void verifyMerchantVaultPairAndRestoreContracts(Database db) throws Exception {
    long uidPair = SERIAL_SEQ.incrementAndGet();
    long uidRestore = SERIAL_SEQ.incrementAndGet();
    inWriteTx(db, c -> {
      long legacyId = insertMerchantSaleRow(c, OWNER, VENDOR, uidPair, GEAR_ID, 1, GEAR_PRICE, 1);
      long ticketId = insertSalvageRow(c, OWNER, uidPair, GEAR_ID, 3001L, 3);
      L080_CustodyTransitionGuard.assertInventoryClearedAndMerchantVaultCustody(
          c, OWNER, uidPair, GEAR_ID, ticketId, legacyId);
      exec(c, "INSERT INTO mail_attachments(state,item_uid) VALUES('HELD',?)", uidPair);
      expectRejected(() -> L080_CustodyTransitionGuard.assertInventoryClearedAndMerchantVaultCustody(
          c, OWNER, uidPair, GEAR_ID, ticketId, legacyId), "mail HELD dup must reject vault pair");

      long saleId = insertMerchantSaleRow(c, OWNER, VENDOR, uidRestore, GEAR_ID, 1, GEAR_PRICE, 1);
      L080_CustodyTransitionGuard.assertRestoredFromCustody(
          c, CustodyTarget.MERCHANT_SALE, OWNER, saleId, uidRestore, GEAR_ID, 1,
          conn -> insertInvRow(conn, OWNER, 0, 5, uidRestore, GEAR_ID, 1));
      CustodySnapshot snap = L080_CustodyTransitionGuard.snapshotCustody(c, uidRestore);
      need(snap.inventoryRows() == 1 && snap.externalTotal() == 0 && snap.total() == 1,
          "restored custody must be inv=1 external=0");
      expectRejected(() -> L080_CustodyTransitionGuard.consumeCustodyRowReturningUid(
          c, CustodyTarget.MERCHANT_SALE, OWNER, saleId), "second consume must reject");
      return null;
    });
  }

  private static void verifyMinimalDbWithoutExternalTables(Database db) throws Exception {
    long uid = SERIAL_SEQ.incrementAndGet();
    inWriteTx(db, c -> {
      L080_CustodyTransitionGuard.assertInventoryClearedAndZeroCustody(c, OWNER, uid, GEAR_ID);
      expectRejected(() -> L080_CustodyTransitionGuard.assertInventoryClearedAndSingleCustody(
          c, OWNER, uid, GEAR_ID, CustodyTarget.MERCHANT_SALE), "missing target table must reject");
      return null;
    });
  }

  private static void verifyBaselineStockIdentityRegression(
      Path workDir, Path resourceDir, SalvageFormulas formulas, String recipeKey) throws Exception {
    setLedgerMode(true);
    System.setProperty("jfzr.p14.merchantRecoveryVault", "false");
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    try (Database db = openFullSoloDb(workDir.resolve("baseline.db"), resourceDir, recipeKey)) {
      insertFullGear(db, 0);
      boolean singleSellFailed = false;
      try {
        TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);
      } catch (Exception ex) {
        singleSellFailed = containsMessage(ex, "Non-unique or absent stock identity");
      }
      need(singleSellFailed, "baseline TownShopSync full sell must reproduce StockIdentity conflict");

      var batchRes = P12TownConvenienceService.sellInventoryItemsAtomic(
          new P12WaveStateDao(db),
          (int) OWNER,
          List.of(new P12StockSaveBridge.SellItemRequest(0, 0, 1)),
          VENDOR,
          true);
      need(batchRes.outcome() == P12StockSaveBridge.Outcome.REJECTED,
          "baseline P12 batch full sell must reproduce REJECTED outcome");

      var disassemble = new DisassembleService(db, formulas, new SplittableRandom(11));
      boolean salvageFailed = false;
      try {
        disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, 0)));
      } catch (Exception ex) {
        salvageFailed = containsMessage(ex, "Unconfirmed salvage item identity")
            || containsMessage(ex, "Non-unique or absent stock identity");
      }
      need(salvageFailed, "baseline DisassembleService with salvage vault must reproduce conflict");
      System.out.println("[BASELINE c76e293b7] reproduced 3/3 StockIdentity rollbacks (single-sell, batch-sell, vault-salvage)");
    }
  }

  private static void verifyWiredLifecycle(Path workDir, boolean ledgerEnabled) throws Exception {
    try (Database db = openMinimalCustodyDb(workDir.resolve("lifecycle_" + ledgerEnabled + ".db"), true)) {
      verifySingleFullSellAndRebuy(db, ledgerEnabled);
      verifyPartialStackSell(db, ledgerEnabled);
      verifyBatchSellWired(db, ledgerEnabled);
      verifyMerchantVaultSellAndRestore(db, ledgerEnabled);
      verifySalvageVaultAndPermanentDisassemble(db, ledgerEnabled);
      System.out.printf("[LIFECYCLE ledger=%s] 5/5 wired scenarios PASS%n", ledgerEnabled);
    }
  }

  private static void verifySingleFullSellAndRebuy(Database db, boolean ledgerEnabled) throws Exception {
    long uid = SERIAL_SEQ.incrementAndGet();
    long goldBefore = readGold(db);
    long saleId = inWriteTx(db, c -> {
      long rowId = insertInvRow(c, OWNER, 0, 0, uid, GEAR_ID, 1);
      long ticket = insertMerchantSaleRow(c, OWNER, VENDOR, uid, GEAR_ID, 1, GEAR_PRICE, 1);
      need(exec(c, "DELETE FROM character_inventory WHERE id=? AND character_id=?", rowId, OWNER) == 1,
          "delete full sell row");
      long afterGold = updateGold(c, OWNER, GEAR_PRICE);
      L080_CustodyTransitionGuard.assertSalePostcondition(c, OWNER, uid, GEAR_ID, 0, true);
      if (ledgerEnabled) {
        var repo = new UnifiedGameLedgerRepository(c, 0xBE87, "l080-sell-" + ticket);
        repo.consume(OWNER, "shop", UnifiedGameLedgerRepository.item(GEAR_ID), uid, 1, 0);
        repo.grant(OWNER, "shop", "GOLD", 0, GEAR_PRICE, afterGold);
      }
      return ticket;
    });
    need(readGold(db) == goldBefore + GEAR_PRICE, "gold after full sell");
    inWriteTx(db, c -> {
      long afterGold = updateGold(c, OWNER, -GEAR_PRICE);
      L080_CustodyTransitionGuard.assertRestoredFromCustody(
          c, CustodyTarget.MERCHANT_SALE, OWNER, saleId, uid, GEAR_ID, 1,
          conn -> insertInvRow(conn, OWNER, 0, 0, uid, GEAR_ID, 1));
      if (ledgerEnabled) {
        var repo = new UnifiedGameLedgerRepository(c, 0xBF00, "l080-rebuy-" + saleId);
        repo.consume(OWNER, "shop", "GOLD", 0, GEAR_PRICE, afterGold);
        repo.grant(OWNER, "shop", UnifiedGameLedgerRepository.item(GEAR_ID), uid, 1, 1);
      }
      return null;
    });
    need(readGold(db) == goldBefore, "gold conserved after full sell + rebuy");
  }

  private static void verifyPartialStackSell(Database db, boolean ledgerEnabled) throws Exception {
    long uid = SERIAL_SEQ.incrementAndGet();
    long goldBefore = readGold(db);
    inWriteTx(db, c -> {
      long rowId = insertInvRow(c, OWNER, 1, 2, uid, POTION_ID, 5);
      long ticket = insertMerchantSaleRow(c, OWNER, VENDOR, uid, POTION_ID, 2, POTION_PRICE * 2, 0);
      need(exec(c, "UPDATE character_inventory SET stack_count=stack_count-2 WHERE id=? AND stack_count>=2", rowId) == 1,
          "partial stack decrement");
      long afterGold = updateGold(c, OWNER, POTION_PRICE * 2);
      L080_CustodyTransitionGuard.assertSalePostcondition(c, OWNER, uid, POTION_ID, 3, true);
      if (ledgerEnabled) {
        var repo = new UnifiedGameLedgerRepository(c, 0xBE87, "l080-partial-" + ticket);
        repo.consume(OWNER, "shop", UnifiedGameLedgerRepository.item(POTION_ID), uid, 2, 3);
        repo.grant(OWNER, "shop", "GOLD", 0, POTION_PRICE * 2, afterGold);
      }
      CustodySnapshot snap = L080_CustodyTransitionGuard.snapshotCustody(c, uid);
      need(snap.inventoryRows() == 1 && snap.merchantSaleFullRows() == 0 && snap.total() == 1,
          "partial sell custody must stay inv=1");
      return null;
    });
    need(readGold(db) == goldBefore + POTION_PRICE * 2, "gold after partial sell");
  }

  private static void verifyBatchSellWired(Database db, boolean ledgerEnabled) throws Exception {
    long uidGear = SERIAL_SEQ.incrementAndGet();
    long uidPotion = SERIAL_SEQ.incrementAndGet();
    long goldBefore = readGold(db);
    inWriteTx(db, c -> {
      long gRow = insertInvRow(c, OWNER, 0, 10, uidGear, GEAR_ID, 1);
      long pRow = insertInvRow(c, OWNER, 1, 10, uidPotion, POTION_ID, 4);
      insertMerchantSaleRow(c, OWNER, VENDOR, uidGear, GEAR_ID, 1, GEAR_PRICE, 1);
      need(exec(c, "DELETE FROM character_inventory WHERE id=?", gRow) == 1, "batch delete gear");
      L080_CustodyTransitionGuard.assertSalePostcondition(c, OWNER, uidGear, GEAR_ID, 0, true);
      insertMerchantSaleRow(c, OWNER, VENDOR, uidPotion, POTION_ID, 2, POTION_PRICE * 2, 0);
      need(exec(c, "UPDATE character_inventory SET stack_count=2 WHERE id=?", pRow) == 1, "batch dec potion");
      L080_CustodyTransitionGuard.assertSalePostcondition(c, OWNER, uidPotion, POTION_ID, 2, true);
      long proceeds = GEAR_PRICE + POTION_PRICE * 2;
      long afterGold = updateGold(c, OWNER, proceeds);
      if (ledgerEnabled) {
        var repo = new UnifiedGameLedgerRepository(c, 0xFA1F, "l080-batch-" + uidGear);
        repo.consume(OWNER, "shop", UnifiedGameLedgerRepository.item(GEAR_ID), uidGear, 1, 0);
        repo.consume(OWNER, "shop", UnifiedGameLedgerRepository.item(POTION_ID), uidPotion, 2, 2);
        repo.grant(OWNER, "shop", "GOLD", 0, proceeds, afterGold);
      }
      return null;
    });
    need(readGold(db) == goldBefore + GEAR_PRICE + POTION_PRICE * 2, "gold after batch sell");
  }

  private static void verifyMerchantVaultSellAndRestore(Database db, boolean ledgerEnabled) throws Exception {
    long uid = SERIAL_SEQ.incrementAndGet();
    long goldBefore = readGold(db);
    long[] ids = inWriteTx(db, c -> {
      long rowId = insertInvRow(c, OWNER, 0, 12, uid, GEAR_ID, 1);
      long vaultTicket = insertSalvageRow(c, OWNER, uid, GEAR_ID, rowId, 12);
      long legacySale = insertMerchantSaleRow(c, OWNER, VENDOR, uid, GEAR_ID, 1, GEAR_PRICE, 1);
      need(exec(c, "DELETE FROM character_inventory WHERE id=?", rowId) == 1, "delete sold vault gear");
      long afterGold = updateGold(c, OWNER, GEAR_PRICE);
      L080_CustodyTransitionGuard.assertInventoryClearedAndMerchantVaultCustody(
          c, OWNER, uid, GEAR_ID, vaultTicket, legacySale);
      if (ledgerEnabled) {
        var repo = new UnifiedGameLedgerRepository(c, 0xBE87, "l080-mvault-sell-" + vaultTicket);
        repo.consume(OWNER, "merchant_recovery", UnifiedGameLedgerRepository.item(GEAR_ID), uid, 1, 0);
        repo.grant(OWNER, "merchant_recovery", "GOLD", 0, GEAR_PRICE, afterGold);
      }
      return new long[] {vaultTicket, legacySale};
    });
    inWriteTx(db, c -> {
      need(exec(c, "DELETE FROM track2_merchant_sale WHERE id=? AND owner=?", ids[1], OWNER) == 1,
          "delete merchant projection");
      long afterGold = updateGold(c, OWNER, -GEAR_PRICE);
      L080_CustodyTransitionGuard.assertRestoredFromCustody(
          c, CustodyTarget.SALVAGE_RECOVERY, OWNER, ids[0], uid, GEAR_ID, 1,
          conn -> insertInvRow(conn, OWNER, 0, 12, uid, GEAR_ID, 1));
      if (ledgerEnabled) {
        var repo = new UnifiedGameLedgerRepository(c, 0xBF00, "l080-mvault-ret-" + ids[0]);
        repo.consume(OWNER, "merchant_recovery", "GOLD", 0, GEAR_PRICE, afterGold);
        repo.grant(OWNER, "merchant_recovery", UnifiedGameLedgerRepository.item(GEAR_ID), uid, 1, 1);
      }
      return null;
    });
    need(readGold(db) == goldBefore, "merchant vault sell + restore gold conserved");
  }

  private static void verifySalvageVaultAndPermanentDisassemble(Database db, boolean ledgerEnabled)
      throws Exception {
    long uidVault = SERIAL_SEQ.incrementAndGet();
    long uidPerm = SERIAL_SEQ.incrementAndGet();
    long goldBefore = readGold(db);
    long ticket = inWriteTx(db, c -> {
      long rowId = insertInvRow(c, OWNER, 0, 14, uidVault, GEAR_ID, 1);
      long tId = insertSalvageRow(c, OWNER, uidVault, GEAR_ID, rowId, 14);
      long afterGold = updateGold(c, OWNER, -SALVAGE_FEE);
      insertInvRow(c, OWNER, 2, 1, SERIAL_SEQ.incrementAndGet(), CRYSTAL_ID, CRYSTAL_YIELD);
      need(exec(c, "DELETE FROM character_inventory WHERE id=?", rowId) == 1, "delete salvage gear");
      L080_CustodyTransitionGuard.assertDisassemblyPostcondition(c, OWNER, uidVault, GEAR_ID, true);
      if (ledgerEnabled) {
        var repo = new UnifiedGameLedgerRepository(c, 0x6F6B, "l080-salvage-" + tId);
        repo.consume(OWNER, "salvage", "GOLD", 0, SALVAGE_FEE, afterGold);
        repo.consume(OWNER, "salvage", UnifiedGameLedgerRepository.item(GEAR_ID), uidVault, 1, 0);
      }
      return tId;
    });
    inWriteTx(db, c -> {
      long afterGold = updateGold(c, OWNER, SALVAGE_FEE);
      need(exec(c, "DELETE FROM character_inventory WHERE character_id=? AND item_id=?", OWNER, CRYSTAL_ID) == 1,
          "return crystal");
      L080_CustodyTransitionGuard.assertRestoredFromCustody(
          c, CustodyTarget.SALVAGE_RECOVERY, OWNER, ticket, uidVault, GEAR_ID, 1,
          conn -> insertInvRow(conn, OWNER, 0, 14, uidVault, GEAR_ID, 1));
      if (ledgerEnabled) {
        var repo = new UnifiedGameLedgerRepository(c, 0x6F6B, "l080-salvage-ret-" + ticket);
        repo.grant(OWNER, "salvage", "GOLD", 0, SALVAGE_FEE, afterGold);
        repo.grant(OWNER, "salvage", UnifiedGameLedgerRepository.item(GEAR_ID), uidVault, 1, 1);
      }
      return null;
    });
    need(readGold(db) == goldBefore, "salvage vault + restore gold conserved");

    inWriteTx(db, c -> {
      long rowId = insertInvRow(c, OWNER, 0, 15, uidPerm, GEAR_ID, 1);
      need(exec(c, "DELETE FROM character_inventory WHERE id=?", rowId) == 1, "perm delete");
      L080_CustodyTransitionGuard.assertDisassemblyPostcondition(c, OWNER, uidPerm, GEAR_ID, false);
      return null;
    });
  }

  private static void verifyConcurrentFourWayAndRestoreRaces(Path workDir, boolean ledgerEnabled)
      throws Exception {
    try (Database db = openMinimalCustodyDb(workDir.resolve("race_" + ledgerEnabled + ".db"), true)) {
      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      try {
        int[] dist = runFourWayRaceRounds(db, pool, ledgerEnabled);
        runConcurrentRebuyRace(db, pool, ledgerEnabled);
        runConcurrentSalvageRestoreRace(db, pool, ledgerEnabled);
        System.out.printf(
            "[RACE ledger=%s] 4-way=%d rounds (sell=%d batch=%d consume=%d disasm=%d), rebuy32=1, salvageRestore32=1, violations=0%n",
            ledgerEnabled, RACE_ROUNDS, dist[0], dist[1], dist[2], dist[3]);
      } finally {
        pool.shutdownNow();
      }
    }
  }

  private static int[] runFourWayRaceRounds(Database db, ExecutorService pool, boolean ledgerEnabled)
      throws Exception {
    int[] totals = new int[4];
    for (int round = 0; round < RACE_ROUNDS; round++) {
      long uid = SERIAL_SEQ.incrementAndGet();
      int slot = round % 40;
      long rowId = inWriteTx(db, c -> insertInvRow(c, OWNER, 0, slot, uid, GEAR_ID, 1));
      long goldBefore = readGold(db);
      long crystalBefore = readItemCount(db, CRYSTAL_ID);
      AtomicInteger sellWins = new AtomicInteger();
      AtomicInteger batchWins = new AtomicInteger();
      AtomicInteger consumeWins = new AtomicInteger();
      AtomicInteger disasmWins = new AtomicInteger();
      CyclicBarrier barrier = new CyclicBarrier(THREADS);
      List<Future<Void>> futures = new ArrayList<>(THREADS);
      for (int t = 0; t < THREADS; t++) {
        int lane = t % 4;
        futures.add(pool.submit(() -> {
          barrier.await();
          executeFourWayLane(db, lane, rowId, uid, slot, ledgerEnabled,
              sellWins, batchWins, consumeWins, disasmWins);
          return null;
        }));
      }
      for (Future<Void> f : futures) {
        f.get();
      }
      int sum = sellWins.get() + batchWins.get() + consumeWins.get() + disasmWins.get();
      need(sum == 1, "4-way race round=" + round + " expected 1 winner, got " + sum);
      verifyFourWayRoundInvariants(db, uid, goldBefore, crystalBefore,
          sellWins.get() + batchWins.get(), consumeWins.get(), disasmWins.get());
      totals[0] += sellWins.get();
      totals[1] += batchWins.get();
      totals[2] += consumeWins.get();
      totals[3] += disasmWins.get();
    }
    return totals;
  }

  private static void executeFourWayLane(
      Database db, int lane, long rowId, long uid, int slot, boolean ledgerEnabled,
      AtomicInteger sellWins, AtomicInteger batchWins, AtomicInteger consumeWins, AtomicInteger disasmWins) {
    try {
      inWriteTx(db, c -> {
        if (lane == 0 || lane == 1) {
          runWiredSellLaneInTx(c, rowId, uid, lane == 1, ledgerEnabled);
          (lane == 0 ? sellWins : batchWins).incrementAndGet();
        } else if (lane == 2) {
          runPermanentConsumeLaneInTx(c, rowId, uid);
          consumeWins.incrementAndGet();
        } else {
          runWiredVaultSalvageLaneInTx(c, rowId, uid, slot, ledgerEnabled);
          disasmWins.incrementAndGet();
        }
        return null;
      });
    } catch (Exception expectedLoss) {
      // Expected contention loss or atomic guard rejection for non-winning lanes.
    }
  }

  private static void runWiredSellLaneInTx(
      Connection c, long rowId, long uid, boolean isBatch, boolean ledgerEnabled) throws SQLException {
    if (exec(c, "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=1", rowId, OWNER) != 1) {
      throw new BusinessRejectionException("Already consumed");
    }
    long ticket = insertMerchantSaleRow(c, OWNER, VENDOR, uid, GEAR_ID, 1, GEAR_PRICE, 1);
    long afterGold = updateGold(c, OWNER, GEAR_PRICE);
    L080_CustodyTransitionGuard.assertSalePostcondition(c, OWNER, uid, GEAR_ID, 0, true);
    if (ledgerEnabled) {
      int opcode = isBatch ? 0xFA1F : 0xBE87;
      var repo = new UnifiedGameLedgerRepository(c, opcode, "race-sell-" + ticket);
      repo.consume(OWNER, "shop", UnifiedGameLedgerRepository.item(GEAR_ID), uid, 1, 0);
      repo.grant(OWNER, "shop", "GOLD", 0, GEAR_PRICE, afterGold);
    }
  }

  private static void runPermanentConsumeLaneInTx(Connection c, long rowId, long uid) throws SQLException {
    if (exec(c, "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=1", rowId, OWNER) != 1) {
      throw new BusinessRejectionException("Already consumed");
    }
    L080_CustodyTransitionGuard.assertInventoryClearedAndZeroCustody(c, OWNER, uid, GEAR_ID);
  }

  private static void runWiredVaultSalvageLaneInTx(
      Connection c, long rowId, long uid, int slot, boolean ledgerEnabled) throws SQLException {
    if (exec(c, "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=1", rowId, OWNER) != 1) {
      throw new BusinessRejectionException("Already consumed");
    }
    long ticket = insertSalvageRow(c, OWNER, uid, GEAR_ID, rowId, slot);
    long afterGold = updateGold(c, OWNER, -SALVAGE_FEE);
    insertInvRow(c, OWNER, 2, (int) (ticket % 10000), SERIAL_SEQ.incrementAndGet(), CRYSTAL_ID, CRYSTAL_YIELD);
    L080_CustodyTransitionGuard.assertDisassemblyPostcondition(c, OWNER, uid, GEAR_ID, true);
    if (ledgerEnabled) {
      var repo = new UnifiedGameLedgerRepository(c, 0x6F6B, "race-salvage-" + ticket);
      repo.consume(OWNER, "salvage", "GOLD", 0, SALVAGE_FEE, afterGold);
      repo.consume(OWNER, "salvage", UnifiedGameLedgerRepository.item(GEAR_ID), uid, 1, 0);
    }
  }

  private static void verifyFourWayRoundInvariants(
      Database db, long uid, long goldBefore, long crystalBefore, int sold, int consumed, int disasmed)
      throws SQLException {
    CustodySnapshot snap = querySnapshot(db, uid);
    need(snap.inventoryRows() == 0, "inv must be 0 after 4-way win");
    if (sold == 1) {
      need(snap.total() == 1 && snap.merchantSaleFullRows() == 1, "sold must leave 1 merchant custody");
      need(readGold(db) == goldBefore + GEAR_PRICE, "sold gold mismatch");
      need(readItemCount(db, CRYSTAL_ID) == crystalBefore, "sold crystal drift");
    } else if (consumed == 1) {
      need(snap.total() == 0, "consume must leave 0 custody");
      need(readGold(db) == goldBefore, "consume gold drift");
      need(readItemCount(db, CRYSTAL_ID) == crystalBefore, "consume crystal drift");
    } else if (disasmed == 1) {
      need(snap.total() == 1 && snap.salvageRecoveryRows() == 1, "disasm must leave 1 salvage custody");
      need(readGold(db) == goldBefore - SALVAGE_FEE, "disasm fee mismatch");
      need(readItemCount(db, CRYSTAL_ID) == crystalBefore + CRYSTAL_YIELD, "disasm crystal mismatch");
    }
  }

  private static void runConcurrentRebuyRace(Database db, ExecutorService pool, boolean ledgerEnabled)
      throws Exception {
    long uid = SERIAL_SEQ.incrementAndGet();
    long saleId = inWriteTx(
        db, c -> insertMerchantSaleRow(c, OWNER, VENDOR, uid, GEAR_ID, 1, GEAR_PRICE, 1));
    long goldBefore = readGold(db);
    AtomicInteger wins = new AtomicInteger();
    runBarrierRace(pool, () -> {
      try {
        inWriteTx(db, c -> {
          long afterGold = updateGold(c, OWNER, -GEAR_PRICE);
          L080_CustodyTransitionGuard.assertRestoredFromCustody(
              c, CustodyTarget.MERCHANT_SALE, OWNER, saleId, uid, GEAR_ID, 1,
              conn -> insertInvRow(conn, OWNER, 0, 30, uid, GEAR_ID, 1));
          if (ledgerEnabled) {
            var repo = new UnifiedGameLedgerRepository(c, 0xBF00, "race-rebuy-" + saleId);
            repo.consume(OWNER, "shop", "GOLD", 0, GEAR_PRICE, afterGold);
            repo.grant(OWNER, "shop", UnifiedGameLedgerRepository.item(GEAR_ID), uid, 1, 1);
          }
          wins.incrementAndGet();
          return null;
        });
      } catch (Exception expectedLoss) {
        // Expected rejection for 31 losing threads.
      }
      return null;
    });
    need(wins.get() == 1, "32T rebuy must succeed once, got " + wins.get());
    need(readGold(db) == goldBefore - GEAR_PRICE, "32T rebuy gold conservation failed");
    CustodySnapshot snap = querySnapshot(db, uid);
    need(snap.inventoryRows() == 1 && snap.externalTotal() == 0 && snap.total() == 1,
        "32T rebuy custody drift");
  }

  private static void runConcurrentSalvageRestoreRace(
      Database db, ExecutorService pool, boolean ledgerEnabled) throws Exception {
    long uid = SERIAL_SEQ.incrementAndGet();
    long crystalSerial = SERIAL_SEQ.incrementAndGet();
    long ticketId = inWriteTx(db, c -> {
      insertInvRow(c, OWNER, 2, 99, crystalSerial, CRYSTAL_ID, CRYSTAL_YIELD);
      return insertSalvageRow(c, OWNER, uid, GEAR_ID, 99001L, 31);
    });
    long goldBefore = readGold(db);
    long crystalBefore = readItemCount(db, CRYSTAL_ID);
    AtomicInteger wins = new AtomicInteger();
    runBarrierRace(pool, () -> {
      try {
        inWriteTx(db, c -> {
          if (exec(c, "DELETE FROM character_inventory WHERE character_id=? AND item_serial=? AND stack_count=?",
              OWNER, crystalSerial, CRYSTAL_YIELD) != 1) {
            throw new BusinessRejectionException("Crystal already returned");
          }
          long afterGold = updateGold(c, OWNER, SALVAGE_FEE);
          L080_CustodyTransitionGuard.assertRestoredFromCustody(
              c, CustodyTarget.SALVAGE_RECOVERY, OWNER, ticketId, uid, GEAR_ID, 1,
              conn -> insertInvRow(conn, OWNER, 0, 31, uid, GEAR_ID, 1));
          if (ledgerEnabled) {
            var repo = new UnifiedGameLedgerRepository(c, 0x6F6B, "race-srestore-" + ticketId);
            repo.grant(OWNER, "salvage", "GOLD", 0, SALVAGE_FEE, afterGold);
            repo.grant(OWNER, "salvage", UnifiedGameLedgerRepository.item(GEAR_ID), uid, 1, 1);
          }
          wins.incrementAndGet();
          return null;
        });
      } catch (Exception expectedLoss) {
        // Expected rejection for 31 losing threads.
      }
      return null;
    });
    need(wins.get() == 1, "32T salvage restore must succeed once, got " + wins.get());
    need(readGold(db) == goldBefore + SALVAGE_FEE, "32T salvage restore fee conservation failed");
    need(readItemCount(db, CRYSTAL_ID) == crystalBefore - CRYSTAL_YIELD,
        "32T salvage restore material conservation failed");
    CustodySnapshot snap = querySnapshot(db, uid);
    need(snap.inventoryRows() == 1 && snap.externalTotal() == 0 && snap.total() == 1,
        "32T salvage restore custody drift");
  }

  private static void runBarrierRace(ExecutorService pool, Callable<Void> worker) throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    List<Future<Void>> futures = new ArrayList<>(THREADS);
    for (int i = 0; i < THREADS; i++) {
      futures.add(pool.submit(() -> {
        barrier.await();
        return worker.call();
      }));
    }
    for (Future<Void> f : futures) {
      f.get();
    }
  }

  private static Database openMinimalCustodyDb(Path dbPath, boolean withExternalTables) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      st.execute("PRAGMA journal_mode=WAL");
      st.execute("PRAGMA busy_timeout=5000");
      st.execute("""
          CREATE TABLE game_character(
            id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0
          )""");
      st.execute("INSERT INTO game_character(id,gold,dia) VALUES(1," + INITIAL_GOLD + ",0)");
      st.execute("""
          CREATE TABLE character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0,
            slot_index INTEGER NOT NULL DEFAULT 0,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            stack_count INTEGER NOT NULL DEFAULT 1,
            equipped INTEGER NOT NULL DEFAULT 0,
            tab INTEGER NOT NULL DEFAULT 0
          )""");
      if (withExternalTables) {
        createExternalCustodyTables(st);
      }
    }
    return db;
  }

  private static void createExternalCustodyTables(Statement st) throws SQLException {
    st.execute("CREATE TABLE economy_auction_escrow(id INTEGER PRIMARY KEY AUTOINCREMENT, item_uid INTEGER NOT NULL)");
    st.execute("CREATE TABLE auction_listings(id INTEGER PRIMARY KEY AUTOINCREMENT, status TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    st.execute("CREATE TABLE mail_attachments(id INTEGER PRIMARY KEY AUTOINCREMENT, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    st.execute("CREATE TABLE trade_escrow_items(id INTEGER PRIMARY KEY AUTOINCREMENT, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
    st.execute("""
        CREATE TABLE p14_salvage_recovery(
          ticket INTEGER PRIMARY KEY AUTOINCREMENT,
          uid INTEGER NOT NULL UNIQUE,
          character_id INTEGER NOT NULL,
          id INTEGER NOT NULL UNIQUE,
          slot_index INTEGER NOT NULL,
          item_serial INTEGER NOT NULL,
          item_serial_hi INTEGER DEFAULT 0,
          item_id TEXT NOT NULL
        )""");
    st.execute("""
        CREATE TABLE track2_merchant_sale(
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          owner INTEGER NOT NULL,
          vendor TEXT NOT NULL,
          sold_for INTEGER NOT NULL,
          was_full INTEGER NOT NULL,
          item_id TEXT NOT NULL,
          amount INTEGER NOT NULL,
          serial_lo INTEGER NOT NULL,
          serial_hi INTEGER DEFAULT 0
        )""");
  }

  private static Database openFullSoloDb(Path dbPath, Path resourceDir, String recipeKey) throws Exception {
    Properties props = new Properties();
    props.setProperty("solo.mode", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db, resourceDir.toString());
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      seedFullSoloSchemaAndCatalog(st, recipeKey);
    }
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resourceDir.toString()));
    return db;
  }

  private static void seedFullSoloSchemaAndCatalog(Statement st, String recipeKey) throws SQLException {
    st.execute("DROP TABLE IF EXISTS character_inventory");
    st.execute("""
        CREATE TABLE character_inventory(
          id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
          slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,
          item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,
          item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,
          grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0,
          stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,
          enhance_level INTEGER NOT NULL DEFAULT 0, created_at TEXT DEFAULT CURRENT_TIMESTAMP,
          option_choice TEXT, expire_time TEXT DEFAULT '', tab INTEGER NOT NULL DEFAULT 0
        )""");
    st.execute("CREATE TABLE IF NOT EXISTS character_equipment(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot TEXT, equip_id INTEGER, instance_id INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status(instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT, Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, Discardable TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT, MaxPossessionLimit INTEGER, MaxStackCount INTEGER, EquipInfo_MaxDurability REAL, src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS DisassemblyOutput(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, ItemId TEXT, QuantityRange TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    st.execute("INSERT INTO ClassInfo VALUES(1,'WARRIOR',1)");
    st.execute("INSERT INTO ShopInfo VALUES(1,1)");
    st.execute("INSERT INTO FixedNpcInfo VALUES(1,'" + VENDOR + "','ShopInfo',1)");
    st.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',2,'ROLE')");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,48,0,'GeneralInfo_CN.xml')");
    st.execute("INSERT INTO ItemInfo VALUES"
        + "(1,'" + GEAR_ID + "'," + GEAR_PRICE + ",'WEAPON','RARE',75,'true','true','EQUIPMENT_TAB','MAIN_WEAPON','true',0,1,100.0,'Item/Weapon.xml','AttackPower','120'),"
        + "(2,'" + CRYSTAL_ID + "',10,'COMMON','LOW',1,'true','true','MATERIAL_TAB','','false',0,9999,100.0,'Item/Material.xml',NULL,NULL),"
        + "(3,'" + BONUS_STONE_ID + "',10,'COMMON','LOW',1,'true','true','MATERIAL_TAB','','false',0,9999,100.0,'Item/Material.xml',NULL,NULL)");
    st.execute("INSERT INTO ItemDisassemblyInfo VALUES(1,'" + recipeKey + "','ItemDisassemblyInfo_CN.xml')");
    st.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + CRYSTAL_ID + "','(3,3)')");
    st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l080-custody','')");
    st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) VALUES(1,1,0,'CustodyHero',1,75," + INITIAL_GOLD + ",0)");
  }

  private static void insertFullGear(Database db, int slot) throws SQLException {
    long serial = SERIAL_SEQ.incrementAndGet();
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) "
                + "VALUES(?,?,?,?,?,?,1,'RARE',100.0,1,0,0,'',0)")) {
      ps.setLong(1, OWNER);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setLong(5, 0L);
      ps.setString(6, GEAR_ID);
      ps.executeUpdate();
    }
  }

  private static long insertInvRow(
      Connection c, long owner, int tab, int slot, long uid, String itemId, int stack) throws SQLException {
    long hi = uid >>> 32;
    long lo = uid & 0xffffffffL;
    try (PreparedStatement ps = c.prepareStatement(
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,stack_count,equipped,tab) VALUES(?,?,?,?,?,?,?,0,?)",
        Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, owner);
      ps.setInt(2, (tab << 16) | slot);
      ps.setInt(3, slot);
      ps.setLong(4, lo);
      ps.setLong(5, hi);
      ps.setString(6, itemId);
      ps.setInt(7, stack);
      ps.setInt(8, tab);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        need(keys.next(), "insertInvRow key");
        return keys.getLong(1);
      }
    }
  }

  private static long insertMerchantSaleRow(
      Connection c, long owner, String vendor, long uid, String itemId, int amount, long soldFor, int wasFull)
      throws SQLException {
    long hi = uid >>> 32;
    long lo = uid & 0xffffffffL;
    try (PreparedStatement ps = c.prepareStatement(
        "INSERT INTO track2_merchant_sale(owner,vendor,sold_for,was_full,item_id,amount,serial_lo,serial_hi) VALUES(?,?,?,?,?,?,?,?)",
        Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, owner);
      ps.setString(2, vendor);
      ps.setLong(3, soldFor);
      ps.setInt(4, wasFull);
      ps.setString(5, itemId);
      ps.setInt(6, amount);
      ps.setLong(7, lo);
      ps.setLong(8, hi);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        need(keys.next(), "insertMerchantSaleRow key");
        return keys.getLong(1);
      }
    }
  }

  private static long insertSalvageRow(
      Connection c, long owner, long uid, String itemId, long origRowId, int slot) throws SQLException {
    long hi = uid >>> 32;
    long lo = uid & 0xffffffffL;
    try (PreparedStatement ps = c.prepareStatement(
        "INSERT INTO p14_salvage_recovery(uid,character_id,id,slot_index,item_serial,item_serial_hi,item_id) VALUES(?,?,?,?,?,?,?)",
        Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, uid);
      ps.setLong(2, owner);
      ps.setLong(3, origRowId);
      ps.setInt(4, slot);
      ps.setLong(5, lo);
      ps.setLong(6, hi);
      ps.setString(7, itemId);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        need(keys.next(), "insertSalvageRow key");
        return keys.getLong(1);
      }
    }
  }

  private static CustodySnapshot querySnapshot(Database db, long uid) throws SQLException {
    try (Connection c = db.open()) {
      return L080_CustodyTransitionGuard.snapshotCustody(c, uid);
    }
  }

  private static long readGold(Database db) throws SQLException {
    return scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER);
  }

  private static long readItemCount(Database db, String itemId) throws SQLException {
    return scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?", OWNER, itemId);
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        need(rs.next(), "empty scalar");
        return rs.getLong(1);
      }
    }
  }

  private static int exec(Connection c, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  @FunctionalInterface
  private interface TxWork<T> {
    T run(Connection c) throws Exception;
  }

  private static <T> T inWriteTx(Database db, TxWork<T> work) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
      try {
        T result = work.run(c);
        st.execute("COMMIT");
        return result;
      } catch (Exception ex) {
        try {
          st.execute("ROLLBACK");
        } catch (SQLException rollbackEx) {
          ex.addSuppressed(rollbackEx);
        }
        throw ex;
      }
    }
  }

  private static long updateGold(Connection c, long owner, long delta) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(
        "UPDATE game_character SET gold = gold + ? WHERE id = ? AND gold + ? >= 0 RETURNING gold")) {
      ps.setLong(1, delta);
      ps.setLong(2, owner);
      ps.setLong(3, delta);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new BusinessRejectionException("Insufficient gold or missing character");
        }
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void expectRejected(ThrowingRunnable action, String message) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + message);
  }

  private static boolean containsMessage(Throwable ex, String needle) {
    Throwable cur = ex;
    while (cur != null) {
      if (cur.getMessage() != null && cur.getMessage().contains(needle)) {
        return true;
      }
      cur = cur.getCause();
    }
    return false;
  }

  private static void setLedgerMode(boolean enabled) {
    System.setProperty("jfzr.ledger.legacyFallback", enabled ? "false" : "true");
    need(UnifiedGameLedgerRepository.enabled() == enabled, "ledger mode toggle failed");
  }

  private static void restoreProp(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  private static Path resolveResourceRoot(String[] args) {
    if (args.length > 0) {
      return Path.of(args[0]).toAbsolutePath().normalize();
    }
    Path candidate = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(candidate.resolve("Common/Script/Formula"))) {
      return candidate;
    }
    return Path.of("../resource-minimal").toAbsolutePath().normalize();
  }

  private static Path prepareResourceDir(Path source, Path target) throws Exception {
    Path formulaDst = target.resolve("Common/Script/Formula");
    Path dbDst = target.resolve("Common/Database");
    Files.createDirectories(formulaDst);
    Files.createDirectories(dbDst);
    for (String script :
        List.of("PriceTable.lua", "GetPrice.lua", "GetDisassembleFee.lua", "GetDisassembleOutputId.lua")) {
      Files.copy(source.resolve("Common/Script/Formula").resolve(script), formulaDst.resolve(script));
    }
    Files.copy(source.resolve("Common/Database/DBList.xml"), dbDst.resolve("DBList.xml"));
    Files.writeString(dbDst.resolve("ItemDisassemblyInfo_CN.xml"), "<ItemDisassemblyInfo/>\n");
    return target;
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
    } catch (Exception ignored) {
      // Best-effort cleanup of temp directory.
    }
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
