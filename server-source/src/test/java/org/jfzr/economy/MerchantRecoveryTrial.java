// 【模块职责】验证真实商人和分解事务共用的64槽恢复队列。
// 【上游入口与下游输出】从零玩家原版目录准备临时装备，调用业务服务并记录归还字节及双录。
// 【线程模型与不变量】单个新库复开一次，两条合法赎回入口竞争同一真实票据。
// 【安全修改指南】临时前置状态不代表客户端实机；关闭开关、冲突和满仓须保持原库存。
package org.jfzr.economy;

import static org.jfzr.testing.GameAssertions.require;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.NativeItemCodec;
import org.jfzr.world.quest.QuestXmlCorpus;

public final class MerchantRecoveryTrial {
  private static final String FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final String FIRST = "Ep01VillageMerchant_Tanguri";
  private static final String SECOND = "Ep01VillageMerchant_Gilbert";
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final String POTION = "Event_healthpotion_1";
  private static final String PROJECTION =
      "baeff0530c80609921a15a131c39441bdc8d788a092384ccc29536b737c101d7";
  private static final String EXPECTED =
      "64de6559383c44e96546d89a44caa05a9b68aa625f7779137877d777f5182e98";
  private static final long OWNER = 1;
  private static final long START = 190000;
  private static final long PRICE = 750;
  private static final long UID_HIGH = 1L << 32;
  private static final long RICH_UID = UID_HIGH | 1255;
  private static final int RICH_SLOT = 5;
  private static final int RICH_ROW = 1;
  private static final int LAST_SLOT = 24;
  private static final int PENDING_SLOT = 46;
  private static final int SALVAGE_FEE = 1068;
  private static final String LEDGER = "SELECT count(*) FROM economy_ledger_tx";
  private static final String VAULT_ENTRIES = "SELECT count(*) FROM p14_salvage_recovery WHERE character_id=1";
  private static final String NATIVE_ENTRIES = "SELECT count(*) FROM track2_merchant_sale WHERE owner=1";

  private record Link(long vault, long nativeTicket, String vendor) {}
  private record SaleTrail(byte[] before, Link rotated, Link last, long wallet) {}
  private record Gear(long row, int slot, int serialLow, int plus) {}

  private MerchantRecoveryTrial() {}

  public static void main(String[] paths) throws Exception {
    require(paths.length == 4 && PROJECTION.equals(paths[1]), "expected fixed original inputs");
    Path original = Path.of(paths[0]).toRealPath();
    Path target = Path.of(paths[2]).toRealPath();
    Path resource = Path.of(paths[3]).toRealPath();
    require(QuestXmlCorpus.digest(original).equals(PROJECTION),
        "require the verified compact fixture");
    require(!target.startsWith(resource) && !resource.startsWith(target) && !original.startsWith(target),
        "isolate writes from source");
    try (var files = Files.list(target)) {
      require(files.findAny().isEmpty(), "fresh temporary directory required");
    }
    Path saved = Files.copy(original, target.resolve("test-only.db"));
    SoloBalance solo = SoloBalance.from(new Properties());
    require(solo.enabled(), "expected solo rules");
    SaleTrail recorded;
    try (var database = new Database(saved.toString(), solo)) {
      setup(database, resource);
      recorded = sellSeventeen(database, resource);
    }
    try (var database = new Database(saved.toString(), solo)) {
      bind(database, resource);
      verifyRotatedReturn(database, recorded);
      long wallet = bothPaths(database, recorded);
      long finalWallet = fillSharedVault(database, resource, wallet);
      checkLedger(database, finalWallet);
      System.out.printf(
          "pid=%d sales=17 visible=16 shared=64 reopen=true parallel=1 bytes=%d "
              + "wire=%s rotatedNativeRefused=true slotRefused=true uidRefused=true goldRefused=true "
              + "partialLegacy=true capacityRefused=true bothEntriesExactlyOnce=true wallet=%d%n",
          ProcessHandle.current().pid(), recorded.before().length, EXPECTED, finalWallet);
    }
  }

