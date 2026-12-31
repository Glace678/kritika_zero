/* 【模块职责】固化 32 线程同 UID 四向齐射红队回归套件，覆盖装备/消耗品终结竞态、经典与保险库回购、分解恢复、冷缓存卖出及附魔穿戴边界。
 * 【上游入口与下游输出】独立临时 SQLite 库与 resource-minimal 配方直接驱动 TownShopSync、P12TownConvenienceService、DisassembleService、ConsumableUseDao、InventoryActionDao、BuyBackService、MerchantRecoveryVault 与 SalvageRecoveryVault。
 * 【线程模型与不变量】32 线程 CyclicBarrier 齐射下，单 UID 净终结次数 <= 1、同回购槽并发成功 <= 1、金币/材料/称号守恒误差 == 0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改经济、背包、消耗品或分解逻辑后运行本套件验证 0 双花与 0 锁死。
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
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.economy.SalvageFormulas;
import org.jfzr.economy.SalvageRecoveryVault;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.redteam.guards.L080WireSnapshotGuard;

public final class BuyBackSellConsumeRaceTest_PR1266 {
  private static final int THREADS = 32;
  private static final int A1_ROUNDS = Integer.getInteger("l080.a1.rounds", 120);
  private static final int A2_ROUNDS = Integer.getInteger("l080.a2.rounds", 32);
  private static final long OWNER = 1L;
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String OTHER_VENDOR = "Ep02VillageMerchant_Other";
  private static final String GEAR_ID = "EQ_BlueSpring_75_01_Sword_00";
  private static final String CRYSTAL_ID = "Mat_Disassemble_Crystal_01";
  private static final String BONUS_STONE_ID = "Event_Bind_EnhanceStone";
  private static final String TITLE_ITEM_ID = "CN_GrowthTitle_Test_01";
  private static final String TITLE_ID = "Title_RedTeam_L080";
  private static final long GEAR_SELL_PRICE = 500L;
  private static final long TITLE_SELL_PRICE = 300L;
  private static final int CRYSTAL_YIELD = 3;
  private static final long INITIAL_GOLD = 5_000_000L;

  private static final AtomicLong NEXT_SERIAL = new AtomicLong(500_000L);

  private BuyBackSellConsumeRaceTest_PR1266() {}

  public static void main(String[] args) throws Exception {
    System.setProperty("jfzr.p14.merchantRecoveryVault", "true");
    System.setProperty("jfzr.p14.salvageRecoveryVault", "true");
    System.setProperty("jfzr.p12.stockSync", "true");

    Path resourceSrc = resolveResourceRoot(args);
    Path workDir = Files.createTempDirectory("l080-redteam-race-");
    try {
      Path resourceDir = prepareResourceDir(resourceSrc, workDir.resolve("resource"));
      SalvageFormulas formulas = new SalvageFormulas(resourceDir);
      SalvageFormulas.Quote quote =
          formulas.quote(GEAR_ID, 75, "RARE", "EQUIPMENT_TAB", "MAIN_WEAPON", new SplittableRandom(0));
      String recipeKey = quote.outputKey();
      int salvageFee = quote.fee();

      long startMs = System.currentTimeMillis();
      runScenarioA1(workDir, resourceDir, formulas, recipeKey, salvageFee);
      runScenarioA2(workDir, resourceDir, recipeKey);
      runScenarioB1(workDir, resourceDir, recipeKey);
      runScenarioB2(workDir, resourceDir, recipeKey);
      runScenarioC(workDir, resourceDir, formulas, recipeKey, salvageFee);
      runScenarioD(workDir, resourceDir, recipeKey);
      runScenarioE(workDir, resourceDir, recipeKey);
      runScenarioE3(workDir, resourceDir, recipeKey);
      runScenarioF(workDir, resourceDir, formulas, recipeKey, salvageFee);
      runScenarioG(workDir, resourceDir, formulas, recipeKey, salvageFee);
      long elapsedMs = System.currentTimeMillis() - startMs;

      System.out.printf(
          "PASS BuyBackSellConsumeRaceTest all 10 scenarios (A1=%d rounds x 32T, A2=%d rounds x 32T, elapsed=%dms, violations=0)%n",
          A1_ROUNDS, A2_ROUNDS, elapsedMs);
    } finally {
      deleteTree(workDir);
    }
  }

  // Scenario A1: 装备四向齐射 (TownShopSync.sell + P12 batch sell + Disassemble + Discard)
  private static void runScenarioA1(
      Path workDir, Path resourceDir, SalvageFormulas formulas, String recipeKey, int salvageFee)
      throws Exception {
    try (Database db = openSoloDb(workDir.resolve("a1.db"), resourceDir, recipeKey)) {
      var stateDao = new P12WaveStateDao(db);
      var actionDao = new InventoryActionDao(db);
      var disassemble = new DisassembleService(db, formulas, new SplittableRandom(7));

      int totalSell = 0;
      int totalBatch = 0;
      int totalDisasm = 0;
      int totalDiscard = 0;
      int totalBusy = 0;

      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      try {
        for (int round = 0; round < A1_ROUNDS; round++) {
          int slot = round % 40;
          long itemId = insertGear(db, slot, false);
          long goldBefore = readGold(db);
          long crystalBefore = readItemCount(db, CRYSTAL_ID);
          long stoneBefore = readItemCount(db, BONUS_STONE_ID);

          AtomicInteger sellWins = new AtomicInteger();
          AtomicInteger batchWins = new AtomicInteger();
          AtomicInteger disasmWins = new AtomicInteger();
          AtomicInteger discardWins = new AtomicInteger();
          AtomicInteger busyCount = new AtomicInteger();
          AtomicInteger unexpected = new AtomicInteger();
          CyclicBarrier barrier = new CyclicBarrier(THREADS);

          List<Future<?>> futures = new ArrayList<>(THREADS);
          for (int t = 0; t < THREADS; t++) {
            int lane = t % 4;
            futures.add(
                pool.submit(
                    () -> {
                      try {
                        barrier.await(10, TimeUnit.SECONDS);
                        if (lane == 0) {
                          TownShopSync.sell(db, OWNER, VENDOR, 0, slot, 1);
                          sellWins.incrementAndGet();
                        } else if (lane == 1) {
                          var res =
                              P12TownConvenienceService.sellInventoryItemsAtomic(
                                  stateDao,
                                  (int) OWNER,
                                  List.of(new P12StockSaveBridge.SellItemRequest(0, slot, 1)),
                                  VENDOR,
                                  true);
                          if (res.outcome() == P12StockSaveBridge.Outcome.COMMITTED) {
                            batchWins.incrementAndGet();
                          }
                        } else if (lane == 2) {
                          disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, slot)));
                          disasmWins.incrementAndGet();
                        } else {
                          var rem = actionDao.remove(OWNER, "EQUIPMENT_TAB", slot, 1);
                          if (rem.ok()) {
                            discardWins.incrementAndGet();
                          }
                        }
                      } catch (Throwable ex) {
                        classifySalvoFailure(ex, busyCount, unexpected);
                      }
                    }));
          }
          awaitAll(futures);

          int totalWins = sellWins.get() + batchWins.get() + disasmWins.get() + discardWins.get();
          need(unexpected.get() == 0, "A1 round " + round + " had unexpected errors: " + unexpected.get());
          need(totalWins <= 1, "A1 DOUBLE-SPEND round " + round + " wins=" + totalWins);

          long goldDelta = readGold(db) - goldBefore;
          long crystalDelta = readItemCount(db, CRYSTAL_ID) - crystalBefore;
          long stoneDelta = readItemCount(db, BONUS_STONE_ID) - stoneBefore;
          long remaining = scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId);

          long expectedGold =
              (sellWins.get() + batchWins.get()) * GEAR_SELL_PRICE - (long) disasmWins.get() * salvageFee;
          long expectedCrystal = (long) disasmWins.get() * CRYSTAL_YIELD;
          long expectedStone = disasmWins.get();

          need(remaining == (1 - totalWins), "A1 round " + round + " item existence mismatch");
          need(goldDelta == expectedGold, "A1 gold conservation drift: " + goldDelta + " vs " + expectedGold);
          need(crystalDelta == expectedCrystal, "A1 crystal conservation drift: " + crystalDelta);
          need(stoneDelta == expectedStone, "A1 bonus stone conservation drift: " + stoneDelta);

          totalSell += sellWins.get();
          totalBatch += batchWins.get();
          totalDisasm += disasmWins.get();
          totalDiscard += discardWins.get();
          totalBusy += busyCount.get();
          cleanupRecoveryTables(db);
        }
      } finally {
        pool.shutdownNow();
      }
      System.out.printf(
          "[A1] PASS rounds=%d sell=%d batch=%d disasm=%d discard=%d busy=%d violations=0%n",
          A1_ROUNDS, totalSell, totalBatch, totalDisasm, totalDiscard, totalBusy);
    }
  }

  // Scenario A2: 消耗品/称号四向齐射 (TownShopSync.sell + P12 batch sell + ConsumableUseDao.use + Discard)
  private static void runScenarioA2(Path workDir, Path resourceDir, String recipeKey) throws Exception {
    try (Database db = openSoloDb(workDir.resolve("a2.db"), resourceDir, recipeKey)) {
      var stateDao = new P12WaveStateDao(db);
      var actionDao = new InventoryActionDao(db);
      var consumableDao = new ConsumableUseDao(db);

      // Sanity check: confirm the consume lane is genuinely armed and grants the title in isolation.
      long probeId = insertTitleConsumable(db, 41);
      var probeOut = consumableDao.use(OWNER, 1, 41, true, false);
      need(probeOut.ok(), "A2 consume lane not armed: " + probeOut.code() + " " + probeOut.detail());
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", probeId) == 0, "A2 probe item not consumed");
      need(scalar(db, "SELECT count(*) FROM character_quest_title WHERE character_id=? AND title_id=?", OWNER, TITLE_ID) == 1, "A2 probe title not granted");
      exec(db, "DELETE FROM character_quest_title WHERE character_id=?", OWNER);

      int totalSell = 0;
      int totalBatch = 0;
      int totalConsume = 0;
      int totalDiscard = 0;
      int totalBusy = 0;

      ExecutorService pool = Executors.newFixedThreadPool(THREADS);
      try {
        for (int round = 0; round < A2_ROUNDS; round++) {
          int slot = round % 40;
          exec(db, "DELETE FROM character_quest_title WHERE character_id=?", OWNER);
          long itemId = insertTitleConsumable(db, slot);
          long goldBefore = readGold(db);

          AtomicInteger sellWins = new AtomicInteger();
          AtomicInteger batchWins = new AtomicInteger();
          AtomicInteger consumeWins = new AtomicInteger();
          AtomicInteger discardWins = new AtomicInteger();
          AtomicInteger busyCount = new AtomicInteger();
          AtomicInteger unexpected = new AtomicInteger();
          CyclicBarrier barrier = new CyclicBarrier(THREADS);

          List<Future<?>> futures = new ArrayList<>(THREADS);
          for (int t = 0; t < THREADS; t++) {
            int lane = t % 4;
            futures.add(
                pool.submit(
                    () -> {
                      try {
                        barrier.await(10, TimeUnit.SECONDS);
                        if (lane == 0) {
                          TownShopSync.sell(db, OWNER, VENDOR, 1, slot, 1);
                          sellWins.incrementAndGet();
                        } else if (lane == 1) {
                          var res =
                              P12TownConvenienceService.sellInventoryItemsAtomic(
                                  stateDao,
                                  (int) OWNER,
                                  List.of(new P12StockSaveBridge.SellItemRequest(1, slot, 1)),
                                  VENDOR,
                                  true);
                          if (res.outcome() == P12StockSaveBridge.Outcome.COMMITTED) {
                            batchWins.incrementAndGet();
                          }
                        } else if (lane == 2) {
                          var out = consumableDao.use(OWNER, 1, slot, true, false);
                          if (out.ok()) {
                            consumeWins.incrementAndGet();
                          }
                        } else {
                          var rem = actionDao.remove(OWNER, "CONSUME_TAB", slot, 1);
                          if (rem.ok()) {
                            discardWins.incrementAndGet();
                          }
                        }
                      } catch (Throwable ex) {
                        classifySalvoFailure(ex, busyCount, unexpected);
                      }
                    }));
          }
          awaitAll(futures);

          int totalWins = sellWins.get() + batchWins.get() + consumeWins.get() + discardWins.get();
          need(unexpected.get() == 0, "A2 round " + round + " unexpected errors: " + unexpected.get());
          need(totalWins <= 1, "A2 DOUBLE-CONSUME round " + round + " wins=" + totalWins);

          long goldDelta = readGold(db) - goldBefore;
          long titles = scalar(db, "SELECT count(*) FROM character_quest_title WHERE character_id=? AND title_id=?", OWNER, TITLE_ID);
          long remaining = scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId);

          need(remaining == (1 - totalWins), "A2 item existence mismatch");
          need(titles == consumeWins.get(), "A2 title conservation drift: titles=" + titles + " consumeWins=" + consumeWins.get());
          need(goldDelta == (sellWins.get() + batchWins.get()) * TITLE_SELL_PRICE, "A2 gold conservation drift");

          totalSell += sellWins.get();
          totalBatch += batchWins.get();
          totalConsume += consumeWins.get();
          totalDiscard += discardWins.get();
          totalBusy += busyCount.get();
        }
      } finally {
        pool.shutdownNow();
      }
      System.out.printf(
          "[A2] PASS rounds=%d sell=%d batch=%d consume=%d discard=%d busy=%d violations=0%n",
          A2_ROUNDS, totalSell, totalBatch, totalConsume, totalDiscard, totalBusy);
    }
  }

  // Scenario B1: 经典回购 32 线程并发买回同一票据
  private static void runScenarioB1(Path workDir, Path resourceDir, String recipeKey) throws Exception {
    try (Database db = openVanillaDb(workDir.resolve("b1.db"), resourceDir, recipeKey)) {
      long itemId = insertGear(db, 0, false);
      long goldBefore = readGold(db);
      TownShopSync.sell(db, OWNER, VENDOR, 0, 0, 1);

      var buyBack = new BuyBackService(db);
      long ticket = buyBack.list(OWNER, VENDOR).get(0).ticket();

      AtomicInteger wins = new AtomicInteger();
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger unexpected = new AtomicInteger();
      runSalvo(
          t -> {
            buyBack.restore(OWNER, VENDOR, ticket);
            wins.incrementAndGet();
          },
          busy,
          unexpected);

      need(unexpected.get() == 0, "B1 unexpected errors: " + unexpected.get());
      need(wins.get() == 1, "B1 expected exactly 1 buyback win, got " + wins.get());
      need(readGold(db) == goldBefore, "B1 gold not conserved");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId) == 1, "B1 item count != 1");
      need(buyBack.list(OWNER, VENDOR).isEmpty(), "B1 ticket must be consumed");
      System.out.printf("[B1] PASS classic-buyback wins=%d busy=%d goldConserved=true%n", wins.get(), busy.get());
    }
  }

  // Scenario B2: 商人保险库并发回购 (16T MerchantRecoveryVault.restore vs 16T BuyBackService.restore)
  private static void runScenarioB2(Path workDir, Path resourceDir, String recipeKey) throws Exception {
    try (Database db = openSoloDb(workDir.resolve("b2.db"), resourceDir, recipeKey)) {
      long itemId = insertGear(db, 1, false);
      long goldBefore = readGold(db);
      TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1);

      var buyBack = new BuyBackService(db);
      var vault = new MerchantRecoveryVault(db);
      long legacyTicket = buyBack.list(OWNER, VENDOR).get(0).ticket();
      long vaultTicket = vault.offers(OWNER).get(0).ticket();

      AtomicInteger legacyWins = new AtomicInteger();
      AtomicInteger vaultWins = new AtomicInteger();
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger unexpected = new AtomicInteger();
      runSalvo(
          t -> {
            if (t % 2 == 0) {
              buyBack.restore(OWNER, VENDOR, legacyTicket);
              legacyWins.incrementAndGet();
            } else {
              vault.restore(OWNER, vaultTicket);
              vaultWins.incrementAndGet();
            }
          },
          busy,
          unexpected);

      int totalWins = legacyWins.get() + vaultWins.get();
      need(unexpected.get() == 0, "B2 unexpected errors: " + unexpected.get());
      need(totalWins == 1, "B2 DOUBLE-RESTORE wins=" + totalWins);
      need(readGold(db) == goldBefore, "B2 gold not conserved");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId) == 1, "B2 item count != 1");
      need(buyBack.list(OWNER, VENDOR).isEmpty(), "B2 legacy ticket must be cleared");
      need(vault.offers(OWNER).isEmpty(), "B2 vault ticket must be cleared");
      System.out.printf(
          "[B2] PASS vault-vs-legacy-buyback legacyWins=%d vaultWins=%d busy=%d%n",
          legacyWins.get(), vaultWins.get(), busy.get());
    }
  }

  // Scenario C: 分解保险库 32 线程并发恢复 + 金币/材料守恒
  private static void runScenarioC(
      Path workDir, Path resourceDir, SalvageFormulas formulas, String recipeKey, int salvageFee)
      throws Exception {
    try (Database db = openSoloDb(workDir.resolve("c.db"), resourceDir, recipeKey)) {
      long itemId = insertGear(db, 2, false);
      long goldBefore = readGold(db);
      long crystalBefore = readItemCount(db, CRYSTAL_ID);
      long stoneBefore = readItemCount(db, BONUS_STONE_ID);

      var disassemble = new DisassembleService(db, formulas, new SplittableRandom(11));
      disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, 2)));
      need(readGold(db) == goldBefore - salvageFee, "C fee deduction mismatch");
      need(readItemCount(db, CRYSTAL_ID) == crystalBefore + CRYSTAL_YIELD, "C crystal grant mismatch");
      need(readItemCount(db, BONUS_STONE_ID) == stoneBefore + 1, "C stone grant mismatch");

      var salvageVault = new SalvageRecoveryVault(db);
      long ticket = salvageVault.offers(OWNER).get(0).ticket();

      AtomicInteger wins = new AtomicInteger();
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger unexpected = new AtomicInteger();
      runSalvo(
          t -> {
            salvageVault.restore(OWNER, ticket);
            wins.incrementAndGet();
          },
          busy,
          unexpected);

      need(unexpected.get() == 0, "C unexpected errors: " + unexpected.get());
      need(wins.get() == 1, "C expected 1 salvage restore win, got " + wins.get());
      need(readGold(db) == goldBefore, "C fee refund gold not conserved");
      need(readItemCount(db, CRYSTAL_ID) == crystalBefore, "C crystal not returned");
      need(readItemCount(db, BONUS_STONE_ID) == stoneBefore, "C stone not returned");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId) == 1, "C item not restored");
      need(salvageVault.offers(OWNER).isEmpty(), "C salvage vault ticket not deleted");
      System.out.printf("[C] PASS salvage-vault-restore wins=%d busy=%d conserved=true%n", wins.get(), busy.get());
    }
  }

  // Scenario D: 售出后重卖、跨商人回购与过期票据拒绝边界
  private static void runScenarioD(Path workDir, Path resourceDir, String recipeKey) throws Exception {
    try (Database db = openVanillaDb(workDir.resolve("d.db"), resourceDir, recipeKey)) {
      insertGear(db, 3, false);
      TownShopSync.sell(db, OWNER, VENDOR, 0, 3, 1);
      var buyBack = new BuyBackService(db);
      long ticket = buyBack.list(OWNER, VENDOR).get(0).ticket();
      long goldAfterSell = readGold(db);

      // 32T re-sell on empty slot + wrong-vendor restore must all fail
      AtomicInteger wins = new AtomicInteger();
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger unexpected = new AtomicInteger();
      runSalvo(
          t -> {
            if (t % 2 == 0) {
              TownShopSync.sell(db, OWNER, VENDOR, 0, 3, 1);
            } else {
              buyBack.restore(OWNER, OTHER_VENDOR, ticket);
            }
            wins.incrementAndGet();
          },
          busy,
          unexpected);

      need(unexpected.get() == 0, "D unexpected errors: " + unexpected.get());
      need(wins.get() == 0, "D post-sell / wrong-vendor must have 0 wins");
      need(readGold(db) == goldAfterSell, "D gold must remain unchanged");

      // Expired ticket must fail closed
      exec(db, "UPDATE track2_merchant_sale SET expire_time='2000-01-01 00:00:00' WHERE id=?", ticket);
      boolean rejected = false;
      try {
        buyBack.restore(OWNER, VENDOR, ticket);
      } catch (IllegalArgumentException expected) {
        rejected = true;
      }
      need(rejected, "D expired ticket must be rejected");
      need(readGold(db) == goldAfterSell, "D gold drift after expired restore");
      System.out.printf("[D] PASS post-sell-and-expiry-boundaries wins=0 busy=%d%n", busy.get());
    }
  }

  // Scenario E: 冷缓存 32 线程同 UID 并发卖出 (ARBITRAGE_CACHE cold on brand-new Database)
  private static void runScenarioE(Path workDir, Path resourceDir, String recipeKey) throws Exception {
    try (Database db = openSoloDb(workDir.resolve("e-cold.db"), resourceDir, recipeKey)) {
      long itemId = insertGear(db, 4, false);
      long goldBefore = readGold(db);

      AtomicInteger wins = new AtomicInteger();
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger unexpected = new AtomicInteger();
      runSalvo(
          t -> {
            TownShopSync.sell(db, OWNER, VENDOR, 0, 4, 1);
            wins.incrementAndGet();
          },
          busy,
          unexpected);

      need(unexpected.get() == 0, "E unexpected errors: " + unexpected.get());
      need(wins.get() <= 1, "E cold-cache DOUBLE-SELL wins=" + wins.get());
      long remaining = scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId);
      need(remaining == (1 - wins.get()), "E item count mismatch");
      need(readGold(db) - goldBefore == wins.get() * GEAR_SELL_PRICE, "E gold conservation drift");
      System.out.printf("[E] PASS cold-cache-same-uid wins=%d busy=%d%n", wins.get(), busy.get());
    }
  }

  // Scenario E3: 冷缓存 32 线程 32 独立槽位并发卖出
  private static void runScenarioE3(Path workDir, Path resourceDir, String recipeKey) throws Exception {
    try (Database db = openSoloDb(workDir.resolve("e3-cold-multi.db"), resourceDir, recipeKey)) {
      for (int slot = 0; slot < THREADS; slot++) {
        insertGear(db, slot, false);
      }
      long goldBefore = readGold(db);

      AtomicInteger wins = new AtomicInteger();
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger unexpected = new AtomicInteger();
      runSalvo(
          t -> {
            TownShopSync.sell(db, OWNER, VENDOR, 0, t, 1);
            wins.incrementAndGet();
          },
          busy,
          unexpected);

      need(unexpected.get() == 0, "E3 unexpected errors: " + unexpected.get());
      long remaining = scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?", OWNER, GEAR_ID);
      long soldInDb = THREADS - remaining;
      need(wins.get() == soldInDb, "E3 wins=" + wins.get() + " != soldInDb=" + soldInDb);
      need(readGold(db) - goldBefore == soldInDb * GEAR_SELL_PRICE, "E3 gold conservation drift");
      System.out.printf("[E3] PASS cold-cache-32-slots sold=%d remaining=%d busy=%d%n", soldInDb, remaining, busy.get());
    }
  }

  // Scenario F: 全生命周期闭环 (Sell -> BuyBack -> Disassemble -> SalvageVault Restore -> Sell -> BuyBack)
  private static void runScenarioF(
      Path workDir, Path resourceDir, SalvageFormulas formulas, String recipeKey, int salvageFee)
      throws Exception {
    try (Database db = openSoloDb(workDir.resolve("f-cycle.db"), resourceDir, recipeKey)) {
      long itemId = insertGear(db, 5, false);
      long goldStart = readGold(db);
      long crystalStart = readItemCount(db, CRYSTAL_ID);
      long stoneStart = readItemCount(db, BONUS_STONE_ID);

      var buyBack = new BuyBackService(db);
      var disassemble = new DisassembleService(db, formulas, new SplittableRandom(19));
      var salvageVault = new SalvageRecoveryVault(db);

      // 1. Sell -> BuyBack
      TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      long t1 = buyBack.list(OWNER, VENDOR).get(0).ticket();
      buyBack.restore(OWNER, VENDOR, t1);

      // 2. Disassemble -> SalvageVault Restore
      disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, 5)));
      long s1 = salvageVault.offers(OWNER).get(0).ticket();
      salvageVault.restore(OWNER, s1);

      // 3. Re-sell -> Concurrent BuyBack vs Re-sell salvo
      TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
      long t2 = buyBack.list(OWNER, VENDOR).get(0).ticket();

      AtomicInteger rebuyWins = new AtomicInteger();
      AtomicInteger resellWins = new AtomicInteger();
      AtomicInteger busy = new AtomicInteger();
      AtomicInteger unexpected = new AtomicInteger();
      runSalvo(
          t -> {
            if (t % 2 == 0) {
              buyBack.restore(OWNER, VENDOR, t2);
              rebuyWins.incrementAndGet();
            } else {
              TownShopSync.sell(db, OWNER, VENDOR, 0, 5, 1);
              resellWins.incrementAndGet();
            }
          },
          busy,
          unexpected);

      need(unexpected.get() == 0, "F unexpected errors: " + unexpected.get());
      need(rebuyWins.get() == 1, "F expected 1 rebuy win, got " + rebuyWins.get());
      need(resellWins.get() <= 1, "F resell wins cannot exceed 1");
      long expectedGold = goldStart + resellWins.get() * GEAR_SELL_PRICE;
      long expectedItems = 1 - resellWins.get();
      need(readGold(db) == expectedGold, "F gold conservation drift");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", itemId) == expectedItems, "F item count drift");
      need(readItemCount(db, CRYSTAL_ID) == crystalStart, "F crystal drift");
      need(readItemCount(db, BONUS_STONE_ID) == stoneStart, "F stone drift");
      System.out.printf("[F] PASS lifecycle-loop rebuy=%d resell=%d busy=%d%n", rebuyWins.get(), resellWins.get(), busy.get());
    }
  }

  // Scenario G: 穿戴引用不可终结 + 附魔装备四向齐射边界
  private static void runScenarioG(
      Path workDir, Path resourceDir, SalvageFormulas formulas, String recipeKey, int salvageFee)
      throws Exception {
    try (Database db = openSoloDb(workDir.resolve("g-bounds.db"), resourceDir, recipeKey)) {
      var stateDao = new P12WaveStateDao(db);
      var actionDao = new InventoryActionDao(db);
      var disassemble = new DisassembleService(db, formulas, new SplittableRandom(23));

      // G1: Equipped item (equipped=1 + character_equipment + p3_worn) -> 0 wins across 32T 4-way salvo
      long wornId = insertGear(db, 6, true);
      exec(db, "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) VALUES(?, 'MAIN_WEAPON', 1, ?)", OWNER, wornId);
      exec(db, "INSERT INTO p3_worn(instance) VALUES(?)", wornId);
      long goldBeforeWorn = readGold(db);

      AtomicInteger wornWins = new AtomicInteger();
      AtomicInteger wornBusy = new AtomicInteger();
      AtomicInteger wornUnexpected = new AtomicInteger();
      runSalvo(
          t -> {
            int lane = t % 4;
            if (lane == 0) {
              TownShopSync.sell(db, OWNER, VENDOR, 0, 6, 1);
              wornWins.incrementAndGet();
            } else if (lane == 1) {
              var r =
                  P12TownConvenienceService.sellInventoryItemsAtomic(
                      stateDao, (int) OWNER, List.of(new P12StockSaveBridge.SellItemRequest(0, 6, 1)), VENDOR, true);
              if (r.outcome() == P12StockSaveBridge.Outcome.COMMITTED) {
                wornWins.incrementAndGet();
              }
            } else if (lane == 2) {
              disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, 6)));
              wornWins.incrementAndGet();
            } else {
              if (actionDao.remove(OWNER, "EQUIPMENT_TAB", 6, 1).ok()) {
                wornWins.incrementAndGet();
              }
            }
          },
          wornBusy,
          wornUnexpected);

      need(wornUnexpected.get() == 0, "G1 worn unexpected errors: " + wornUnexpected.get());
      need(wornWins.get() == 0, "G1 worn equipment must NEVER be terminated, wins=" + wornWins.get());
      need(readGold(db) == goldBeforeWorn, "G1 gold changed on worn item");
      need(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=?", wornId) == 1, "G1 worn item vanished");

      // G2: Enchanted unequipped equipment -> <= 1 win under 32T 4-way salvo, gold/crystal conserved
      long enchId = insertGear(db, 7, false);
      exec(
          db,
          "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) VALUES(?,?,0,'ENCH_ATK_01','Scroll_Atk_01','RARE','AttackPower','PLUS',15.0,0.0,0,1700000000000)",
          OWNER,
          enchId);
      long goldBeforeEnch = readGold(db);
      long crystalBeforeEnch = readItemCount(db, CRYSTAL_ID);

      AtomicInteger sellWins = new AtomicInteger();
      AtomicInteger batchWins = new AtomicInteger();
      AtomicInteger disasmWins = new AtomicInteger();
      AtomicInteger discardWins = new AtomicInteger();
      AtomicInteger enchBusy = new AtomicInteger();
      AtomicInteger enchUnexpected = new AtomicInteger();
      runSalvo(
          t -> {
            int lane = t % 4;
            if (lane == 0) {
              TownShopSync.sell(db, OWNER, VENDOR, 0, 7, 1);
              sellWins.incrementAndGet();
            } else if (lane == 1) {
              var r =
                  P12TownConvenienceService.sellInventoryItemsAtomic(
                      stateDao, (int) OWNER, List.of(new P12StockSaveBridge.SellItemRequest(0, 7, 1)), VENDOR, true);
              if (r.outcome() == P12StockSaveBridge.Outcome.COMMITTED) {
                batchWins.incrementAndGet();
              }
            } else if (lane == 2) {
              disassemble.execute(OWNER, List.of(new DisassembleService.Slot(0, 7)));
              disasmWins.incrementAndGet();
            } else {
              if (actionDao.remove(OWNER, "EQUIPMENT_TAB", 7, 1).ok()) {
                discardWins.incrementAndGet();
              }
            }
          },
          enchBusy,
          enchUnexpected);

      int enchTotal = sellWins.get() + batchWins.get() + disasmWins.get() + discardWins.get();
      need(enchUnexpected.get() == 0, "G2 enchanted unexpected errors: " + enchUnexpected.get());
      need(enchTotal <= 1, "G2 enchanted DOUBLE-TERMINATE wins=" + enchTotal);
      long expectedEnchGold =
          (sellWins.get() + batchWins.get()) * GEAR_SELL_PRICE - (long) disasmWins.get() * salvageFee;
      need(readGold(db) - goldBeforeEnch == expectedEnchGold, "G2 gold drift");
      need(readItemCount(db, CRYSTAL_ID) - crystalBeforeEnch == (long) disasmWins.get() * CRYSTAL_YIELD, "G2 crystal drift");
      if (disasmWins.get() == 1) {
        need(
            scalar(db, "SELECT count(*) FROM character_item_enchants WHERE inventory_id=?", enchId) == 0,
            "G2 disassemble must clean character_item_enchants");
      }
      System.out.printf(
          "[G] PASS wornWins=0 enchantedWins=%d (sell=%d batch=%d disasm=%d discard=%d) busy=%d%n",
          enchTotal, sellWins.get(), batchWins.get(), disasmWins.get(), discardWins.get(), wornBusy.get() + enchBusy.get());
    }
  }

  @FunctionalInterface
  private interface IndexedAction {
    void run(int threadIndex) throws Exception;
  }

  private static void runSalvo(IndexedAction action, AtomicInteger busy, AtomicInteger unexpected)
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
                    classifySalvoFailure(ex, busy, unexpected);
                  }
                }));
      }
      awaitAll(futures);
    } finally {
      pool.shutdownNow();
    }
  }

  private static void classifySalvoFailure(
      Throwable ex, AtomicInteger busyCount, AtomicInteger unexpected) {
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
    unexpected.incrementAndGet();
    ex.printStackTrace(System.err);
  }

  private static void awaitAll(List<Future<?>> futures) throws Exception {
    for (Future<?> f : futures) {
      f.get(30, TimeUnit.SECONDS);
    }
  }

  private static Database openSoloDb(Path dbPath, Path resourceDir, String recipeKey) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    seedDatabase(db, resourceDir, recipeKey);
    return db;
  }

  private static Database openVanillaDb(Path dbPath, Path resourceDir, String recipeKey) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.VANILLA);
    seedDatabase(db, resourceDir, recipeKey);
    return db;
  }

  private static void seedDatabase(Database db, Path resourceDir, String recipeKey) throws Exception {
    db.applySchema();
    EquipmentMigration.apply(db, resourceDir.toString());
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createExtraTables(st);
      seedCatalog(st, resourceDir, recipeKey);
    }
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resourceDir.toString()));
  }

  private static void createExtraTables(Statement st) throws SQLException {
    st.execute("DROP TABLE IF EXISTS character_inventory");
    st.execute(
        """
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
        )
        """);
    st.execute("CREATE TABLE IF NOT EXISTS character_equipment(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot TEXT, equip_id INTEGER, instance_id INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS p3_worn(instance INTEGER PRIMARY KEY REFERENCES character_inventory(id))");
    st.execute("CREATE TABLE IF NOT EXISTS p3_dye(instance INTEGER NOT NULL REFERENCES character_inventory(id), channel INTEGER NOT NULL DEFAULT 0, color INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(instance, channel))");
    st.execute(
        """
        CREATE TABLE IF NOT EXISTS equipment_instance_status(
          instance_id INTEGER NOT NULL,
          kind TEXT NOT NULL CHECK(kind IN ('STATUS','BASE','ENHANCE')),
          status_key TEXT NOT NULL,
          value REAL NOT NULL,
          source TEXT NOT NULL,
          PRIMARY KEY(instance_id, kind, status_key)
        )
        """);
    st.execute(
        """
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
        )
        """);
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    st.execute(
        """
        CREATE TABLE IF NOT EXISTS ItemInfo(
          row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT,
          Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, Discardable TEXT,
          InventoryTab TEXT, EquipInfo_EquipPart TEXT, Disassemblable TEXT,
          MaxPossessionLimit INTEGER, MaxStackCount INTEGER, EquipInfo_MaxDurability REAL,
          src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT
        )
        """);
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

  private static void seedCatalog(Statement st, Path resourceDir, String recipeKey) throws Exception {
    st.execute("INSERT INTO ClassInfo(row_id,Id,ClassType) VALUES(1,'WARRIOR',1)");
    st.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1),(2,1)");
    st.execute(
        "INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id) VALUES(1,'"
            + VENDOR
            + "','ShopInfo',1),(2,'"
            + OTHER_VENDOR
            + "','ShopInfo',2)");
    st.execute(
        """
        INSERT INTO inventory_tab_map(code,tab_value,scope) VALUES
          ('EQUIPMENT_TAB',0,'ROLE'),
          ('CONSUME_TAB',1,'ROLE'),
          ('MATERIAL_TAB',2,'ROLE')
        """);
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,48,0,'GeneralInfo_CN.xml')");
    st.execute(
        "INSERT INTO ItemInfo VALUES"
            + "(1,'" + GEAR_ID + "'," + GEAR_SELL_PRICE + ",'WEAPON','RARE',75,'true','true','EQUIPMENT_TAB','MAIN_WEAPON','true',0,1,100.0,'Item/Weapon.xml','AttackPower','120'),"
            + "(2,'" + CRYSTAL_ID + "',10,'COMMON','LOW',1,'true','true','MATERIAL_TAB','','false',0,9999,100.0,'Item/Material.xml',NULL,NULL),"
            + "(3,'" + BONUS_STONE_ID + "',10,'COMMON','LOW',1,'true','true','MATERIAL_TAB','','false',0,9999,100.0,'Item/Material.xml',NULL,NULL),"
            + "(4,'" + TITLE_ITEM_ID + "'," + TITLE_SELL_PRICE + ",'COMMON','RARE',1,'true','true','CONSUME_TAB','','false',0,1,100.0,'Item/Consume.xml',NULL,NULL)");
    st.execute(
        "INSERT INTO ItemDisassemblyInfo(row_id,Id,src_file) VALUES(1,'"
            + recipeKey
            + "','ItemDisassemblyInfo_CN.xml')");
    st.execute(
        "INSERT INTO DisassemblyOutput VALUES(1,'ItemDisassemblyInfo','1','0','"
            + CRYSTAL_ID
            + "','("
            + CRYSTAL_YIELD
            + ","
            + CRYSTAL_YIELD
            + ")')");
    st.execute(
        "INSERT INTO consumable_item_definition(item_id,definition_xml,source) VALUES('"
            + TITLE_ITEM_ID
            + "','<item><UsableInfo><UseEffect value=\"ACTIVE_TITLE\"/><CanUseInVillage value=\"true\"/><CooldownCategory value=\"NONE\"/><Params><item type=\"pair\"><key value=\"TitleId\"/><value value=\""
            + TITLE_ID
            + "\"/></item></Params></UsableInfo></item>','test')");
    st.execute(
        "INSERT INTO quest_title_definition(title_id,definition_xml) VALUES('"
            + TITLE_ID
            + "','<Title/>')");
    st.execute("INSERT OR IGNORE INTO gameplay_setting(key,value) VALUES('consumable.max_package_open','10')");
    st.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l080-redteam','')");
    st.execute(
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) VALUES(1,1,0,'RedTeamHero',1,75,"
            + INITIAL_GOLD
            + ",0)");
  }

  private static long insertGear(Database db, int slot, boolean equipped) throws SQLException {
    long serial = NEXT_SERIAL.incrementAndGet();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) "
                    + "VALUES(?,?,?,?,?,?,1,'RARE',100.0,1,?,0,'',0)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setLong(5, 0L);
      ps.setString(6, GEAR_ID);
      ps.setInt(7, equipped ? 1 : 0);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        need(keys.next(), "failed to get generated gear id");
        return keys.getLong(1);
      }
    }
  }

  private static long insertTitleConsumable(Database db, int slot) throws SQLException {
    long serial = NEXT_SERIAL.incrementAndGet();
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab) "
                    + "VALUES(?,?,?,?,?,?,4,'RARE',100.0,1,0,0,'',1)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, (1 << 16) | slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setLong(5, 0L);
      ps.setString(6, TITLE_ITEM_ID);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        need(keys.next(), "failed to get generated title item id");
        return keys.getLong(1);
      }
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
      // Best-effort temp directory cleanup
    }
  }

  private static void need(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
