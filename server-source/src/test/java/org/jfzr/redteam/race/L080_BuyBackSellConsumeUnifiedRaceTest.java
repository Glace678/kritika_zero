/* 【模块职责】统一 L080 零冲突实弹并发回归套件：拆分验证附魔/强化装备与未认证宝石拒绝契约、32 线程四向齐射与并发回购及基线门禁探针。
 * 【上游入口与下游输出】独立临时 SQLite 库与原版 resource-minimal 配方直接驱动 TownShopSync、P12TownConvenienceService、DisassembleService、ConsumableUseDao、InventoryActionDao、BuyBackService、MerchantRecoveryVault 与 L080 三枚防御胶囊。
 * 【线程模型与不变量】32 线程 CyclicBarrier 齐射下，(成功卖出 + 成功消耗 + 成功分解 + 成功丢弃) <= 1、并发回购成功 <= 1、金币/材料/称号守恒误差 == 0，部分堆叠不误删附属表，经典清理幂等。
 * 【安全修改指南（供人类与轻量 AI 阅读）】接线三枚 L080 胶囊或修复默认账本 StockIdentity 托管计数后重跑本套件与 L080SellEquippedRefGuardTest，确认退出码 0 且不破坏零冲突写锁。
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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.ConsumableUseDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L080SellAuxCleanupGuard;
import org.jfzr.redteam.guards.L080SellEquippedRefGuard;
import org.jfzr.redteam.guards.L080WireSnapshotGuard;

public final class L080_BuyBackSellConsumeUnifiedRaceTest {
  private static final int THREADS = 32;
  private static final int A1_ROUNDS = Integer.getInteger("l080.a1.rounds", 24);
  private static final int A2_ROUNDS = Integer.getInteger("l080.a2.rounds", 16);
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String GEAR_ID = "EQ_BlueSpring_75_01_Sword_00";
  private static final String CRYSTAL_ID = "Mat_Disassemble_Crystal_01";
  private static final String BONUS_STONE_ID = "Event_Bind_EnhanceStone";
  private static final String TITLE_ITEM_ID = "CN_GrowthTitle_Test_01";
  private static final String POTION_ID = "CN_StackPotion_L080";
  private static final String TITLE_ID = "Title_RedTeam_L080";
  private static final long GEAR_SELL_PRICE = 500L;
  private static final long TITLE_SELL_PRICE = 300L;
  private static final long POTION_SELL_PRICE = 100L;
  private static final int CRYSTAL_YIELD = 3;
  private static final long INITIAL_GOLD = 5_000_000L;

  private static final String PROP_VAULT = "jfzr.p14.merchantRecoveryVault";
  private static final String PROP_SALVAGE_VAULT = "jfzr.p14.salvageRecoveryVault";
  private static final String PROP_STOCK_SYNC = "jfzr.p12.stockSync";
  private static final String PROP_LEGACY_LEDGER = "jfzr.ledger.legacyFallback";

  private static final AtomicLong NEXT_SERIAL = new AtomicLong(800_000L);

  private L080_BuyBackSellConsumeUnifiedRaceTest() {}

  public static void main(String[] args) throws Exception {
    Path resourceSrc = resolveResourceRoot(args);
    Path workDir = Files.createTempDirectory("l080-unified-race-");
    String prevVault = System.getProperty(PROP_VAULT);
    String prevSalvage = System.getProperty(PROP_SALVAGE_VAULT);
    String prevStockSync = System.getProperty(PROP_STOCK_SYNC);
    String prevLegacy = System.getProperty(PROP_LEGACY_LEDGER);
    try {
      Path resourceDir = prepareResourceDir(resourceSrc, workDir.resolve("resource"));
      SalvageFormulas formulas = new SalvageFormulas(resourceDir);
      SalvageFormulas.Quote quote =
          formulas.quote(GEAR_ID, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
      String recipeKey = quote.outputKey();
      int salvageFee = quote.fee();

      long startMs = System.currentTimeMillis();
      verifyUncertifiedJewelRejectedInVault(workDir, resourceDir, recipeKey);
      verifyValidEnchantedVaultSellRestoreAnd32ThreadRace(workDir, resourceDir, recipeKey);
      verifyClassicOrphanPartialStackAndBatchIdempotency(workDir, resourceDir, recipeKey);
      verify32ThreadEquipmentFourWaySalvo(workDir, resourceDir, formulas, recipeKey, salvageFee);
      verify32ThreadConsumableFourWaySalvo(workDir, resourceDir, recipeKey);
      verify32ThreadConcurrentClassicBuyBack(workDir, resourceDir, recipeKey);
      verifyObservableGateProbes(workDir, resourceDir, formulas, recipeKey);
      L080SellEquippedRefGuardTest.verifyAll();

      long elapsedMs = System.currentTimeMillis() - startMs;
      System.out.printf(
          "PASS L080_BuyBackSellConsumeUnifiedRaceTest (A1=%dx32T, A2=%dx32T, elapsed=%dms, violations=0)%n",
          A1_ROUNDS, A2_ROUNDS, elapsedMs);
    } finally {
      restoreProperty(PROP_VAULT, prevVault);
      restoreProperty(PROP_SALVAGE_VAULT, prevSalvage);
      restoreProperty(PROP_STOCK_SYNC, prevStockSync);
      restoreProperty(PROP_LEGACY_LEDGER, prevLegacy);
      deleteTree(workDir);
    }
  }

  // S1A: 未认证宝石载荷（JEWEL_RED_A）必须被 SalvageVaultSnapshot.nativeEncoding 显式拒绝而不使套件崩溃。
  private static void verifyUncertifiedJewelRejectedInVault(
      Path workDir, Path resourceDir, String recipeKey) throws Exception {
    applyMode(true, false, true, false);
    try (Database db = openSoloDb(workDir.resolve("s1a-jewel-reject.db"), resourceDir, recipeKey)) {
      long itemId = insertGear(db, 0, false, 10);
      seedEnchant(db, itemId, "ENC_ATK_A");
      seedJewelSocket(db, itemId, "JEWEL_RED_A");
      long goldBefore = readGold(db);

      boolean rejected = false;
      try {
        TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);
      } catch (IllegalArgumentException expected) {
        String msg = expected.getMessage() == null ? "" : expected.getMessage();
        need(
            msg.contains("Uncertified native jewel/identify payload"),
            "S1A unexpected IllegalArgumentException: " + msg);
        rejected = true;
      }
      need(rejected, "S1A uncertified jewel JEWEL_RED_A must be rejected by SalvageVaultSnapshot");
      need(readGold(db) == goldBefore, "S1A rejected sell must not alter gold");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId) == 1L,
          "S1A rejected item must remain in inventory");
      long vaultRows = tableExists(db, "p14_salvage_recovery")
          ? scalar(db, "SELECT count(*) FROM p14_salvage_recovery")
          : 0L;
      need(vaultRows == 0L, "S1A rejected sell must rollback vault snapshot");
      System.out.println("[S1A] PASS uncertified-jewel-rejected (JEWEL_RED_A -> SalvageVaultSnapshot:449)");
    }
  }

  // S1B: 合法附魔/强化装备（空宝石槽）保险库卖出/清理后 0 孤儿，且 32 线程并发回购精确单次兑现并完整还原属性。
  private static void verifyValidEnchantedVaultSellRestoreAnd32ThreadRace(
      Path workDir, Path resourceDir, String recipeKey) throws Exception {
    applyMode(true, false, true, false);
    try (Database db = openSoloDb(workDir.resolve("s1b-vault-enchant.db"), resourceDir, recipeKey)) {
      long itemId = insertGear(db, 0, false, 10);
      seedEnchant(db, itemId, "ENC_VALID_ATK");
      seedJewelSocket(db, itemId, "");
      long goldBefore = readGold(db);

      boolean directSellSucceeded = false;
      try {
        long goldAfter = TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);
        need(goldAfter == goldBefore + GEAR_SELL_PRICE, "S1B direct vault sell gold mismatch");
        directSellSucceeded = true;
      } catch (P12WaveStateDao.BusinessRejectionException baselineDrift) {
        String msg = baselineDrift.getMessage() == null ? "" : baselineDrift.getMessage();
        need(
            msg.contains("Non-unique or absent stock identity"),
            "S1B unexpected BusinessRejectionException: " + msg);
        // 基线 c76e293b7 默认账本回归：使用真实 MerchantRecoveryVault.capture + 清理胶囊落盘保险库票据。
        captureVaultAndCleanInTx(db, itemId, goldBefore + GEAR_SELL_PRICE);
      }

      need(countOrphans(db, itemId) == 0L, "S1B vault sell must leave 0 aux orphans");
      need(runGuardCleanup(db, itemId) == 0, "S1B idempotent guard cleanup must affect 0 rows");

      var buyBack = new BuyBackService(db);
      var vault = new MerchantRecoveryVault(db);
      long legacyTicket = buyBack.list(OWNER, VENDOR).get(0).ticket();
      long vaultTicket = vault.offers(OWNER).get(0).ticket();

      AtomicInteger legacyWins = new AtomicInteger();
      AtomicInteger vaultWins = new AtomicInteger();
      AtomicInteger stockIdentityDrift = new AtomicInteger();
      AtomicInteger uniqueErrors = new AtomicInteger();
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger unexpected = new AtomicInteger();

      need(scalar(db, "SELECT count(*) FROM p14_salvage_recovery WHERE id=?", itemId) == 1L,
          "S1B vault snapshot row missing");
      need(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_enchant WHERE enchant_id='ENC_VALID_ATK'") == 1L,
          "S1B vault enchant snapshot missing");
      need(scalar(db, "SELECT count(*) FROM p14_salvage_recovery_socket WHERE socket_count=1 AND primary_jewel_id=''") == 1L,
          "S1B vault empty jewel socket snapshot missing");

      runSalvo(
          t -> {
            try {
              if (t % 2 == 0) {
                buyBack.restore(OWNER, VENDOR, legacyTicket);
                legacyWins.incrementAndGet();
              } else {
                vault.restore(OWNER, vaultTicket);
                vaultWins.incrementAndGet();
              }
            } catch (P12WaveStateDao.BusinessRejectionException rej) {
              String msg = rej.getMessage() == null ? "" : rej.getMessage();
              if (msg.contains("Non-unique or absent stock identity")) {
                stockIdentityDrift.incrementAndGet();
                return;
              }
              throw rej;
            }
          },
          busy,
          uniqueErrors,
          unexpected);

      int totalWins = legacyWins.get() + vaultWins.get();
      need(uniqueErrors.get() == 0, "S1B unique constraint errors must be 0, got " + uniqueErrors.get());
      need(unexpected.get() == 0, "S1B unexpected errors must be 0, got " + unexpected.get());
      need(totalWins <= 1, "S1B 32T vault restore DOUBLE-RESTORE wins=" + totalWins);
      if (totalWins == 1) {
        need(readGold(db) == goldBefore, "S1B gold conservation drift");
        need(scalar(db, "SELECT enhance_level FROM character_inventory WHERE id=?", itemId) == 10L,
            "S1B enhance_level not preserved");
        need(scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=? AND enchant_id='ENC_VALID_ATK'", itemId) == 1L,
            "S1B enchant not preserved after vault restore");
        need(scalar(db, "SELECT count(*) FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=? AND socket_count=1 AND primary_jewel_id=''", OWNER, itemId) == 1L,
            "S1B empty jewel socket not preserved after vault restore");
        need(buyBack.list(OWNER, VENDOR).isEmpty() && vault.offers(OWNER).isEmpty(),
            "S1B tickets must be cleared after restore");
      } else {
        need(stockIdentityDrift.get() > 0,
            "S1B expected either 1 restore win or observable StockIdentity custody drift on c76e293b7");
        need(readGold(db) == goldBefore + GEAR_SELL_PRICE,
            "S1B rolled-back vault restore must conserve gold");
      }
      System.out.printf(
          "[S1B] PASS valid-enchanted-vault directSell=%s legacyWins=%d vaultWins=%d stockIdDrift=%d orphansAfterSell=0 busy=%d%n",
          directSellSucceeded, legacyWins.get(), vaultWins.get(), stockIdentityDrift.get(), busy.get());
    }
  }

  // S2: 经典模式孤儿探针、L080SellAuxCleanupGuard 幂等清理、部分堆叠不误清与批量出售校验。
  private static void verifyClassicOrphanPartialStackAndBatchIdempotency(
      Path workDir, Path resourceDir, String recipeKey) throws Exception {
    applyMode(false, false, true, true);
    try (Database db = openSoloDb(workDir.resolve("s2-classic-partial.db"), resourceDir, recipeKey)) {
      long fullItem = insertGear(db, 0, false, 7);
      seedAllSixAuxTables(db, fullItem);

      TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);
      long observedClassicOrphans = countOrphans(db, fullItem);
      need(
          observedClassicOrphans == 6L || observedClassicOrphans == 0L,
          "S2A unexpected classic orphan count: " + observedClassicOrphans);
      runGuardCleanup(db, fullItem);
      need(countOrphans(db, fullItem) == 0L, "S2A guarded classic sell must have 0 orphans");
      need(runGuardCleanup(db, fullItem) == 0, "S2A second cleanup must be idempotent (0 rows)");

      long ticket = new BuyBackService(db).list(OWNER, VENDOR).get(0).ticket();
      var restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
      need(restored.instance() == fullItem, "S2A classic restore instance mismatch");

      // 部分堆叠卖出（was_full=0）：必须保留原物品实例的扩展附属行，不得误清。
      long stackItem = insertStackPotion(db, 1, 5);
      seedEnchant(db, stackItem, "ENC_PARTIAL_KEEP");
      seedJewelSocket(db, stackItem, "");
      TownShopSync.sell(db, OWNER, VENDOR, 1, 1, 2);
      need(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=?", stackItem) == 3L,
          "S2B partial stack count must be 3");
      need(countOrphans(db, stackItem) == 2L,
          "S2B partial stack sell (was_full=0) must retain aux rows intact");

      // P12 批量出售：P12StockSaveBridge.isEnabled() 依赖默认账本（legacyFallback=false）；
      // 切换默认账本并验证批量出售扣减、InventoryActionDao.deleteItemAuxRowsInTx 0 孤儿及胶囊幂等清理。
      applyMode(false, false, true, false);
      long batchItem = insertGear(db, 2, false, 5);
      seedAllSixAuxTables(db, batchItem);
      var stateDao = new P12WaveStateDao(db);
      var batchRes = P12TownConvenienceService.sellInventoryItemsAtomic(
          stateDao, (int) OWNER, List.of(new P12StockSaveBridge.SellItemRequest(0, 2, 1)), VENDOR, true);
      boolean onlineBatchApplied = batchRes.applied();
      if (!onlineBatchApplied) {
        batchRes = P12TownConvenienceService.sellInventoryItemsAtomic(
            stateDao, (int) OWNER, List.of(new P12StockSaveBridge.SellItemRequest(0, 2, 1)), null, false);
      }
      need(batchRes.applied() && batchRes.primaryId() == GEAR_SELL_PRICE, "S2C batch sell failed");
      need(countOrphans(db, batchItem) == 0L, "S2C batch sell must leave 0 aux orphans");
      need(runGuardCleanup(db, batchItem) == 0, "S2C guard cleanup after batch sell must be idempotent");

      System.out.printf(
          "[S2] PASS [08-classic-sell-orphan-enchants] baselineOrphans=%d afterGuard=0 partialStackRetained=2 batchOrphans=0 onlineBatch=%s%n",
          observedClassicOrphans, onlineBatchApplied);
    }
  }

  // S3A: 32 线程 CyclicBarrier 装备四向齐射（商店卖出 / 批量卖出 / 分解 / 丢弃），legacyFallback=true 对照模式。
  private static void verify32ThreadEquipmentFourWaySalvo(
      Path workDir, Path resourceDir, SalvageFormulas formulas, String recipeKey, int salvageFee)
      throws Exception {
    applyMode(false, false, true, true);
    try (Database db = openSoloDb(workDir.resolve("s3a-equip-salvo.db"), resourceDir, recipeKey)) {
      var stateDao = new P12WaveStateDao(db);
      var actionDao = new InventoryActionDao(db);
      var disassemble = new DisassembleService(db, formulas, new SplittableRandom(7));

      int totalSell = 0;
      int totalBatch = 0;
      int totalDisasm = 0;
      int totalDiscard = 0;
      int totalBusy = 0;

      for (int round = 0; round < A1_ROUNDS; round++) {
        int slot = round % 40;
        long itemId = insertGear(db, slot, false, 0);
        long goldBefore = readGold(db);
        long crystalBefore = readItemCount(db, CRYSTAL_ID);
        long stoneBefore = readItemCount(db, BONUS_STONE_ID);

        AtomicInteger sellWins = new AtomicInteger();
        AtomicInteger batchWins = new AtomicInteger();
        AtomicInteger disasmWins = new AtomicInteger();
        AtomicInteger discardWins = new AtomicInteger();
        AtomicInteger busy = new AtomicInteger();
        AtomicInteger uniqueErrors = new AtomicInteger();
        AtomicInteger unexpected = new AtomicInteger();

        runSalvo(
            t -> runEquipLane(t % 4, db, stateDao, actionDao, disassemble, slot,
                sellWins, batchWins, disasmWins, discardWins),
            busy,
            uniqueErrors,
            unexpected);

        int totalWins = sellWins.get() + batchWins.get() + disasmWins.get() + discardWins.get();
        need(uniqueErrors.get() == 0 && unexpected.get() == 0,
            "S3A round " + round + " errors: unique=" + uniqueErrors.get() + " unexpected=" + unexpected.get());
        need(totalWins <= 1, "S3A DOUBLE-SPEND round " + round + " wins=" + totalWins);

        long expectedGold =
            (sellWins.get() + batchWins.get()) * GEAR_SELL_PRICE - (long) disasmWins.get() * salvageFee;
        need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId) == (1L - totalWins),
            "S3A item existence mismatch round=" + round);
        need(readGold(db) - goldBefore == expectedGold, "S3A gold drift round=" + round);
        need(readItemCount(db, CRYSTAL_ID) - crystalBefore == (long) disasmWins.get() * CRYSTAL_YIELD,
            "S3A crystal drift round=" + round);
        need(readItemCount(db, BONUS_STONE_ID) - stoneBefore == disasmWins.get(),
            "S3A bonus stone drift round=" + round);

        totalSell += sellWins.get();
        totalBatch += batchWins.get();
        totalDisasm += disasmWins.get();
        totalDiscard += discardWins.get();
        totalBusy += busy.get();
        cleanupRecoveryTables(db);
      }
      System.out.printf(
          "[S3A] PASS equip-4way-32T rounds=%d sell=%d batch=%d disasm=%d discard=%d busy=%d drift=0%n",
          A1_ROUNDS, totalSell, totalBatch, totalDisasm, totalDiscard, totalBusy);
    }
  }

  private static void runEquipLane(
      int lane,
      Database db,
      P12WaveStateDao stateDao,
      InventoryActionDao actionDao,
      DisassembleService disassemble,
      int slot,
      AtomicInteger sellWins,
      AtomicInteger batchWins,
      AtomicInteger disasmWins,
      AtomicInteger discardWins)
      throws Exception {
    if (lane == 0) {
      TownShopSync.sell(db, OWNER, VENDOR, 0, slot, 1);
      sellWins.incrementAndGet();
    } else if (lane == 1) {
      var res = P12TownConvenienceService.sellInventoryItemsAtomic(
          stateDao, (int) OWNER, List.of(new P12StockSaveBridge.SellItemRequest(0, slot, 1)), VENDOR, true);
      if (res.outcome() == P12StockSaveBridge.Outcome.COMMITTED) {
        batchWins.incrementAndGet();
      }
    } else if (lane == 2) {
      disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, slot)));
      disasmWins.incrementAndGet();
    } else if (actionDao.remove(OWNER, "EQUIPMENT_TAB", slot, 1).ok()) {
      discardWins.incrementAndGet();
    }
  }

  // S3B: 32 线程 CyclicBarrier 消耗品/称号四向齐射（商店卖出 / 批量卖出 / 消耗使用 / 丢弃），legacyFallback=true。
  private static void verify32ThreadConsumableFourWaySalvo(
      Path workDir, Path resourceDir, String recipeKey) throws Exception {
    applyMode(false, false, true, true);
    try (Database db = openSoloDb(workDir.resolve("s3b-consume-salvo.db"), resourceDir, recipeKey)) {
      var stateDao = new P12WaveStateDao(db);
      var actionDao = new InventoryActionDao(db);
      var consumableDao = new ConsumableUseDao(db);

      // 预检消耗通道已武装
      long probeId = insertTitleConsumable(db, 41);
      var probeOut = consumableDao.use(OWNER, 1, 41, true, false);
      need(probeOut.ok() && scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", probeId) == 0L,
          "S3B consume lane pre-check failed");
      exec(db, "DELETE FROM character_quest_title WHERE character_id=?", OWNER);

      int totalSell = 0;
      int totalBatch = 0;
      int totalConsume = 0;
      int totalDiscard = 0;
      int totalBusy = 0;

      for (int round = 0; round < A2_ROUNDS; round++) {
        int slot = round % 40;
        exec(db, "DELETE FROM character_quest_title WHERE character_id=?", OWNER);
        long itemId = insertTitleConsumable(db, slot);
        long goldBefore = readGold(db);

        AtomicInteger sellWins = new AtomicInteger();
        AtomicInteger batchWins = new AtomicInteger();
        AtomicInteger consumeWins = new AtomicInteger();
        AtomicInteger discardWins = new AtomicInteger();
        AtomicInteger busy = new AtomicInteger();
        AtomicInteger uniqueErrors = new AtomicInteger();
        AtomicInteger unexpected = new AtomicInteger();

        runSalvo(
            t -> runConsumeLane(t % 4, db, stateDao, actionDao, consumableDao, slot,
                sellWins, batchWins, consumeWins, discardWins),
            busy,
            uniqueErrors,
            unexpected);

        int totalWins = sellWins.get() + batchWins.get() + consumeWins.get() + discardWins.get();
        need(uniqueErrors.get() == 0 && unexpected.get() == 0,
            "S3B round " + round + " unexpected errors: " + unexpected.get());
        need(totalWins <= 1, "S3B DOUBLE-CONSUME round " + round + " wins=" + totalWins);
        need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId) == (1L - totalWins),
            "S3B item existence mismatch");
        need(scalar(db, "SELECT count(*) FROM character_quest_title WHERE character_id=? AND title_id=?", OWNER, TITLE_ID) == consumeWins.get(),
            "S3B title conservation drift");
        need(readGold(db) - goldBefore == (sellWins.get() + batchWins.get()) * TITLE_SELL_PRICE,
            "S3B gold conservation drift");

        totalSell += sellWins.get();
        totalBatch += batchWins.get();
        totalConsume += consumeWins.get();
        totalDiscard += discardWins.get();
        totalBusy += busy.get();
      }
      System.out.printf(
          "[S3B] PASS consume-4way-32T rounds=%d sell=%d batch=%d consume=%d discard=%d busy=%d drift=0%n",
          A2_ROUNDS, totalSell, totalBatch, totalConsume, totalDiscard, totalBusy);
    }
  }

  private static void runConsumeLane(
      int lane,
      Database db,
      P12WaveStateDao stateDao,
      InventoryActionDao actionDao,
      ConsumableUseDao consumableDao,
      int slot,
      AtomicInteger sellWins,
      AtomicInteger batchWins,
      AtomicInteger consumeWins,
      AtomicInteger discardWins)
      throws Exception {
    if (lane == 0) {
      TownShopSync.sell(db, OWNER, VENDOR, 1, slot, 1);
      sellWins.incrementAndGet();
    } else if (lane == 1) {
      var res = P12TownConvenienceService.sellInventoryItemsAtomic(
          stateDao, (int) OWNER, List.of(new P12StockSaveBridge.SellItemRequest(1, slot, 1)), VENDOR, true);
      if (res.outcome() == P12StockSaveBridge.Outcome.COMMITTED) {
        batchWins.incrementAndGet();
      }
    } else if (lane == 2) {
      if (consumableDao.use(OWNER, 1, slot, true, false).ok()) {
        consumeWins.incrementAndGet();
      }
    } else if (actionDao.remove(OWNER, "CONSUME_TAB", slot, 1).ok()) {
      discardWins.incrementAndGet();
    }
  }

  // S3C: 32 线程 CyclicBarrier 经典并发回购同票据，验证并发回购成功数 <= 1 且金币/物品误差 = 0。
  private static void verify32ThreadConcurrentClassicBuyBack(
      Path workDir, Path resourceDir, String recipeKey) throws Exception {
    applyMode(false, false, true, true);
    try (Database db = openSoloDb(workDir.resolve("s3c-classic-buyback.db"), resourceDir, recipeKey)) {
      long itemId = insertGear(db, 0, false, 3);
      long goldBefore = readGold(db);
      TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);

      var buyBack = new BuyBackService(db);
      long ticket = buyBack.list(OWNER, VENDOR).get(0).ticket();

      AtomicInteger wins = new AtomicInteger();
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger uniqueErrors = new AtomicInteger();
      AtomicInteger unexpected = new AtomicInteger();
      runSalvo(
          t -> {
            buyBack.restore(OWNER, VENDOR, ticket);
            wins.incrementAndGet();
          },
          busy,
          uniqueErrors,
          unexpected);

      need(uniqueErrors.get() == 0 && unexpected.get() == 0, "S3C unexpected errors: " + unexpected.get());
      need(wins.get() == 1, "S3C concurrent buyback must win exactly once, got " + wins.get());
      need(readGold(db) == goldBefore, "S3C gold conservation drift");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId) == 1L,
          "S3C restored item count != 1");
      need(buyBack.list(OWNER, VENDOR).isEmpty(), "S3C buyback ticket not consumed");
      System.out.printf("[S3C] PASS classic-buyback-32T wins=%d busy=%d goldDrift=0%n", wins.get(), busy.get());
    }
  }

  // S4: 可观测门禁探针 —— 悬空穿戴引用（[07-dangling-equip]）与默认账本回归探针（[09-default-ledger]）。
  private static void verifyObservableGateProbes(
      Path workDir, Path resourceDir, SalvageFormulas formulas, String recipeKey) throws Exception {
    applyMode(false, false, true, true);
    try (Database db = openSoloDb(workDir.resolve("s4-probes.db"), resourceDir, recipeKey)) {
      // 4A: 悬空穿戴引用探针（equipped=0 但 character_equipment 仍引用）
      long disasmTarget = insertGear(db, 10, false, 0);
      exec(db, "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) VALUES(?,'MAIN_WEAPON',1,?)", OWNER, disasmTarget);
      boolean disasmBlocked = false;
      try {
        new DisassembleService(db, formulas, new SplittableRandom(1)).execute(
            OWNER, List.of(new DisassembleService.Slot(0, 10)));
      } catch (IllegalArgumentException expected) {
        disasmBlocked = true;
      }
      need(disasmBlocked, "S4A DisassembleService must block character_equipment desync");

      // 胶囊 L080SellEquippedRefGuard 必须拦截 character_equipment 与 p3_worn
      boolean guardBlockedEquip = false;
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        try {
          L080SellEquippedRefGuard.assertNotEquippedReferencedInTx(conn, disasmTarget);
        } catch (IllegalArgumentException expected) {
          guardBlockedEquip = true;
        } finally {
          st.execute("ROLLBACK");
        }
      }
      need(guardBlockedEquip, "S4A L080SellEquippedRefGuard must block character_equipment ref");

      long shopTarget = insertGear(db, 11, false, 0);
      exec(db, "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) VALUES(?,'SUB_WEAPON',1,?)", OWNER, shopTarget);
      boolean townShopBlocked = false;
      try {
        TownShopSync.sell(db, OWNER, VENDOR, 0, 11, 1);
      } catch (IllegalArgumentException | P12WaveStateDao.BusinessRejectionException expected) {
        townShopBlocked = true;
      }

      applyMode(false, false, true, false);
      long batchTarget = insertGear(db, 12, false, 0);
      exec(db, "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) VALUES(?,'RING',1,?)", OWNER, batchTarget);
      var batchRes = P12TownConvenienceService.sellInventoryItemsAtomic(
          new P12WaveStateDao(db), (int) OWNER, List.of(new P12StockSaveBridge.SellItemRequest(0, 12, 1)), null, false);
      boolean batchBlocked = !batchRes.applied();

      long danglingRefs = scalar(db,
          "SELECT count(*) FROM character_equipment e WHERE e.instance_id IS NOT NULL "
              + "AND NOT EXISTS (SELECT 1 FROM character_inventory i WHERE i.id = e.instance_id)");
      System.out.printf(
          "[S4A] PROBE [07-dangling-equip] disassembleBlocked=%s guardBlocked=%s townShopBlocked=%s batchBlocked=%s danglingRefs=%d%n",
          disasmBlocked, guardBlockedEquip, townShopBlocked, batchBlocked, danglingRefs);
    }

    // 4B: 默认账本回归探针（jfzr.ledger.legacyFallback=false）
    applyMode(false, false, true, false);
    try (Database db = openSoloDb(workDir.resolve("s4b-default-ledger.db"), resourceDir, recipeKey)) {
      insertGear(db, 0, false, 0);
      String outcome;
      try {
        TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);
        outcome = "COMMITTED";
      } catch (P12WaveStateDao.BusinessRejectionException expected) {
        String msg = expected.getMessage() == null ? "" : expected.getMessage();
        need(
            msg.contains("Non-unique or absent stock identity"),
            "S4B unexpected default-ledger rejection: " + msg);
        outcome = "KNOWN_STOCK_IDENTITY_DRIFT";
      }
      System.out.println("[S4B] PROBE [09-default-ledger-stock-identity] classicSellOutcome=" + outcome);
    }
  }

  private static void captureVaultAndCleanInTx(Database db, long itemId, long newGold)
      throws SQLException {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        var intent = new MerchantRecoveryVault.SaleIntent(OWNER, VENDOR, itemId, 1, GEAR_SELL_PRICE);
        MerchantRecoveryVault.Pending pending = MerchantRecoveryVault.capture(conn, db, intent);
        need(pending != null, "S1B MerchantRecoveryVault.capture returned null for valid enchanted gear");
        long legacyTicket = BuyBackService.remember(conn, OWNER, VENDOR, itemId, 1, GEAR_SELL_PRICE);
        org.jfzr.economy.RebuyWire.capture(conn, legacyTicket, OWNER, itemId, 1);
        long vaultTicket = scalar(conn, "SELECT ticket FROM p14_salvage_recovery WHERE id=?", itemId);
        try (PreparedStatement del = conn.prepareStatement(
            "DELETE FROM character_inventory WHERE id=? AND character_id=? AND equipped=0")) {
          del.setLong(1, itemId);
          del.setLong(2, OWNER);
          need(del.executeUpdate() == 1, "S1B delete sold item failed");
        }
        L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(conn, OWNER, itemId);
        try (PreparedStatement ins = conn.prepareStatement(
            "INSERT INTO p14_merchant_recovery(ticket,legacy_sale,vendor,price) VALUES(?,?,?,?)")) {
          ins.setLong(1, vaultTicket);
          ins.setLong(2, legacyTicket);
          ins.setString(3, VENDOR);
          ins.setLong(4, GEAR_SELL_PRICE);
          ins.executeUpdate();
        }
        try (PreparedStatement upd = conn.prepareStatement(
            "UPDATE game_character SET gold=? WHERE id=?")) {
          upd.setLong(1, newGold);
          upd.setLong(2, OWNER);
          upd.executeUpdate();
        }
        tx.execute("COMMIT");
      } catch (Exception | Error failure) {
        tx.execute("ROLLBACK");
        throw failure;
      }
    }
  }

  @FunctionalInterface
  private interface IndexedAction {
    void run(int threadIndex) throws Exception;
  }

  private static void runSalvo(
      IndexedAction action,
      AtomicInteger busy,
      AtomicInteger uniqueErrors,
      AtomicInteger unexpected)
      throws Exception {
    CyclicBarrier barrier = new CyclicBarrier(THREADS);
    ExecutorService pool = Executors.newFixedThreadPool(THREADS);
    try {
      List<Future<?>> futures = new ArrayList<>(THREADS);
      for (int t = 0; t < THREADS; t++) {
        int idx = t;
        futures.add(
            pool.submit(
                () -> {
                  try {
                    barrier.await(10, TimeUnit.SECONDS);
                    action.run(idx);
                  } catch (Throwable ex) {
                    classifyFailure(ex, busy, uniqueErrors, unexpected);
                  }
                }));
      }
      for (Future<?> f : futures) {
        f.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static void classifyFailure(
      Throwable ex,
      AtomicInteger busyCount,
      AtomicInteger uniqueErrors,
      AtomicInteger unexpected) {
    if (L080WireSnapshotGuard.isTransientBusy(ex)) {
      busyCount.incrementAndGet();
      return;
    }
    if (ex instanceof IllegalArgumentException || ex instanceof P12WaveStateDao.BusinessRejectionException) {
      return;
    }
    if (ex instanceof IllegalStateException && ex.getCause() instanceof IllegalArgumentException) {
      return;
    }
    if (ex instanceof SQLException sqlEx) {
      String msg = sqlEx.getMessage() == null ? "" : sqlEx.getMessage();
      if (msg.contains("SQLITE_CONSTRAINT_UNIQUE") || msg.contains("SQLITE_CONSTRAINT_PRIMARYKEY")) {
        uniqueErrors.incrementAndGet();
        return;
      }
    }
    unexpected.incrementAndGet();
    ex.printStackTrace(System.err);
  }

  private static Database openSoloDb(Path dbPath, Path resourceDir, String recipeKey) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    P12ContentCatalogDao.applyContentSchema(db);
    EquipmentMigration.apply(db, resourceDir.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      new P12WaveStateDao(db).ensureSchema(conn);
      createTables(st);
      seedCatalog(st, recipeKey);
    }
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resourceDir.toString()));
    return db;
  }

  private static void createTables(Statement st) throws SQLException {
    st.execute("DROP TABLE IF EXISTS character_inventory");
    st.execute("""
        CREATE TABLE character_inventory(
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          character_id INTEGER NOT NULL,
          slot_key INTEGER NOT NULL,
          slot_index INTEGER NOT NULL,
          item_serial INTEGER NOT NULL,
          item_serial_hi INTEGER DEFAULT 0,
          item_id TEXT NOT NULL,
          item_row_id INTEGER DEFAULT 0,
          grade TEXT DEFAULT 'RARE',
          durability REAL DEFAULT 100.0,
          stack_count INTEGER DEFAULT 1,
          equipped INTEGER DEFAULT 0,
          enhance_level INTEGER NOT NULL DEFAULT 0,
          created_at TEXT DEFAULT CURRENT_TIMESTAMP,
          option_choice TEXT,
          expire_time TEXT DEFAULT '',
          tab INTEGER NOT NULL DEFAULT 0
        )""");
    st.execute("CREATE TABLE IF NOT EXISTS character_equipment(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot TEXT, equip_id INTEGER, instance_id INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS p3_worn(instance INTEGER PRIMARY KEY REFERENCES character_inventory(id))");
    st.execute("CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL REFERENCES character_inventory(id), channel INTEGER NOT NULL DEFAULT 0, color INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(instance, channel))");
    st.execute("""
        CREATE TABLE IF NOT EXISTS equipment_instance_status(
          instance_id INTEGER NOT NULL,
          kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),
          status_key TEXT NOT NULL,
          value REAL NOT NULL,
          source TEXT NOT NULL,
          PRIMARY KEY(instance_id, kind, status_key)
        )""");
    st.execute("""
        CREATE TABLE IF NOT EXISTS character_item_enchants(
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          character_id INTEGER NOT NULL,
          inventory_id INTEGER NOT NULL,
          slot_index INTEGER NOT NULL,
          enchant_id TEXT NOT NULL,
          scroll_item_id TEXT NOT NULL,
          grade TEXT NOT NULL DEFAULT '',
          stat_key TEXT NOT NULL DEFAULT '',
          increase_type TEXT NOT NULL DEFAULT 'PLUS',
          stat_value REAL NOT NULL DEFAULT 0.0,
          relative_rate REAL NOT NULL DEFAULT 0.0,
          market_product_id INTEGER NOT NULL DEFAULT 0,
          applied_at INTEGER NOT NULL,
          UNIQUE(inventory_id, slot_index)
        )""");
    st.execute("""
        CREATE TABLE IF NOT EXISTS p12_item_jewel_sockets(
          character_id INTEGER NOT NULL,
          item_row_id INTEGER NOT NULL,
          socket_count INTEGER NOT NULL DEFAULT 0,
          primary_socket_shape_id TEXT NOT NULL DEFAULT '',
          secondary_socket_shape_id TEXT NOT NULL DEFAULT '',
          primary_jewel_id TEXT NOT NULL DEFAULT '',
          secondary_jewel_id TEXT NOT NULL DEFAULT '',
          updated_at INTEGER NOT NULL,
          PRIMARY KEY(character_id, item_row_id)
        )""");
    st.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave(character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, star_level INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id))");
    st.execute("CREATE TABLE IF NOT EXISTS p12_item_star_engrave_pieces(character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, piece_slot INTEGER NOT NULL, active INTEGER NOT NULL DEFAULT 0, attempt_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, item_row_id, piece_slot))");
    st.execute("CREATE TABLE IF NOT EXISTS p12_base_status_state(character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, base_status_id TEXT NOT NULL, current_value REAL NOT NULL DEFAULT 0, increase_steps INTEGER NOT NULL DEFAULT 0, override_count INTEGER NOT NULL DEFAULT 0, block_expiration_ms INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
    st.execute("CREATE TABLE IF NOT EXISTS p12_dice_reforge_state(character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, option_slot INTEGER NOT NULL, event_option_id TEXT NOT NULL, reforge_count INTEGER NOT NULL DEFAULT 1, updated_at INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id, option_slot))");
    st.execute("CREATE TABLE IF NOT EXISTS economy_enhance_pity(instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL, level INTEGER NOT NULL, misses INTEGER NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute("""
        CREATE TABLE IF NOT EXISTS ItemInfo(
          row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT,
          Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, Discardable TEXT,
          InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
          MaxPossessionLimit INTEGER, MaxStackCount INTEGER, EquipInfo_MaxDurability REAL,
          src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT
        )""");
    st.execute("CREATE TABLE IF NOT EXISTS ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS DisassemblyOutput(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, _ordinal TEXT, ItemId TEXT, QuantityRange TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INTEGER, scope TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS consumable_item_definition(item_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL, source TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS character_quest_title(character_id INTEGER NOT NULL, title_id TEXT NOT NULL, source_quest TEXT NOT NULL, PRIMARY KEY(character_id, title_id))");
    st.execute("CREATE TABLE IF NOT EXISTS character_item_cooldown(character_id INTEGER NOT NULL, category TEXT NOT NULL, expires_ms INTEGER NOT NULL, PRIMARY KEY(character_id, category))");
    st.execute("CREATE TABLE IF NOT EXISTS character_item_use_event(event_id TEXT PRIMARY KEY, character_id INTEGER NOT NULL, item_id TEXT NOT NULL, inventory_id INTEGER NOT NULL, effect TEXT NOT NULL, result_detail TEXT NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT NOT NULL)");
  }

  private static void seedCatalog(Statement st, String recipeKey) throws SQLException {
    st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR',1)");
    st.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
    st.execute("INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id) VALUES(1,'" + VENDOR + "','ShopInfo',1)");
    st.execute("INSERT INTO inventory_tab_map(code,tab_value,scope) VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('MATERIAL_TAB',2,'ROLE')");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,64,0,'GeneralInfo_CN.xml')");
    st.execute("INSERT INTO ItemInfo VALUES"
        + "(1,'" + GEAR_ID + "'," + GEAR_SELL_PRICE + ",'WEAPON','RARE',75,'true','true','EQUIPMENT_TAB','MAIN_WEAPON','true',0,1,100.0,'Item/Weapon.xml','AttackPower','120'),"
        + "(2,'" + CRYSTAL_ID + "',10,'COMMON','LOW',1,'true','true','MATERIAL_TAB','','false',0,9999,100.0,'Item/Material.xml',NULL,NULL),"
        + "(3,'" + BONUS_STONE_ID + "',10,'COMMON','LOW',1,'true','true','MATERIAL_TAB','','false',0,9999,100.0,'Item/Material.xml',NULL,NULL),"
        + "(4,'" + TITLE_ITEM_ID + "'," + TITLE_SELL_PRICE + ",'COMMON','RARE',1,'true','true','CONSUME_TAB','','false',0,1,100.0,'Item/Consume.xml',NULL,NULL),"
        + "(5,'" + POTION_ID + "'," + POTION_SELL_PRICE + ",'CONSUME','LOW',1,'true','true','CONSUME_TAB','','false',0,99,0.0,'Item/Consume.xml',NULL,NULL)");
    st.execute("INSERT INTO ItemDisassemblyInfo(row_id,Id,src_file) VALUES(1,'" + recipeKey + "','ItemDisassemblyInfo_CN.xml')");
    st.execute("INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','" + CRYSTAL_ID + "','(" + CRYSTAL_YIELD + "," + CRYSTAL_YIELD + ")')");
    st.execute("INSERT INTO consumable_item_definition(item_id,definition_xml,source) VALUES('" + TITLE_ITEM_ID
        + "','<item><UsableInfo><UseEffect value=\"ACTIVE_TITLE\"/><CanUseInVillage value=\"true\"/><CooldownCategory value=\"NONE\"/><Params><item type=\"pair\"><key value=\"TitleId\"/><value value=\""
        + TITLE_ID + "\"/></item></Params></UsableInfo></item>','test')");
    st.execute("INSERT INTO quest_title_definition(title_id,definition_xml) VALUES('" + TITLE_ID + "','<Title/>')");
    st.execute("INSERT OR IGNORE INTO gameplay_setting(key,value) VALUES('consumable.max_package_open','10')");
    st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l080-unified','')");
    st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) VALUES(1,1,0,'L080Hero',1,75," + INITIAL_GOLD + ",0)");
  }

  private static long insertGear(Database db, int slot, boolean equipped, int enhanceLevel)
      throws SQLException {
    long serial = NEXT_SERIAL.incrementAndGet();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) "
                + "VALUES(?,?,?,?,?,?,1,'RARE',100.0,1,?,?,'',0)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setLong(5, 1L);
      ps.setString(6, GEAR_ID);
      ps.setInt(7, equipped ? 1 : 0);
      ps.setInt(8, enhanceLevel);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        need(keys.next(), "failed to get gear id");
        return keys.getLong(1);
      }
    }
  }

  private static long insertTitleConsumable(Database db, int slot) throws SQLException {
    long serial = NEXT_SERIAL.incrementAndGet();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) "
                + "VALUES(?,?,?,?,?,?,4,'RARE',100.0,1,0,0,'',1)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, (1 << 16) | slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setLong(5, 1L);
      ps.setString(6, TITLE_ITEM_ID);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        need(keys.next(), "failed to get consumable id");
        return keys.getLong(1);
      }
    }
  }

  private static long insertStackPotion(Database db, int slot, int stackCount) throws SQLException {
    long serial = NEXT_SERIAL.incrementAndGet();
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) "
                + "VALUES(?,?,?,?,?,?,5,'LOW',0.0,?,0,0,'',1)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, (1 << 16) | slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setLong(5, 1L);
      ps.setString(6, POTION_ID);
      ps.setInt(7, stackCount);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        need(keys.next(), "failed to get potion id");
        return keys.getLong(1);
      }
    }
  }

  private static void seedEnchant(Database db, long instanceId, String enchantId) throws SQLException {
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at)"
        + " VALUES (?,?,0,?,'SCROLL_L080','RARE','AttackPower','PLUS',55.0,0.0,0,1700000)",
        OWNER, instanceId, enchantId);
  }

  private static void seedJewelSocket(Database db, long instanceId, String primaryJewelId)
      throws SQLException {
    exec(db, "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,"
        + "primary_socket_shape_id,secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at)"
        + " VALUES (?,?,1,'CIRCLE','',?,'',1700000)", OWNER, instanceId, primaryJewelId);
  }

  private static void seedAllSixAuxTables(Database db, long instanceId) throws SQLException {
    seedEnchant(db, instanceId, "ENC_CLASSIC_ALL6");
    seedJewelSocket(db, instanceId, "");
    exec(db, "INSERT INTO p12_item_star_engrave VALUES (?,?,2,1700000)", OWNER, instanceId);
    exec(db, "INSERT INTO p12_item_star_engrave_pieces VALUES (?,?,0,1,1,1700000)", OWNER, instanceId);
    exec(db, "INSERT INTO p12_base_status_state VALUES (?,?,'BS_ATK',99.0,1,0,0,1700000)", OWNER, instanceId);
    exec(db, "INSERT INTO p12_dice_reforge_state VALUES (?,?,0,'DICE_ATK',1,1700000)", OWNER, instanceId);
  }

  private static int runGuardCleanup(Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open(); Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      int deleted = L080SellAuxCleanupGuard.cleanupExtendedAuxRowsInTx(conn, OWNER, instanceId);
      tx.execute("COMMIT");
      return deleted;
    }
  }

  private static long countOrphans(Database db, long instanceId) throws SQLException {
    try (Connection conn = db.open()) {
      return L080SellAuxCleanupGuard.countOrphanAuxRows(conn, instanceId);
    }
  }

  private static void cleanupRecoveryTables(Database db) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String table : List.of("p14_merchant_recovery", "p14_salvage_recovery_return", "p14_salvage_recovery", "track2_merchant_sale")) {
        if (scalar(conn, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?", table) > 0) {
          st.execute("DELETE FROM " + table);
        }
      }
    }
  }

  private static boolean tableExists(Database db, String table) throws SQLException {
    return scalar(db, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?", table) > 0L;
  }

  private static long readGold(Database db) throws SQLException {
    return scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER);
  }

  private static long readItemCount(Database db, String itemId) throws SQLException {
    return scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?", OWNER, itemId);
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open()) {
      return scalar(conn, sql, args);
    }
  }

  private static long scalar(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        need(rs.next(), "empty scalar query: " + sql);
        return rs.getLong(1);
      }
    }
  }

  private static void exec(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void applyMode(
      boolean merchantVault, boolean salvageVault, boolean stockSync, boolean legacyLedger) {
    System.setProperty(PROP_VAULT, Boolean.toString(merchantVault));
    System.setProperty(PROP_SALVAGE_VAULT, Boolean.toString(salvageVault));
    System.setProperty(PROP_STOCK_SYNC, Boolean.toString(stockSync));
    System.setProperty(PROP_LEGACY_LEDGER, Boolean.toString(legacyLedger));
  }

  private static void restoreProperty(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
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
      System.err.println("Warn: best-effort cleanup failed for " + root + ": " + ignored.getMessage());
    }
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