  private static void setup(Database database, Path resource) throws Exception {
    database.applySchema();
    EquipmentMigration.apply(database, resource.toString());
    bind(database, resource);
    EconomyTransaction.write(database, connection -> {
      try (var sql = connection.createStatement()) {
        sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'merchant-scope-proof','')");
        sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
            + " VALUES(1,1,0,'VaultMerchant',1,75," + START + ")");
        addColumn(connection, "option_choice", "option_choice TEXT");
        addColumn(connection, "expire_time", "expire_time TEXT");
        addColumn(connection, "tab", "tab INTEGER NOT NULL DEFAULT 0");
        sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
        sql.execute("""
            INSERT INTO inventory_tab_map(code,tab_value,scope)
            SELECT code,tab,scope FROM (
              SELECT 'EQUIPMENT_TAB' AS code,0 AS tab,'ROLE' AS scope
              UNION ALL SELECT 'CONSUME_TAB',1,'ROLE' UNION ALL SELECT 'MATERIAL_TAB',3,'ROLE')
            WHERE NOT EXISTS(SELECT 1 FROM inventory_tab_map existing WHERE existing.tab_value=tab)
            """);
        sql.execute("""
            CREATE TABLE IF NOT EXISTS character_inventory_expansion
            (character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)
            """);
      }
      addItem(connection, POTION, 1, 9, 8);
      addItem(connection, "material_Lapisium_Shard", 3, 6, 61);
      addItem(connection, "material_GreenLapis_Crystal", 3, 7, 51);
      return null;
    });
  }

  private static void addColumn(Connection connection, String field, String declaration) throws SQLException {
    if (SalvageVaultSnapshot.count(connection,
        "SELECT count(*) FROM pragma_table_info('character_inventory') WHERE name=?", field) == 0) {
      try (var sql = connection.createStatement()) {
        sql.execute("ALTER TABLE character_inventory ADD COLUMN " + declaration);
      }
    }
  }

  private static void addItem(Connection connection, String item, int tab, int slot, int units)
      throws SQLException {
    int changed = EconomyTransaction.change(connection, """
        INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_key,slot_index,
               item_serial,item_serial_hi,stack_count,grade,durability,enhance_level)
        SELECT ?,1,row_id,Id,?,?,?,?,1,?,COALESCE(Grade,'LOW'),63.5,0 FROM ItemInfo WHERE Id=?
        """, 200 + slot, tab, (tab << 16) | slot, slot, 7000 + slot, units, item);
    require(changed == 1, "unique original resource for material " + item);
  }

  private static void addGear(Connection connection, Gear gear) throws SQLException {
    int changed = EconomyTransaction.change(connection, """
        INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_key,slot_index,
               item_serial,item_serial_hi,stack_count,grade,durability,enhance_level)
        SELECT ?,1,row_id,Id,0,?,?,?,1,1,Grade,63.5,? FROM ItemInfo WHERE Id=?
        """, gear.row(), gear.slot(), gear.slot(), gear.serialLow(), gear.plus(), GEAR);
    require(changed == 1, "expected unique original weapon definition");
  }

  private static void bind(Database database, Path resource) {
    InventoryItemBusiness.bind(database, new EquipmentDao(database, resource.toString()));
  }

  private static SaleTrail sellSeventeen(Database database, Path resource) throws Exception {
    long before = warm(database);
    byte[] item = identify(database, resource, before);
    long wallet = TownShopSync.sell(database, OWNER, FIRST, 0, RICH_SLOT, 1);
    require(wallet == before - 5100 + PRICE, "first verified purchase price");
    Link rotated = link(database, RICH_ROW);
    require(Arrays.equals(item, preview(database, rotated.nativeTicket())), "native shop preview differs");
    Link last = sellOtherGear(database, wallet);
    var legacy = new BuyBackService(database);
    require(legacy.list(OWNER, FIRST).size() == 8 && legacy.list(OWNER, SECOND).size() == 8,
        "native last 16 and vendor ownership");
    require(number(database, NATIVE_ENTRIES) == 16 && number(database, VAULT_ENTRIES) == 17,
        "ordinary native rotation lost a proof snapshot");
    require(new SalvageRecoveryVault(database).offers(OWNER).isEmpty(), "merchant rows leaked into salvage");
    return new SaleTrail(item, rotated, last, wallet + 16 * PRICE);
  }

  private static long warm(Database database) throws Exception {
    System.clearProperty(FLAG);
    require(TownShopSync.sell(database, OWNER, FIRST, 1, 9, 1) == START + 3, "legacy partial sale");
    require(number(database, "SELECT stack_count FROM character_inventory WHERE id=209") == 7,
        "legacy stack quantity");
    try (var connection = database.open()) {
      require(!MerchantRecoveryVault.exists(connection), "toggle off created optional schema");
    }
    System.setProperty(FLAG, "true");
    seedGear(database, new Gear(90, 0, 1000, 0));
    require(TownShopSync.sell(database, OWNER, FIRST, 0, 0, 1) == START + 3 + PRICE, "warm paid sale");
    Link warm = link(database, 90);
    var restored = new BuyBackService(database).restore(OWNER, FIRST, warm.nativeTicket());
    require(restored.instance() == 90 && restored.wallet() == START + 3, "native path returns warm original");
    return restored.wallet();
  }

  private static byte[] identify(Database database, Path resource, long openingWallet) throws Exception {
    seedGear(database, new Gear(RICH_ROW, RICH_SLOT, 1255, 13));
    var result = new RepairAndOptionService(database, resource).identifyBag(OWNER, 0, RICH_SLOT, 2L);
    require(result.rolls().size() == 4 && result.wallet() == openingWallet - 5100, "actual identification");
    EconomyTransaction.write(database, connection -> {
      EconomyTransaction.change(connection,
          "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(1,1,3)");
      EconomyTransaction.change(connection,
          "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) VALUES(1,?,14,5)", RICH_UID);
      return null;
    });
    byte[] actual = encoded(database, RICH_ROW, RICH_SLOT);
    String sha = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(actual));
    require(actual.length == 529 && EXPECTED.equals(sha), "exact fixed native layout");
    return actual;
  }

  private static Link sellOtherGear(Database database, long wallet) throws Exception {
    for (int ordinal = 1; ordinal <= 16; ordinal++) {
      Gear owned = new Gear(1000 + ordinal, 8 + ordinal, 20000 + ordinal, 13);
      seedGear(database, owned);
      String vendor = FIRST;
      if (ordinal % 2 == 0) {
        vendor = SECOND;
      }
      long paid = TownShopSync.sell(database, OWNER, vendor, 0, owned.slot(), 1);
      require(paid == wallet + ordinal * PRICE, "wrong original price after ordinary sell");
    }
    return link(database, 1016);
  }

  private static void verifyRotatedReturn(Database database, SaleTrail recorded) throws Exception {
    Link item = recorded.rotated();
    var nativeShop = new BuyBackService(database);
    var merchant = new MerchantRecoveryVault(database);
    require(merchant.offers(OWNER).size() == 17, "restart lost records");
    long before = number(database, LEDGER);
    expect(() -> nativeShop.restore(OWNER, item.vendor(), item.nativeTicket()),
        "No such sale");
    originalSlotConflict(database, merchant, item.vault());
    uidConflict(database, merchant, item.vault());
    goldShortage(database, merchant, item.vault(), recorded.wallet());
    require(number(database, LEDGER) == before && wallet(database) == recorded.wallet(),
        "refused operations changed wallet or ledger");
    var result = merchant.restore(OWNER, item.vault());
    require(result.instance() == RICH_ROW && result.slot() == RICH_SLOT
        && result.wallet() == recorded.wallet() - PRICE,
        "rotated record did not restore the original");
    require(Arrays.equals(recorded.before(), encoded(database, RICH_ROW, RICH_SLOT)), "all native bytes must match");
    require(number(database, "SELECT misses FROM solo_enhance_blessing WHERE instance_id=1") == 3, "legacy pity");
    require(number(database, "SELECT misses FROM economy_enhance_pity WHERE instance_id=1 AND level=14") == 5,
        "unified pity");
    expect(() -> merchant.restore(OWNER, item.vault()), "No valid merchant recovery for this character");
    require(number(database, VAULT_ENTRIES) == 16 && number(database, NATIVE_ENTRIES) == 16,
        "rotated no advert debit");
  }

  private static void originalSlotConflict(Database database, MerchantRecoveryVault merchant, long ticket)
      throws Exception {
    seedGear(database, new Gear(4100, RICH_SLOT, 4100, 0));
    expect(() -> merchant.restore(OWNER, ticket), "Original bag slot or identity is no longer free");
    dropFixture(database, 4100);
  }

  private static void uidConflict(Database database, MerchantRecoveryVault merchant, long ticket)
      throws Exception {
    seedGear(database, new Gear(4101, 28, 1255, 0));
    try {
      merchant.restore(OWNER, ticket);
      throw new AssertionError("occupied physical identity must not be returned");
    } catch (BusinessRejectionException rejection) {
      require("Non-unique or absent stock identity".equals(rejection.getMessage()), rejection.getMessage());
    }
    dropFixture(database, 4101);
  }

  private static void goldShortage(Database database, MerchantRecoveryVault merchant, long ticket, long gold)
      throws Exception {
    EconomyTransaction.write(database, connection -> EconomyTransaction.gold(connection, OWNER, -gold));
    expect(() -> merchant.restore(OWNER, ticket), "Insufficient gold or wallet limit");
    require(wallet(database) == 0 && number(database, VAULT_ENTRIES) == 17, "unsuccessful payment moved stock");
    EconomyTransaction.write(database, connection -> EconomyTransaction.gold(connection, OWNER, gold));
  }

  private static long bothPaths(Database database, SaleTrail recorded) throws Exception {
    Link last = recorded.last();
    var merchant = new MerchantRecoveryVault(database);
    var nativeShop = new BuyBackService(database);
    long before = number(database, LEDGER);
    System.clearProperty(FLAG);
    try {
      expect(() -> nativeShop.restore(OWNER, SECOND, last.nativeTicket()),
          "Merchant recovery is not enabled for this character");
    } finally {
      System.setProperty(FLAG, "true");
    }
    long funds = recorded.wallet() - PRICE;
    require(wallet(database) == funds && number(database, LEDGER) == before && number(database, NATIVE_ENTRIES) == 16,
        "disabled linked sale must not fall through");
    var ready = new CountDownLatch(2);
    try (var threads = Executors.newFixedThreadPool(2)) {
      var ordinary = threads.submit(() -> race(
          () -> nativeShop.restore(OWNER, SECOND, last.nativeTicket()), ready, "No such sale"));
      var retained = threads.submit(() -> race(
          () -> merchant.restore(OWNER, last.vault()), ready, "No valid merchant recovery for this character"));
      require(ordinary.get(10, TimeUnit.SECONDS) + retained.get(10, TimeUnit.SECONDS) == 1,
          "one owner and one compensation for two honest simultaneous selections");
    }
    long finalGold = funds - PRICE;
    require(wallet(database) == finalGold && number(database, LEDGER) == before + 1, "single native restoration");
    require(number(database, VAULT_ENTRIES) == 15 && number(database, NATIVE_ENTRIES) == 15, "same ticket consumed");
    require(encoded(database, 1016, LAST_SLOT).length > 0, "last item is present in original slot");
    return finalGold;
  }

  private static int race(Attempt<BuyBackService.Restored> work, CountDownLatch ready, String required)
      throws Exception {
    ready.countDown();
    require(ready.await(5, TimeUnit.SECONDS), "two legal selections did not start");
    try {
      return work.run().instance() == 1016L ? 1 : 0;
    } catch (IllegalArgumentException rejection) {
      require(required.equals(rejection.getMessage()), "unexpected race reason: " + rejection.getMessage());
      return 0;
    }
  }

  private static long fillSharedVault(Database database, Path resource, long startingWallet) throws Exception {
    var salvage = new DisassembleService(database, new SalvageFormulas(resource), new SplittableRandom(0));
    var salvageVault = new SalvageRecoveryVault(database);
    var merchant = new MerchantRecoveryVault(database);
    var first = salvage.execute(OWNER, placeBatch(database, 5000, 32));
    var second = salvage.execute(OWNER, placeBatch(database, 5100, 17));
    require(first.fee() == 32 * SALVAGE_FEE && second.fee() == 17 * SALVAGE_FEE, "original disassembly fee");
    require(salvageVault.offers(OWNER).size() == 49 && merchant.offers(OWNER).size() == 15,
        "two native types share a 64-entry stock");
    long charged = startingWallet - 49 * SALVAGE_FEE;
    require(wallet(database) == charged && number(database, VAULT_ENTRIES) == 64, "exact shared cap");
    seedGear(database, new Gear(6100, PENDING_SLOT, 6100, 13));
    verifyCapacityRefusal(database, salvage, charged);
    Link oldest = link(database, 1001);
    var redeemed = merchant.restore(OWNER, oldest.vault());
    require(redeemed.wallet() == charged - PRICE, "released plot consumes original sale price");
    long resold = TownShopSync.sell(database, OWNER, FIRST, 0, PENDING_SLOT, 1);
    require(resold == charged && number(database, VAULT_ENTRIES) == 64, "released cap can be reused");
    return resold;
  }

  private static void verifyCapacityRefusal(Database database, DisassembleService salvage, long wallet)
      throws Exception {
    long before = number(database, LEDGER);
    expect(() -> TownShopSync.sell(database, OWNER, FIRST, 0, PENDING_SLOT, 1), "Full salvage recovery vault");
    expect(() -> salvage.execute(OWNER, List.of(new DisassembleService.Slot(0, PENDING_SLOT))),
        "Full salvage recovery vault");
    require(number(database, LEDGER) == before && wallet(database) == wallet && number(database, VAULT_ENTRIES) == 64,
        "full refuses before any item or money move");
    require(number(database, "SELECT stack_count FROM character_inventory WHERE id=6100") == 1,
        "full refusal preserves stock");
  }

  private static List<DisassembleService.Slot> placeBatch(Database database, int start, int count)
      throws Exception {
    return EconomyTransaction.write(database, connection -> {
      var slots = new ArrayList<DisassembleService.Slot>();
      for (int ordinal = 0; ordinal < count; ordinal++) {
        int slot = ordinal + 1;
        if (slot >= RICH_SLOT) {
          slot++;
        }
        if (slot >= LAST_SLOT) {
          slot++;
        }
        int serial = start + ordinal;
        addGear(connection, new Gear(serial, slot, serial, 13));
        slots.add(new DisassembleService.Slot(0, slot));
      }
      return List.copyOf(slots);
    });
  }

  private static void seedGear(Database database, Gear gear) throws Exception {
    EconomyTransaction.write(database, connection -> {
      addGear(connection, gear);
      return null;
    });
  }

  private static void dropFixture(Database database, long row) throws Exception {
    EconomyTransaction.write(database, connection -> {
      require(EconomyTransaction.change(connection, "DELETE FROM character_inventory WHERE id=?", row) == 1,
          "remove a generated occupancy witness");
      return null;
    });
  }

  private static Link link(Database database, long original) throws SQLException {
    String query = """
        SELECT v.ticket,m.legacy_sale,m.vendor FROM p14_salvage_recovery v
        JOIN p14_merchant_recovery m USING(ticket) WHERE v.id=?
        """;
    try (var connection = database.open(); var read = connection.prepareStatement(query)) {
      read.setLong(1, original);
      try (var rows = read.executeQuery()) {
        require(rows.next(), "expected retained merchant token");
        var record = new Link(rows.getLong(1), rows.getLong(2), rows.getString(3));
        require(!rows.next(), "only one original owner token");
        return record;
      }
    }
  }

  private static byte[] preview(Database database, long id) throws SQLException {
    String query = "SELECT item FROM track2_merchant_preview WHERE sale=?";
    try (var connection = database.open(); var read = connection.prepareStatement(query)) {
      read.setLong(1, id);
      try (var rows = read.executeQuery()) {
        require(rows.next(), "expected production merchant preview");
        return rows.getBytes(1);
      }
    }
  }

  private static byte[] encoded(Database database, long id, int slot) throws SQLException {
    String query = "SELECT item_row_id,option_choice FROM character_inventory WHERE id=? AND character_id=1";
    try (var connection = database.open(); var read = connection.prepareStatement(query)) {
      read.setLong(1, id);
      try (var row = read.executeQuery()) {
        require(row.next(), "expected exact original stock row");
        var stock = new FeatureDb.InvRow(id, slot, 0, row.getLong(1), GEAR, 1, false, row.getString(2));
        if (id == RICH_ROW) {
          require(StockIdentity.owned(connection, OWNER, id) == RICH_UID, "original physical identity");
        }
        return NativeItemCodec.encode(InventoryItemBusiness.inventory(connection, stock, 1));
      }
    }
  }

  private static void checkLedger(Database database, long recorded) throws SQLException {
    String broken = """
        SELECT count(*) FROM (
          SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
          HAVING SUM(delta_amount)<>0 OR count(*)<>2)
        """;
    require(number(database, broken) == 0, "unbalanced authoritative journal");
    require(number(database, "SELECT count(*) FROM pragma_foreign_key_check") == 0, "dangling escrow stock");
    long expected = START + 3 + 15 * PRICE - 5100 - 49 * SALVAGE_FEE;
    require(recorded == expected, "independent round gold equation");
    try (var connection = database.open()) {
      StockIdentity.assertWallet(connection, OWNER, expected, 0);
    }
  }

  private static long number(Database database, String query) throws SQLException {
    try (var connection = database.open()) {
      return SalvageVaultSnapshot.count(connection, query);
    }
  }

  private static long wallet(Database database) throws SQLException {
    try (var connection = database.open()) {
      return EconomyTransaction.wallet(connection, OWNER);
    }
  }

  @FunctionalInterface
  private interface Attempt<T> {
    T run() throws Exception;
  }

  private static void expect(Attempt<?> work, String message) throws Exception {
    try {
      work.run();
    } catch (IllegalArgumentException refused) {
      require(message.equals(refused.getMessage()), "wrong stage: " + refused.getMessage());
      return;
    }
    throw new AssertionError("operation should reject: " + message);
  }

}
