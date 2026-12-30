/* 【模块职责】在全新临时库随机执行双人交易、挂牌成交、点券兑换、商店出售与装备强化，按独立模型复核。
 * 【上游入口与下游输出】由 zenith_ledger_verify.py 传入种子、目录和轮数；保存逐笔时延、重放种子和事务头。
 * 【线程模型与不变量】单写串行，各入口自然建连；约百分之五在最后一笔贷方失败，读取另一连接确认回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】全测不少于一万组。不可跳过错价反例、故意失败、事后主表及外键核对。
 */

package org.jfzr.economy.zenith;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.data.dao.P12ContentCatalogDao.ShopOfferPrice;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12StockSaveBridge.SellItemRequest;
import org.jfzr.economy.SalvageFormulas;

public final class ZenithLedgerProperties {
  private static final long START = 1_000_000_000L;
  private static final long GEAR = 0x400000005L;
  private static final long STONE = 0x500000005L;
  private static final long POTION = 0x600000005L;
  private static final long LOT = 0x700000005L;
  private static final String TOP = "SELECT coalesce(max(tx_id),0) FROM economy_ledger_tx";
  private final LedgerFixture fx;
  private final BufferedWriter output;
  private final P12WaveStateDao dao;
  private long aliceUid = 0x100000001L;
  private long bobUid = 0x200000001L;
  private long goldA = START;
  private long goldB = START;
  private long diaA = START;
  private long diaB = START;
  private int seller = 1;
  private int upgrades;
  private int losses;
  private int potionCount = 9999;
  private int stones = 9999;
  private int rollbacks;
  private int destroyed;
  private long gearRow;

  private ZenithLedgerProperties(LedgerFixture fixture, BufferedWriter output) {
    this.fx = fixture;
    this.output = output;
    this.dao = new P12WaveStateDao(fx.db, fx.lane);
  }

