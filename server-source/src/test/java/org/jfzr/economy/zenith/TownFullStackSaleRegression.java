/* 【模块职责】验证城镇整堆与单件出售回购入账、原 UID 冲突重分配、保险箱互斥及旧票据兼容。
 * 【上游入口与下游输出】创建隔离 SQLite 夹具，调用 TownShopSync 与 BuyBackService 并独立核对双录账本。
 * 【线程模型与不变量】单线程隔离库顺序执行；每笔出售/回购借贷恒平，钱包余额与账本守恒且无双记。
 * 【安全修改指南】编译运行 org.jfzr.economy.zenith.TownFullStackSaleRegression 复核 6 组用例。
 */

package org.jfzr.economy.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.BuyBackService;
import org.jfzr.economy.MerchantRecoveryVault;
import org.jfzr.game.TownShopSync;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.util.SlotKey;

public final class TownFullStackSaleRegression {
  private static final String VAULT_FLAG = "jfzr.p14.merchantRecoveryVault";
  private static final String VENDOR = "Ep01VillageMerchant_Test";
  private static final long OWNER = 1L;
  private static final long START_GOLD = 100_000L;
  private static final String TX_COUNT = "SELECT count(*) FROM economy_ledger_tx";
  private static final String JOURNAL_COUNT = "SELECT count(*) FROM economy_double_entry_journal";

  private int checks;

  private TownFullStackSaleRegression() {}

  public static void main(String[] args) throws Exception {
    var runner = new TownFullStackSaleRegression();
    Path dir = Files.createTempDirectory("town-full-stack-sale-");
    Path res = dir.resolve("res");
    Files.createDirectories(res);
    SoloBalance solo = SoloBalance.from(new Properties());
    try (var db = new Database(dir.resolve("fixture.db").toString(), solo)) {
      runner.setup(db, res);
      try (var observer = db.open()) {
        long wallet = START_GOLD;
        wallet = runner.case1DefaultFullStackMaterial(db, observer, wallet);
        wallet = runner.case2DefaultSingleEquipment(db, observer, wallet);
        wallet = runner.case3UidCollisionOnFullRepurchase(db, observer, wallet);
        wallet = runner.case4VaultMutualExclusion(db, observer, wallet);
        wallet = runner.case5LegacyUnjournaledTicket(db, observer, wallet);
        wallet = runner.case6PartialStackCompatibility(db, observer, wallet);
        wallet = runner.case7PersonalBankPossessionLimit(db, observer, wallet);
        wallet = runner.case8MerchantVaultCustodyAndDuplicateReject(db, observer, wallet);
        runner.audit(observer, wallet);
        System.out.printf(
            "{\"assertions\":%d,\"txRows\":%d,\"journalRows\":%d,\"wallet\":%d}%n",
            runner.checks,
            scalar(observer, TX_COUNT),
            scalar(observer, JOURNAL_COUNT),
            wallet);
      }
    } finally {
      System.clearProperty(VAULT_FLAG);
    }
  }