  public static void main(String[] args) throws Exception {
    long seed = Long.parseLong(args[0]);
    Path path = Path.of(args[1]).resolve("mutations.csv");
    int rounds = Integer.parseInt(args[2]);
    try (var out = Files.newBufferedWriter(path, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        var fixture = new LedgerFixture(true)) {
      var trial = new ZenithLedgerProperties(fixture, out);
      trial.prepare();
      var salvage = new ZenithSalvageProperties(fixture, trial, new SalvageFormulas(Path.of(args[3])));
      trial.run(seed, rounds, salvage);
      trial.audit(seed, rounds);
    }
  }

  private void prepare() throws Exception {
    dao.runAtomic(true, connection -> {
      LedgerSchema.install(connection);
      return null;
    });
    fx.exec("UPDATE game_character SET gold=?,dia=? WHERE id IN (1,2)", START, START);
    fx.insert(1, 0, 2, aliceUid, 3, 1);
    fx.insert(2, 0, 2, bobUid, 3, 1);
    gearRow = fx.insert(1, 0, 0, GEAR, 3, 1);
    fx.insert(1, 3, 9, STONE, 4, stones);
    fx.insert(1, 1, 8, POTION, 2, potionCount);
    fx.insert(1, 3, 6, LOT, 1, 4);
    fx.exec("CREATE TABLE fixture_fault(pair_no INTEGER NOT NULL)");
    fx.exec("INSERT INTO fixture_fault VALUES(0)");
    fx.exec("""
        CREATE TRIGGER inject_final_credit BEFORE INSERT ON economy_double_entry_journal
        WHEN NEW.side=1 AND NEW.pair_no=(SELECT pair_no FROM fixture_fault)
        BEGIN SELECT RAISE(ABORT,'late credit rejected'); END
        """);
    output.write("action,seed,rollback,start_tx,end_tx,nanos\n");
  }

  private void run(long seed, int rounds, ZenithSalvageProperties salvage) throws Exception {
    var chooser = new SplittableRandom(seed);
    for (int index = 0; index < rounds; index++) {
      trade(chooser.nextLong());
      sale(chooser.nextLong());
      auction(chooser.nextLong());
      exchange(chooser.nextLong());
      enhance(chooser.nextLong());
      salvage.step(index, chooser.nextLong());
      arbitrage(chooser.nextLong());
      if ((index + 1) % 1000 == 0) {
        output.flush();
        System.out.printf("steps=%d,rollbacks=%d%n", index + 1, rollbacks);
      }
    }
  }

  @FunctionalInterface
  interface Mutation {
    boolean execute() throws Exception;
  }

  boolean measure(String action, long seed, int failAt, Mutation change) throws Exception {
    long before = fx.value(TOP);
    if (failAt > 0) {
      fx.exec("UPDATE fixture_fault SET pair_no=?", failAt);
    }
    long begin = System.nanoTime();
    long elapsed;
    try {
      boolean committed = change.execute();
      elapsed = System.nanoTime() - begin;
      fx.check(committed && failAt == 0, "unexpected settlement: " + action + " seed=" + seed);
    } catch (Exception failure) {
      elapsed = System.nanoTime() - begin;
      Throwable root = failure;
      while (root.getCause() != null) {
        root = root.getCause();
      }
      if (failAt == 0 || !(root instanceof SQLException) || !root.getMessage().contains("late credit rejected")) {
        throw failure;
      }
      rollbacks++;
    } finally {
      if (failAt > 0) {
        fx.exec("UPDATE fixture_fault SET pair_no=0");
      }
    }
    long after = fx.value(TOP);
    fx.check(after == before + (failAt == 0 ? 1 : 0), "header drift: " + action);
    output.write(action + "," + seed + "," + (failAt > 0 ? 1 : 0) + "," + before + "," + after
        + "," + elapsed + "\n");
    return failAt == 0;
  }

  private void trade(long seed) throws Exception {
    var random = new SplittableRandom(seed);
    int firstGold = random.nextInt(1, 5001);
    int secondGold = random.nextInt(1, 5001);
    int firstDia = random.nextInt(20, 401);
    int secondDia = random.nextInt(20, 401);
    String key = "seed:" + seed;
    var before = new TradeEscrowState(key, 1, 2, "LedgerBob", firstGold, firstDia, secondGold,
        secondDia, Set.of(aliceUid), Set.of(bobUid), "LOCKED");
    var after = new TradeEscrowState(key, 1, 2, "LedgerBob", secondGold, secondDia, firstGold,
        firstDia, Set.of(bobUid), Set.of(aliceUid), "COMMITTED");
    dao.upsertTradeEscrow(
        key, 1, 2, firstGold, secondGold, firstDia, secondDia, "" + aliceUid, "" + bobUid, "LOCKED");
    int fault = random.nextInt(20) == 0 ? 11 : 0;
    boolean committed = measure("trade", seed, fault,
        () -> P12StockSaveBridge.commitBilateralTradeAtomic(dao, before, after, "" + bobUid, "" + aliceUid)
            == P12StockSaveBridge.Outcome.COMMITTED);
    if (committed) {
      goldA += secondGold - firstGold;
      goldB += firstGold - secondGold;
      diaA += secondDia - firstDia - secondDia / 20;
      diaB += firstDia - secondDia - firstDia / 20;
      long swapped = aliceUid;
      aliceUid = bobUid;
      bobUid = swapped;
    }
    String expected = committed ? "COMMITTED" : "LOCKED";
    fx.check(fx.value("SELECT count(*) FROM p12_trade_escrow WHERE trade_id=? AND state=?", key, expected) == 1,
        "escrow mismatch");
    StockIdentity.assertStack(fx.observer, 1, aliceUid, "Blade", 1);
    StockIdentity.assertStack(fx.observer, 2, bobUid, "Blade", 1);
    wallets();
  }

  private void sale(long seed) throws Exception {
    var random = new SplittableRandom(seed);
    int qty = random.nextInt(1, 17);
    if (potionCount <= qty) {
      // 仅在测试库存接近耗尽时补足，保留同一合法 UID；该写入不计入任何业务时延或账本。
      potionCount = 9999;
      fx.exec("UPDATE character_inventory SET stack_count=? WHERE item_row_id=2", potionCount);
    }
    var request = new SellItemRequest(1, 8, qty);
    int fault = random.nextInt(20) == 0 ? 2 : 0;
    if (measure("sale", seed, fault,
        () -> P12StockSaveBridge.sellInventoryItemsAtomic(dao, 1, List.of(request)).applied())) {
      goldA += 250L * qty;
      potionCount -= qty;
    }
    StockIdentity.assertStack(fx.observer, 1, POTION, "Potion", potionCount);
    wallets();
  }

  private void auction(long seed) throws Exception {
    var random = new SplittableRandom(seed);
    long unitPrice = random.nextLong(1, 100001);
    var origin = seller == 1 ? fx.marketA : fx.marketB;
    var buyer = seller == 1 ? fx.marketB : fx.marketA;
    int period = random.nextInt(3);
    measure("auction_list", seed, 0, () -> fx.market(origin, 0x7373, "unused", 3, 6, unitPrice, period, 4) == 0);
    long order = fx.value("SELECT oid FROM economy_auction_escrow WHERE item_uid=? AND qty=4", LOT);
    fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE item_row_id=1") == 0, "double custody");
    int fault = random.nextInt(20) == 0 ? 2 : 0;
    if (measure("auction_buy", seed, fault, () -> fx.market(buyer, 0x3356, -order, 4) == 0)) {
      long gross = unitPrice * 4;
      long fee = org.jfzr.feature.Phase9Auction.calculateFee(gross, org.jfzr.feature.Phase9Auction.feeBps());
      long net = gross - fee;
      if (seller == 1) {
        goldA += net;
        goldB -= gross;
      } else {
        goldA -= gross;
        goldB += net;
      }
      seller = 3 - seller;
    } else {
      wallets();
      fx.check(fx.value("SELECT qty FROM economy_auction_escrow WHERE item_uid=?", LOT) == 4, "lot lost");
      measure("auction_refund", seed, 0, () -> fx.market(origin, 0x9E6C, -order) == 0);
    }
    StockIdentity.assertStack(fx.observer, seller, LOT, LedgerFixture.MATERIAL, 4);
    fx.check(fx.value("SELECT count(*) FROM p9_trades") == 0, "unreleased auction");
    wallets();
  }

  private void exchange(long seed) throws Exception {
    var random = new SplittableRandom(seed);
    int gold = random.nextInt(1, 10001);
    int dia = random.nextInt(1, 1001);
    measure("cash_list", seed, 0, () -> P12StockSaveBridge.registerQuotedGoldAtomic(dao, 1, gold, dia).applied());
    long order = fx.value("SELECT order_id FROM economy_cash_escrow WHERE seller=1 AND gold=? AND dia=?", gold, dia);
    goldA -= gold;
    wallets();
    String key = "key:" + seed;
    int fault = random.nextInt(20) == 0 ? 2 : 0;
    if (measure("cash_buy", seed, fault,
        () -> P12StockSaveBridge.buyCashExchangeGoldAtomic(dao, 2, order, key, dia).applied())) {
      goldB += gold;
      diaB -= dia;
      diaA += dia;
    } else {
      wallets();
      fx.check(fx.value("SELECT dia FROM economy_cash_escrow WHERE order_id=?", order) == dia, "quote drift");
      measure("cash_refund", seed, 0,
          () -> P12StockSaveBridge.unregisterCashExchangeGoldAtomic(dao, 1, order).applied());
      goldA += gold;
    }
    fx.check(fx.value("SELECT count(*) FROM economy_cash_escrow") == 0, "unreleased quote");
    wallets();
  }

  private void enhance(long seed) throws Exception {
    if (upgrades >= 15) {
      // 下一条强化序列从同一件合成装备的零级基准开始，不改钱包，不覆盖任何失败进度。
      upgrades = 0;
      fx.exec("UPDATE character_inventory SET enhance_level=0 WHERE id=?", gearRow);
    }
    if (stones == 1) {
      stones = 9999;
      fx.exec("UPDATE character_inventory SET stack_count=? WHERE item_row_id=4", stones);
    }
    var random = new SplittableRandom(seed);
    int fault = random.nextInt(20) == 0 ? 2 : 0;
    long drawSeed = random.nextLong();
    double draw = new SplittableRandom(drawSeed).nextDouble();
    boolean success = draw < EnhancementPrd.profile(upgrades).chance(losses);
    int fee = SoloEconomy.enhanceFee(30, upgrades);
    var service = new EnhanceService(fx.db, new SplittableRandom(drawSeed));
    if (measure("enhance", seed, fault, () -> {
      var result = service.apply(1, 0, 0, 9, EnhanceService.MATERIAL);
      return result.improved() == success && result.item() == gearRow && result.fee() == fee;
    })) {
      goldA -= fee;
      stones--;
      upgrades += success ? 1 : 0;
      losses = success ? 0 : losses + 1;
    }
    if (fx.value("SELECT count(*) FROM character_inventory WHERE id=? AND character_id=1", gearRow) != 1) {
      destroyed++;
    }
    StockIdentity.assertStack(fx.observer, 1, GEAR, "Blade", 1);
    StockIdentity.assertStack(fx.observer, 1, STONE, EnhanceService.MATERIAL, stones);
    fx.check(fx.value("SELECT enhance_level FROM character_inventory WHERE id=?", gearRow) == upgrades, "level");
    fx.check(fx.value("SELECT coalesce((SELECT misses FROM economy_enhance_pity WHERE instance_id=?),0)",
        gearRow) == losses, "pity");
    wallets();
  }

  private void arbitrage(long seed) {
    var random = new SplittableRandom(seed);
    int qty = random.nextInt(1, 1000);
    long unit = random.nextLong(2100000000L, 2200000000L);
    long equal = qty * unit;
    var price = new ShopOfferPrice("npc", "Potion", equal + 5, qty, unit, true);
    var flipped = new ShopOfferPrice("npc", "Potion", equal - 1, qty, unit, true);
    fx.check(!P12EconomyService.auditShopSnapshot(List.of(price)).arbitrageDetected(), "clean NPC");
    fx.check(P12EconomyService.auditShopSnapshot(List.of(flipped)).arbitrageDetected(), "one-gold spread");
    var edge = new P12EconomyService.PriceEdge("GOLD", "crate", .125);
    var loss = new P12EconomyService.PriceEdge("crate", "GOLD", 7.5);
    var gain = new P12EconomyService.PriceEdge("crate", "GOLD", 8.5);
    fx.check(!P12EconomyService.hasNegativeWeightArbitrageCycle(List.of(edge, loss)), "clean graph");
    fx.check(P12EconomyService.hasNegativeWeightArbitrageCycle(List.of(edge, gain)), "positive cycle");
  }

  private void wallets() throws SQLException {
    fx.wallet(1, goldA, diaA);
    fx.wallet(2, goldB, diaB);
  }

  private void audit(long seed, int rounds) throws Exception {
    wallets();
    fx.audit();
    fx.check(destroyed == 0, "destroyed gear");
    fx.check(fx.value("SELECT count(*) FROM character_inventory WHERE character_id IN (1,2)") == 6,
        "UID count drift");
    fx.check(fx.value("""
        SELECT sum(balance) FROM economy_system_account WHERE asset='GOLD' AND account!='system:salvage'
        """)
        + goldA + goldB == 2 * START, "currency drift");
    fx.check(fx.value("SELECT sum(balance) FROM economy_system_account WHERE asset='DIA'")
        + diaA + diaB == 2 * START, "fees drift");
    fx.check(fx.value("SELECT sum(gold) FROM game_character WHERE id>=10") +
        fx.value("SELECT balance FROM economy_system_account WHERE account='system:salvage' AND asset='GOLD'")
        == ((rounds + 99L) / 100) * 1000000, "salvage fees drift");
    long entries = fx.value("SELECT count(*) FROM economy_double_entry_journal");
    System.out.printf("{\"seed\":%d,\"pid\":%d,\"perAction\":%d,\"assertions\":%d,\"rollbacks\":%d,"
            + "\"destroyed\":%d,\"journalRows\":%d,\"headers\":%d}%n",
        seed, ProcessHandle.current().pid(), rounds, fx.checks(), rollbacks, destroyed, entries, fx.value(TOP));
  }
}