  private void setup(Database db, Path resourceDir) throws Exception {
    db.applySchema();
    EquipmentMigration.apply(db, resourceDir.toString());
    InventoryItemBusiness.bind(db, new EquipmentDao(db, resourceDir.toString()));
    try (var conn = db.open();
        var sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'town-sale-test','')");
      sql.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
              + " VALUES(1,1,0,'TownSeller',1,70," + START_GOLD + ",0)");
      sql.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT)");
      sql.execute("INSERT INTO ClassInfo(row_id,ClassType,Id) VALUES(1,'1','F_WARRIOR')");
      sql.execute("CREATE TABLE ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
      sql.execute("INSERT INTO ShopInfo(row_id,IsCanonical) VALUES(1,1)");
      sql.execute(
          "CREATE TABLE FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
      sql.execute(
          "INSERT INTO FixedNpcInfo(row_id,Id,Shop_table,Shop_row_id) VALUES(1,'"
              + VENDOR + "','ShopInfo',1)");
      sql.execute(
          """
          CREATE TABLE ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,
            Grade TEXT DEFAULT 'MIDDLE', ItemLevel INTEGER DEFAULT 50,
            MaxStackCount INTEGER DEFAULT 999, MaxPossessionLimit INTEGER DEFAULT 9999,
            SellPrice INTEGER, PriceCategory TEXT, CanSellTotheShop TEXT DEFAULT 'true',
            EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipPart TEXT,
            src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT,
            EquipInfo_BaseStatusId TEXT
          )
          """);
      sql.execute(
          """
          INSERT INTO ItemInfo(row_id,Id,InventoryTab,Grade,MaxStackCount,MaxPossessionLimit,SellPrice) VALUES
            (1,'Mat_FullStack_01','MATERIAL_TAB','MIDDLE',999,9999,120),
            (2,'Eq_SingleSword_01','EQUIPMENT_TAB','LEGENDARY',1,9999,750),
            (3,'Eq_UniqueLimit1_01','EQUIPMENT_TAB','LEGENDARY',1,1,800)
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute(
          """
          INSERT INTO inventory_tab_map(code,tab_value,scope) VALUES
            ('EQUIPMENT_TAB',0,'ROLE'),('MATERIAL_TAB',3,'ROLE')
          """);
      sql.execute(
          """
          CREATE TABLE IF NOT EXISTS character_inventory_expansion(
            character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER)
          """);
      sql.execute(
          """
          CREATE TABLE InventoryExtendLevelInfo(
            ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)
          """);
      sql.execute(
          "INSERT INTO InventoryExtendLevelInfo VALUES(1, 64, 0, 'GeneralInfo_CN.xml')");
    }
  }

  private long case1DefaultFullStackMaterial(Database db, Connection obs, long wallet) throws Exception {
    System.clearProperty(VAULT_FLAG);
    long uid = 5001L;
    insertBag(obs, 101L, 3, 0, uid, 1, 5);
    long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 3, 0, 5);
    check(afterSell == wallet + 600L, "case1 sell wallet");
    long ticket = latestTicket(obs);
    String sellKey = "town-full:sell:" + ticket + ":" + OWNER + ":" + VENDOR;
    long sellTx = txId(obs, sellKey, 0xBE87);
    check(sellTx > 0, "case1 sell tx recorded");
    check(scalar(obs, JOURNAL_COUNT + " WHERE tx_id=?", sellTx) == 4, "case1 sell 4 journal rows");
    check(
        scalar(
                obs,
                "SELECT balance_after FROM economy_double_entry_journal"
                    + " WHERE tx_id=? AND pair_no=1 AND side=-1",
                sellTx)
            == 0,
        "case1 sell item remaining=0");
    check(
        scalar(
                obs,
                "SELECT balance_after FROM economy_double_entry_journal"
                    + " WHERE tx_id=? AND pair_no=2 AND side=1",
                sellTx)
            == afterSell,
        "case1 sell gold balance_after matches wallet");

    var restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    check(restored.wallet() == wallet, "case1 restore wallet");
    String restoreKey = "town-full:restore:" + ticket + ":" + OWNER + ":" + VENDOR;
    long restoreTx = txId(obs, restoreKey, 0xBF00);
    check(restoreTx > 0, "case1 restore tx recorded");
    check(scalar(obs, JOURNAL_COUNT + " WHERE tx_id=?", restoreTx) == 4, "case1 restore 4 journal rows");
    check(StockIdentity.owned(obs, OWNER, restored.instance()) == uid, "case1 preserved original UID");
    return restored.wallet();
  }

  private long case2DefaultSingleEquipment(Database db, Connection obs, long wallet) throws Exception {
    System.clearProperty(VAULT_FLAG);
    long uid = 5002L;
    insertBag(obs, 102L, 0, 1, uid, 2, 1);
    long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 1, 1);
    check(afterSell == wallet + 750L, "case2 equip sell wallet");
    long ticket = latestTicket(obs);
    long sellTx = txId(obs, "town-full:sell:" + ticket + ":" + OWNER + ":" + VENDOR, 0xBE87);
    check(sellTx > 0, "case2 equip sell tx");
    check(scalar(obs, JOURNAL_COUNT + " WHERE tx_id=?", sellTx) == 4, "case2 equip sell 4 rows");

    var restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    check(restored.wallet() == wallet, "case2 equip restore wallet");
    long restoreTx = txId(obs, "town-full:restore:" + ticket + ":" + OWNER + ":" + VENDOR, 0xBF00);
    check(restoreTx > 0, "case2 equip restore tx");
    check(scalar(obs, JOURNAL_COUNT + " WHERE tx_id=?", restoreTx) == 4, "case2 equip restore 4 rows");
    check(StockIdentity.owned(obs, OWNER, restored.instance()) == uid, "case2 equip preserved UID");
    return restored.wallet();
  }

  private long case3UidCollisionOnFullRepurchase(Database db, Connection obs, long wallet) throws Exception {
    System.clearProperty(VAULT_FLAG);
    long uid = 5003L;
    insertBag(obs, 103L, 3, 2, uid, 1, 3);
    long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 3, 2, 3);
    check(afterSell == wallet + 360L, "case3 sell wallet");
    long ticket = latestTicket(obs);
    // Simulate another inventory producer recycling the sold serial before repurchase.
    insertBag(obs, 203L, 3, 5, uid, 1, 1);

    var restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    check(restored.wallet() == wallet, "case3 restore wallet");
    long newUid = StockIdentity.owned(obs, OWNER, restored.instance());
    check(newUid != 0 && newUid != uid, "case3 reallocated non-zero UID");
    long restoreTx = txId(obs, "town-full:restore:" + ticket + ":" + OWNER + ":" + VENDOR, 0xBF00);
    check(restoreTx > 0, "case3 restore tx recorded");
    check(scalar(obs, JOURNAL_COUNT + " WHERE tx_id=?", restoreTx) == 4, "case3 restore 4 rows");
    check(
        scalar(
                obs,
                "SELECT item_uid FROM economy_double_entry_journal"
                    + " WHERE tx_id=? AND pair_no=2 AND side=1",
                restoreTx)
            == newUid,
        "case3 journal recorded reassigned UID");
    return restored.wallet();
  }

  private long case4VaultMutualExclusion(Database db, Connection obs, long wallet) throws Exception {
    System.setProperty(VAULT_FLAG, "true");
    try {
      insertBag(obs, 104L, 0, 3, 6004L, 2, 1);
      long txBeforeEquip = scalar(obs, TX_COUNT);
      long afterEquipSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 3, 1);
      check(afterEquipSell == wallet + 750L, "case4 equip sell wallet");
      long equipTicket = latestTicket(obs);
      check(scalar(obs, TX_COUNT) == txBeforeEquip + 1, "case4 equip wrote exactly 1 tx (no double-entry)");
      check(
          txId(obs, "town-full:sell:" + equipTicket + ":" + OWNER + ":" + VENDOR, 0xBE87) == 0,
          "case4 equip skipped town-full journal");
      check(
          scalar(obs, "SELECT count(*) FROM p14_merchant_recovery WHERE legacy_sale=?", equipTicket) == 1,
          "case4 equip captured by vault");

      insertBag(obs, 105L, 3, 4, 6005L, 1, 4);
      long txBeforeMat = scalar(obs, TX_COUNT);
      long afterMatSell = TownShopSync.sell(db, OWNER, VENDOR, 3, 4, 4);
      check(afterMatSell == afterEquipSell + 480L, "case4 mat sell wallet");
      long matTicket = latestTicket(obs);
      check(scalar(obs, TX_COUNT) == txBeforeMat + 1, "case4 mat wrote exactly 1 tx");
      check(
          txId(obs, "town-full:sell:" + matTicket + ":" + OWNER + ":" + VENDOR, 0xBE87) > 0,
          "case4 mat recorded in town-full journal");
      check(
          scalar(obs, "SELECT count(*) FROM p14_merchant_recovery WHERE legacy_sale=?", matTicket) == 0,
          "case4 mat not in vault");

      var buyBack = new BuyBackService(db);
      var eqRestored = buyBack.restore(OWNER, VENDOR, equipTicket);
      check(
          txId(obs, "town-full:restore:" + equipTicket + ":" + OWNER + ":" + VENDOR, 0xBF00) == 0,
          "case4 equip restore skipped town-full");
      var matRestored = buyBack.restore(OWNER, VENDOR, matTicket);
      check(
          txId(obs, "town-full:restore:" + matTicket + ":" + OWNER + ":" + VENDOR, 0xBF00) > 0,
          "case4 mat restore recorded in town-full");
      check(eqRestored.instance() == 104L && matRestored.wallet() == wallet, "case4 restored both");
      return matRestored.wallet();
    } finally {
      System.clearProperty(VAULT_FLAG);
    }
  }

  private long case5LegacyUnjournaledTicket(Database db, Connection obs, long wallet) throws Exception {
    System.clearProperty(VAULT_FLAG);
    UnifiedGameLedgerRepository.update(
        obs,
        """
        INSERT INTO track2_merchant_sale(
          owner,vendor,sold_for,original_instance,was_full,original_tab,original_slot,
          item_id,item_row_id,serial_lo,serial_hi,grade,durability,enhance_level,amount,misses)
        VALUES(?,?,240,905,1,3,7,'Mat_FullStack_01',1,6006,0,'MIDDLE',100.0,0,2,0)
        """,
        OWNER,
        VENDOR);
    long legacyTicket = latestTicket(obs);
    long txBefore = scalar(obs, TX_COUNT);
    long rowsBefore = scalar(obs, JOURNAL_COUNT);

    var restored = new BuyBackService(db).restore(OWNER, VENDOR, legacyTicket);
    check(restored.wallet() == wallet - 240L, "case5 legacy restore wallet");
    check(restored.instance() == 905L, "case5 legacy instance restored");
    check(scalar(obs, TX_COUNT) == txBefore, "case5 no synthetic tx created");
    check(scalar(obs, JOURNAL_COUNT) == rowsBefore, "case5 no synthetic journal rows created");
    return restored.wallet();
  }

  private long case6PartialStackCompatibility(Database db, Connection obs, long wallet) throws Exception {
    System.clearProperty(VAULT_FLAG);
    insertBag(obs, 106L, 3, 8, 6007L, 1, 5);
    long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 3, 8, 2);
    check(afterSell == wallet + 240L, "case6 partial sell wallet");
    long ticket = latestTicket(obs);
    check(
        txId(obs, "town-partial:sell:" + ticket + ":" + OWNER + ":" + VENDOR, 0xBE87) > 0,
        "case6 partial sell keeps town-partial key");

    var restored = new BuyBackService(db).restore(OWNER, VENDOR, ticket);
    check(restored.wallet() == wallet, "case6 partial restore wallet");
    check(
        txId(obs, "town-partial:restore:" + ticket + ":" + OWNER + ":" + VENDOR, 0xBF00) > 0,
        "case6 partial restore keeps town-partial key");
    return restored.wallet();
  }

  private long case7PersonalBankPossessionLimit(Database db, Connection obs, long wallet)
      throws Exception {
    System.clearProperty(VAULT_FLAG);
    // 1. Minimal DB without p8_bank_item still enforces MaxPossessionLimit via character_inventory.
    check(
        scalar(obs, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p8_bank_item'")
            == 0,
        "case7 minimal DB starts without p8_bank_item");
    insertBag(obs, 107L, 0, 6, 7008L, 3, 1);
    long afterFirstSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 6, 1);
    check(afterFirstSell == wallet + 800L, "case7 minimal sell wallet");
    long firstTicket = latestTicket(obs);
    insertBag(obs, 108L, 0, 7, 7009L, 3, 1);
    var buyBack = new BuyBackService(db);
    assertBuyBackRejected(buyBack, firstTicket);
    check(scalar(obs, "SELECT gold FROM game_character WHERE id=?", OWNER) == afterFirstSell,
        "case7 minimal rejected restore keeps wallet");
    check(scalar(obs, "SELECT count(*) FROM track2_merchant_sale WHERE id=?", firstTicket) == 1,
        "case7 minimal rejected restore keeps ticket");
    UnifiedGameLedgerRepository.update(obs, "DELETE FROM character_inventory WHERE id=?", 108L);
    var minimalRestored = buyBack.restore(OWNER, VENDOR, firstTicket);
    check(minimalRestored.wallet() == wallet, "case7 minimal restore succeeds after bag cleared");

    // 2. With p8_bank_item(category=0), personal bank copy blocks buyback without mutating gold/ticket.
    try (var st = obs.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p8_bank_item (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            owner_id INTEGER NOT NULL,
            category INTEGER NOT NULL,
            page INTEGER NOT NULL CHECK(page >= 0 AND page < 6),
            slot INTEGER NOT NULL CHECK(slot >= 0 AND slot < 48),
            item_row_id INTEGER NOT NULL,
            item_id TEXT NOT NULL,
            stack_count INTEGER NOT NULL CHECK(stack_count > 0),
            enhance_level INTEGER NOT NULL DEFAULT 0,
            grade TEXT NOT NULL DEFAULT '',
            durability REAL NOT NULL DEFAULT 0,
            option_choice TEXT NOT NULL DEFAULT '',
            UNIQUE (owner_id, category, page, slot)
          )
          """);
    }
    long afterBankSell = TownShopSync.sell(db, OWNER, VENDOR, 0, minimalRestored.slot(), 1);
    check(afterBankSell == wallet + 800L, "case7 bank sell wallet");
    long bankTicket = latestTicket(obs);
    UnifiedGameLedgerRepository.update(
        obs,
        "INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count)"
            + " VALUES(?,0,0,0,3,'Eq_UniqueLimit1_01',1)",
        OWNER);
    long txBefore = scalar(obs, TX_COUNT);
    long rowsBefore = scalar(obs, JOURNAL_COUNT);
    assertBuyBackRejected(buyBack, bankTicket);
    check(scalar(obs, "SELECT gold FROM game_character WHERE id=?", OWNER) == afterBankSell,
        "case7 bank-blocked restore keeps wallet unchanged");
    check(scalar(obs, "SELECT count(*) FROM track2_merchant_sale WHERE id=?", bankTicket) == 1,
        "case7 bank-blocked restore keeps sale ticket");
    check(scalar(obs, TX_COUNT) == txBefore && scalar(obs, JOURNAL_COUNT) == rowsBefore,
        "case7 bank-blocked restore writes no ledger rows");

    // 3. Removing personal bank record allows normal buyback.
    UnifiedGameLedgerRepository.update(
        obs,
        "DELETE FROM p8_bank_item WHERE owner_id=? AND category=0 AND item_id='Eq_UniqueLimit1_01'",
        OWNER);
    var restored = buyBack.restore(OWNER, VENDOR, bankTicket);
    check(restored.wallet() == wallet, "case7 restore succeeds after personal bank cleared");
    check(
        scalar(
                obs,
                "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id='Eq_UniqueLimit1_01'",
                OWNER)
            == 1,
        "case7 unique item restored to inventory");
    return restored.wallet();
  }

  private long case8MerchantVaultCustodyAndDuplicateReject(
      Database db, Connection obs, long wallet) throws Exception {
    System.setProperty(VAULT_FLAG, "true");
    try {
      long uid = 8010L;
      insertBag(obs, 110L, 0, 9, uid, 2, 1);
      long afterSell = TownShopSync.sell(db, OWNER, VENDOR, 0, 9, 1);
      check(afterSell == wallet + 750L, "case8 solo merchant vault sell wallet");
      long nativeTicket = latestTicket(obs);
      long vaultTicket = scalar(obs, "SELECT max(ticket) FROM p14_salvage_recovery WHERE uid=?", uid);
      check(vaultTicket > 0, "case8 p14_salvage_recovery row written");
      check(
          scalar(obs, "SELECT count(*) FROM track2_merchant_sale WHERE id=? AND was_full=1", nativeTicket)
              == 1,
          "case8 track2_merchant_sale(was_full=1) row written");
      check(StockIdentity.countActiveCustody(obs, uid) == 2L, "case8 7-table custody is 2 after vault sell");

      // 注入第二条重复外部托管记录（mail_attachments HELD）-> 两条恢复入口均必须 fail-closed 回滚
      try (var st = obs.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS mail_attachments("
                + "attach_id INTEGER PRIMARY KEY, state TEXT NOT NULL, item_uid INTEGER NOT NULL)");
      }
      UnifiedGameLedgerRepository.update(
          obs, "INSERT INTO mail_attachments(attach_id, state, item_uid) VALUES(901, 'HELD', ?)", uid);
      long txBefore = scalar(obs, TX_COUNT);
      var buyBack = new BuyBackService(db);
      var vault = new MerchantRecoveryVault(db);
      try {
        buyBack.restore(OWNER, VENDOR, nativeTicket);
        throw new AssertionError("case8 BuyBackService.restore should reject duplicate custody");
      } catch (BusinessRejectionException expected) {
        check(
            "Non-unique or absent stock identity".equals(expected.getMessage()),
            "case8 BuyBackService duplicate custody message");
      }
      try {
        vault.restore(OWNER, vaultTicket);
        throw new AssertionError("case8 MerchantRecoveryVault.restore should reject duplicate custody");
      } catch (BusinessRejectionException expected) {
        check(
            "Non-unique or absent stock identity".equals(expected.getMessage()),
            "case8 MerchantRecoveryVault duplicate custody message");
      }
      check(scalar(obs, TX_COUNT) == txBefore, "case8 rejected restores write no ledger tx");
      check(
          scalar(obs, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", vaultTicket) == 1,
          "case8 rejected restores preserve vault row");
      check(
          scalar(obs, "SELECT count(*) FROM track2_merchant_sale WHERE id=?", nativeTicket) == 1,
          "case8 rejected restores preserve native ticket");

      // 清理重复托管后，通过 BuyBackService.restore 正常恢复 -> 7 表持有回落为 1 且 p14_salvage_recovery 已清理
      UnifiedGameLedgerRepository.update(obs, "DELETE FROM mail_attachments WHERE attach_id=901");
      var restored = buyBack.restore(OWNER, VENDOR, nativeTicket);
      check(restored.wallet() == wallet, "case8 BuyBackService restore wallet");
      check(StockIdentity.countActiveCustody(obs, uid) == 1L, "case8 7-table custody returns to 1");
      check(
          scalar(obs, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", vaultTicket) == 0,
          "case8 p14_salvage_recovery cleaned after BuyBackService restore");

      // 再次出售后通过 MerchantRecoveryVault.restore 恢复 -> 7 表持有回落为 1 且 p14_salvage_recovery 已清理
      long afterSecondSell = TownShopSync.sell(db, OWNER, VENDOR, 0, restored.slot(), 1);
      check(afterSecondSell == wallet + 750L, "case8 second solo merchant vault sell wallet");
      long secondVaultTicket = scalar(obs, "SELECT max(ticket) FROM p14_salvage_recovery WHERE uid=?", uid);
      var vaultRestored = vault.restore(OWNER, secondVaultTicket);
      check(vaultRestored.wallet() == wallet, "case8 MerchantRecoveryVault restore wallet");
      check(StockIdentity.countActiveCustody(obs, uid) == 1L, "case8 7-table custody returns to 1 after vault restore");
      check(
          scalar(obs, "SELECT count(*) FROM p14_salvage_recovery WHERE ticket=?", secondVaultTicket) == 0,
          "case8 p14_salvage_recovery cleaned after MerchantRecoveryVault restore");
      return vaultRestored.wallet();
    } finally {
      System.clearProperty(VAULT_FLAG);
    }
  }

  private void assertBuyBackRejected(BuyBackService buyBack, long ticket) throws Exception {
    try {
      buyBack.restore(OWNER, VENDOR, ticket);
      throw new AssertionError("expected buyback rejection for MaxPossessionLimit=1");
    } catch (IllegalArgumentException expected) {
      check(
          "Item definition or quantity limit changed".equals(expected.getMessage()),
          "unexpected buyback rejection message: " + expected.getMessage());
    }
  }

  private void audit(Connection obs, long wallet) throws SQLException {
    check(
        scalar(
                obs,
                """
                SELECT count(*) FROM (
                  SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
                  HAVING count(*)<>2 OR sum(delta_amount)<>0 OR count(DISTINCT asset_type)<>1
                    OR count(DISTINCT item_uid)<>1 OR count(DISTINCT source_account)<>1
                    OR count(DISTINCT sink_account)<>1 OR sum(side)<>0
                )
                """)
            == 0,
        "all journal pairs balanced");
    check(scalar(obs, "SELECT count(*) FROM pragma_foreign_key_check") == 0, "foreign keys clean");
    StockIdentity.assertWallet(obs, OWNER, wallet, 0L);
  }

  private void insertBag(Connection obs, long id, int tab, int slot, long uid, int rowId, int qty)
      throws SQLException {
    UnifiedGameLedgerRepository.update(
        obs,
        """
        INSERT INTO character_inventory(
          id,character_id,slot_key,slot_index,item_serial,item_serial_hi,
          item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,tab)
        SELECT ?,?,?,?,?,?,Id,row_id,Grade,100.0,?,0,0,? FROM ItemInfo WHERE row_id=?
        """,
        id,
        OWNER,
        SlotKey.of(slot),
        slot,
        uid & 0xffffffffL,
        uid >>> 32,
        qty,
        tab,
        rowId);
  }

  private static long latestTicket(Connection obs) throws SQLException {
    return scalar(obs, "SELECT max(id) FROM track2_merchant_sale WHERE owner=?", OWNER);
  }

  private static long txId(Connection obs, String key, int opcode) throws SQLException {
    return scalar(
        obs,
        "SELECT coalesce((SELECT tx_id FROM economy_ledger_tx WHERE request_key=? AND reason_opcode=?),0)",
        key,
        opcode);
  }

  private static long scalar(Connection obs, String sql, Object... params) throws SQLException {
    return UnifiedGameLedgerRepository.scalar(obs, sql, params);
  }

  private void check(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError(detail);
    }
    checks++;
  }
}
