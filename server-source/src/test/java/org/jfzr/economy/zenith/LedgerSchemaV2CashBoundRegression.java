/* 【模块职责】验证账本 v1->v2 原子迁移、非法资产拦截、商城点券扣款及单机副本点券/绑定点券主分录。
 * 【上游入口与下游输出】由 ZenithLedgerRegression 或独立 main 运行；在隔离临时 SQLite 库校验主账本与钱包。
 * 【线程模型与不变量】每项用例独占临时目录，所有分录满足借贷守恒、防篡改与 pragma_foreign_key_check=0。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 LedgerSchema、UnifiedGameLedgerRepository 或商城/单机结算后复跑本类。
 */

package org.jfzr.economy.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.FeatureService;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class LedgerSchemaV2CashBoundRegression {
  private static final String V1_JOURNAL_DDL = """
      CREATE TABLE economy_double_entry_journal (
        tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,
        source_account TEXT NOT NULL, sink_account TEXT NOT NULL,
        asset_type TEXT NOT NULL, item_uid INTEGER NOT NULL,
        delta_amount INTEGER NOT NULL CHECK(delta_amount BETWEEN -2147483647 AND 2147483647),
        reason_opcode INTEGER NOT NULL, balance_after INTEGER NOT NULL,
        pair_no INTEGER NOT NULL CHECK(pair_no > 0),
        side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),
        opposite INTEGER GENERATED ALWAYS AS (-delta_amount) STORED,
        PRIMARY KEY(tx_id,pair_no,side),
        CHECK(source_account <> sink_account AND length(asset_type)>0),
        CHECK((asset_type IN ('GOLD','DIA') AND item_uid=0)
              OR (asset_type GLOB 'ITEM:?*' AND item_uid<>0)),
        CHECK(balance_after>=0 OR (side<0 AND source_account GLOB 'system:*')
              OR (side>0 AND sink_account GLOB 'system:*')),
        FOREIGN KEY(tx_id,timestamp_ms,reason_opcode)
          REFERENCES economy_ledger_tx(tx_id,timestamp_ms,reason_opcode),
        UNIQUE(tx_id,pair_no,source_account,sink_account,asset_type,item_uid,delta_amount),
        FOREIGN KEY(tx_id,pair_no,source_account,sink_account,asset_type,item_uid,opposite)
          REFERENCES economy_double_entry_journal(
            tx_id,pair_no,source_account,sink_account,asset_type,item_uid,delta_amount)
          DEFERRABLE INITIALLY DEFERRED
      ) STRICT, WITHOUT ROWID
      """;

  private LedgerSchemaV2CashBoundRegression() {}

  public static void main(String[] args) throws Exception {
    int checks = verifyAll();
    System.out.println("PASS LedgerSchemaV2CashBoundRegression checks=" + checks);
  }

  static int verifyAll() throws Exception {
    int[] checks = {0};
    verifyV1ToV2MigrationAndImmutability(checks);
    verifyIllegalAssetsRejected(checks);
    verifyP12AndFeatureShopCashPointLedger(checks);
    verifySoloStageSettlementCashAndBoundLedger(checks);
    verifyCrossFlowSingleTableConservationAndOverflow(checks);
    return checks[0];
  }

  private static void verifyV1ToV2MigrationAndImmutability(int[] checks) throws Exception {
    Path dir = Files.createTempDirectory("zenith-v1-v2-migrate-");
    try (var db = new Database(dir.resolve("v1.db").toString(), SoloBalance.VANILLA);
        var conn = db.open()) {
      seedV1Ledger(conn);
      // Rollback during migration must leave v1 intact
      try (var tx = new WriteTxn(conn)) {
        var ledger = new UnifiedGameLedgerRepository(conn, 0xC30D, "migrate-rollback");
        ledger.grantAccount(77L, "stage_clear", "CASH_POINT", 50L, 50L);
        tx.rollback();
      }
      assertCheck(checks, scalar(conn, "SELECT version FROM economy_ledger_version WHERE singleton=1") == 1L,
          "rolled back migration must stay at v1");
      assertCheck(checks, scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") == 6L,
          "rolled back migration must keep all 6 v1 rows");

      // Commit migration v1 -> v2 and post CASH_POINT + BOUND_CASH
      try (var tx = new WriteTxn(conn)) {
        var ledger = new UnifiedGameLedgerRepository(conn, 0xC30D, "migrate-commit");
        ledger.grantAccount(77L, "stage_clear", "CASH_POINT", 50L, 50L);
        ledger.grantAccount(77L, "stage_clear", "BOUND_CASH", 25L, 25L);
        tx.commit();
      }
      assertCheck(checks, scalar(conn, "SELECT version FROM economy_ledger_version WHERE singleton=1") == 2L,
          "migrated ledger version must be 2");
      assertCheck(checks, scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") == 10L,
          "migrated journal must preserve 6 v1 rows and add 4 v2 rows");
      assertCheck(checks, scalar(conn,
          "SELECT count(*) FROM economy_double_entry_journal WHERE asset_type='GOLD' AND item_uid=0") == 2L,
          "v1 GOLD rows preserved");
      assertCheck(checks, scalar(conn,
          "SELECT count(*) FROM economy_double_entry_journal WHERE asset_type='DIA' AND item_uid=0") == 2L,
          "v1 DIA rows preserved");
      assertCheck(checks, scalar(conn,
          "SELECT count(*) FROM economy_double_entry_journal WHERE asset_type='ITEM:Blade' AND item_uid=5001") == 2L,
          "v1 ITEM rows preserved");
      assertBalancedAndCleanFk(checks, conn, "v1->v2 migration");
      assertImmutabilityTriggers(checks, conn);
      assertUnsupportedVersionRejected(checks, conn);
    }
  }

  private static void seedV1Ledger(Connection conn) throws SQLException {
    try (var tx = new WriteTxn(conn); Statement st = conn.createStatement()) {
      st.execute("""
          CREATE TABLE economy_ledger_version (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1), version INTEGER NOT NULL
          ) STRICT
          """);
      st.execute("""
          CREATE TABLE economy_ledger_tx (
            tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,
            reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),
            request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)
          ) STRICT
          """);
      st.execute(V1_JOURNAL_DDL);
      st.execute("""
          CREATE TABLE economy_uid_split (
            child_uid INTEGER PRIMARY KEY, parent_uid INTEGER NOT NULL,
            tx_id INTEGER NOT NULL REFERENCES economy_ledger_tx(tx_id),
            units INTEGER NOT NULL CHECK(units>0), CHECK(child_uid<>parent_uid)
          ) STRICT
          """);
      st.execute("""
          CREATE TABLE economy_system_account (
            account TEXT NOT NULL, asset TEXT NOT NULL, balance INTEGER NOT NULL,
            PRIMARY KEY(account,asset)
          ) STRICT, WITHOUT ROWID
          """);
      installV1Triggers(st);
      st.execute("INSERT INTO economy_ledger_version VALUES(1,1)");
      st.execute("INSERT INTO economy_ledger_tx(tx_id,timestamp_ms,reason_opcode,request_key) VALUES(1,1700000000000,100,'v1-seed')");
      st.execute("INSERT INTO economy_uid_split(child_uid,parent_uid,tx_id,units) VALUES(5002,5001,1,1)");
      st.execute("""
          INSERT INTO economy_double_entry_journal
            (tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,delta_amount,reason_opcode,balance_after,pair_no,side)
          VALUES
            (1,1700000000000,'system:stage_clear','character:1','GOLD',0,-500,100,-500,1,-1),
            (1,1700000000000,'system:stage_clear','character:1','GOLD',0, 500,100, 500,1, 1),
            (1,1700000000000,'system:reward','character:1','DIA',0,-100,100,-100,2,-1),
            (1,1700000000000,'system:reward','character:1','DIA',0, 100,100, 100,2, 1),
            (1,1700000000000,'system:drop','character:1','ITEM:Blade',5001,-1,100,-1,3,-1),
            (1,1700000000000,'system:drop','character:1','ITEM:Blade',5001, 1,100, 1,3, 1)
          """);
      tx.commit();
    }
  }

  private static void installV1Triggers(Statement st) throws SQLException {
    String[][] specs = {
        {"economy_double_entry_journal", "tx_id=NEW.tx_id AND pair_no=NEW.pair_no AND side=NEW.side"},
        {"economy_ledger_tx", "tx_id=NEW.tx_id OR request_key=NEW.request_key"},
        {"economy_uid_split", "child_uid=NEW.child_uid"}
    };
    for (String[] spec : specs) {
      for (String action : new String[] {"UPDATE", "DELETE", "INSERT"}) {
        String guard = action.equals("INSERT")
            ? " WHEN EXISTS(SELECT 1 FROM " + spec[0] + " WHERE " + spec[1] + ")"
            : "";
        st.execute("CREATE TRIGGER " + spec[0] + "_immutable_" + action
            + " BEFORE " + action + " ON " + spec[0] + guard
            + " BEGIN SELECT RAISE(ABORT,'Immutable economy record'); END");
      }
    }
  }

  private static void assertImmutabilityTriggers(int[] checks, Connection conn) throws SQLException {
    String[] tamperSql = {
        "DELETE FROM economy_double_entry_journal",
        "UPDATE economy_double_entry_journal SET balance_after=0",
        """
        INSERT OR REPLACE INTO economy_double_entry_journal
        SELECT tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,delta_amount,
               reason_opcode,balance_after+1,pair_no,side
        FROM economy_double_entry_journal LIMIT 1
        """,
        "UPDATE economy_ledger_tx SET timestamp_ms=0",
        "DELETE FROM economy_uid_split"
    };
    for (String sql : tamperSql) {
      try (var st = conn.createStatement()) {
        st.execute(sql);
        throw new AssertionError("Tamper unexpectedly succeeded: " + sql);
      } catch (SQLException expected) {
        assertCheck(checks, expected.getMessage().contains("Immutable economy record"),
            "immutability trigger blocked tamper");
      }
    }
    try (var tx = new WriteTxn(conn); var st = conn.createStatement()) {
      st.execute("""
          INSERT INTO economy_double_entry_journal
          SELECT tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,delta_amount,
                 reason_opcode,balance_after,9999,side
          FROM economy_double_entry_journal WHERE side=-1 LIMIT 1
          """);
      tx.commit();
      throw new AssertionError("Single-sided journal insert committed after v2 migration");
    } catch (SQLException expected) {
      assertCheck(checks, expected.getMessage().contains("FOREIGN KEY"),
          "deferred self-FK preserved after v2 migration");
    }
  }

  private static void assertUnsupportedVersionRejected(int[] checks, Connection conn) throws Exception {
    try (var tx = new WriteTxn(conn); var st = conn.createStatement()) {
      st.execute("UPDATE economy_ledger_version SET version=3 WHERE singleton=1");
      try {
        LedgerSchema.install(conn);
        throw new AssertionError("version=3 should be rejected");
      } catch (SQLException expected) {
        assertCheck(checks, expected.getMessage().contains("Unsupported ledger version"),
            "version > 2 rejected with Unsupported ledger version");
      }
      tx.rollback();
    }
  }

  private static void verifyIllegalAssetsRejected(int[] checks) throws Exception {
    Path dir = Files.createTempDirectory("zenith-v2-illegal-asset-");
    try (var db = new Database(dir.resolve("illegal.db").toString(), SoloBalance.VANILLA);
        var conn = db.open()) {
      try (var tx = new WriteTxn(conn)) {
        LedgerSchema.install(conn);
        tx.commit();
      }
      assertCheck(checks, scalar(conn, "SELECT version FROM economy_ledger_version WHERE singleton=1") == 2L,
          "fresh install creates v2 schema directly");
      expectCheckConstraint(checks, conn, "UNKNOWN", 0L, "unknown asset_type rejected");
      expectCheckConstraint(checks, conn, "CASH_POINT", 42L, "CASH_POINT with nonzero item_uid rejected");
      expectCheckConstraint(checks, conn, "BOUND_CASH", 99L, "BOUND_CASH with nonzero item_uid rejected");
    }
  }

  private static void expectCheckConstraint(
      int[] checks, Connection conn, String asset, long uid, String label) throws SQLException {
    try (var tx = new WriteTxn(conn)) {
      var ledger = new UnifiedGameLedgerRepository(conn, 0xC30D, null);
      ledger.transfer("account:1", "system:cash_shop", asset, uid, 10L, 90L, 10L);
      tx.commit();
      throw new AssertionError("Expected CHECK failure: " + label);
    } catch (SQLException expected) {
      assertCheck(checks, expected.getMessage().contains("CHECK"), label);
    }
  }

  private static void verifyP12AndFeatureShopCashPointLedger(int[] checks) throws Exception {
    Path dir = Files.createTempDirectory("zenith-v2-shops-");
    try (var db = new Database(dir.resolve("shops.db").toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      var featureDb = new FeatureDb(db);
      var service = new FeatureService(featureDb);
      var dao = new P12WaveStateDao(db);
      try (var conn = db.open(); var st = conn.createStatement()) {
        applyFeatureSchema(conn);
        st.execute("""
            CREATE TABLE IF NOT EXISTS ItemInfo(
              row_id INTEGER PRIMARY KEY, Id TEXT, Name TEXT, IconPath TEXT, Desc TEXT,
              SubCategory TEXT, InventoryTab TEXT, MaxStackCount INTEGER, Grade TEXT, SellPrice INTEGER
            )""");
        st.execute("INSERT OR REPLACE INTO ItemInfo VALUES (10,'Cash_Potion','CashPotion','i','','','CONSUME_TAB',5,'RARE',100)");
        st.execute("INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES (1,'ShopV2','h',1000,0)");
        st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) VALUES (101,1,0,'ShopV2',1,60,5000,0)");
        st.execute("""
            INSERT INTO cash_product(product_id,oid_product,product_name,category,price_point,on_shelf,
              product_type,is_cash_usable,is_kpoint_usable,item_row_id,item_id,item_count)
            VALUES ('entitlement_4977',701,'VipBoost','PACKAGE',300,1,1,1,0,10,'Cash_Potion',1),
                   ('prod_vanilla_250',702,'VanillaPack','PACKAGE',250,1,1,1,0,10,'Cash_Potion',2)
            """);
      }

      // 1. P12 cash shop entitlement purchase (300 CASH_POINT): 1000 -> 700
      Session alice = new Session("p12-v2", null, null);
      alice.account("ShopV2");
      alice.accountId(1L);
      alice.characterId(101);
      Map<String, Object> out = new LinkedHashMap<>();
      P12EconomyService.handleWave2(
          dao, 101, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]), out);
      assertCheck(checks, Integer.valueOf(0).equals(out.get("Result")), "P12 cash shop purchase succeeded");

      // 2. Ordinary FeatureLedger purchase (250 CASH_POINT): 700 -> 450
      var ordinary = service.purchase(1L, 101L, "prod_vanilla_250");
      assertCheck(checks, ordinary.ok() && ordinary.cashAfter() == 450, "ordinary FeatureLedger purchase succeeded");

      try (var conn = db.open()) {
        assertCheck(checks, scalar(conn, "SELECT cash_point FROM account WHERE id=1") == 450L,
            "account cash_point equals 450 after both purchases");
        assertCheck(checks, scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal
            WHERE source_account='account:1' AND sink_account='system:p12_cashshop'
              AND asset_type='CASH_POINT' AND item_uid=0
            """) == 2L, "P12 cash shop wrote 2 paired CASH_POINT rows");
        assertCheck(checks, scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal
            WHERE source_account='account:1' AND sink_account='system:p12_cashshop'
              AND asset_type='CASH_POINT' AND item_uid=0 AND side=-1
              AND delta_amount=-300 AND balance_after=700
            """) == 1L, "P12 cash shop debit leg matches balance_after=700");
        assertCheck(checks, scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal
            WHERE source_account='account:1' AND sink_account='system:cash_shop'
              AND asset_type='CASH_POINT' AND item_uid=0
            """) == 2L, "FeatureLedger wrote 2 paired CASH_POINT rows");
        assertCheck(checks, scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal
            WHERE source_account='account:1' AND sink_account='system:cash_shop'
              AND asset_type='CASH_POINT' AND item_uid=0 AND side=-1
              AND delta_amount=-250 AND balance_after=450
            """) == 1L, "FeatureLedger debit leg matches balance_after=450");
        assertBalancedAndCleanFk(checks, conn, "P12 and FeatureLedger purchases");

        // 3. Downstream failure rolls back both account.cash_point and economy_double_entry_journal
        try (var st = conn.createStatement()) {
          st.execute("CREATE TRIGGER fail_log BEFORE INSERT ON cash_purchase_log BEGIN SELECT RAISE(ABORT,'forced log failure'); END");
        }
        boolean featureRolledBack = false;
        try {
          service.purchase(1L, 101L, "prod_vanilla_250");
        } catch (IllegalStateException expected) {
          featureRolledBack = true;
        }
        assertCheck(checks, featureRolledBack, "FeatureLedger downstream failure threw");
        boolean p12RolledBack = false;
        Map<String, Object> failOut = new LinkedHashMap<>();
        try {
          P12EconomyService.handleWave2(
              dao, 101, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]), failOut);
        } catch (IllegalStateException expected) {
          p12RolledBack = true;
        }
        assertCheck(checks, p12RolledBack || !Integer.valueOf(0).equals(failOut.get("Result")),
            "P12 cash shop downstream failure rolled back");
        assertCheck(checks, scalar(conn, "SELECT cash_point FROM account WHERE id=1") == 450L,
            "failed shop purchases did not deduct account.cash_point");
        assertCheck(checks, scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") == 4L,
            "failed shop purchases wrote 0 journal rows");
      }
    }
  }

  private static void verifySoloStageSettlementCashAndBoundLedger(int[] checks) throws Exception {
    Path dir = Files.createTempDirectory("zenith-v2-solo-stage-");
    var policy = new SoloBalance(true, 4, 2, 3, 2, 150, 0);
    try (var db = new Database(dir.resolve("solo-stage.db").toString(), policy)) {
      seedSoloStageSchema(db);
      var claims = new StageSettlementDao(db, new Random(7));
      var claimed = claims.claim(1L, "solo-v2-run-1", 0);
      assertCheck(checks, claimed.ok() && !claimed.replay(), "solo stage claim succeeded");

      try (var conn = db.open()) {
        long cashAfter = scalar(conn, "SELECT cash_point FROM account WHERE id=11");
        long boundAfter = scalar(conn, "SELECT bound_cash_point FROM account WHERE id=11");
        long soloCash = scalar(conn, "SELECT cash FROM solo_clear_income WHERE character_id=1 AND run_id='solo-v2-run-1'");
        long soloBound = scalar(conn, "SELECT bound FROM solo_clear_income WHERE character_id=1 AND run_id='solo-v2-run-1'");
        assertCheck(checks, soloCash > 0 && cashAfter == 100L + soloCash, "solo cash credited to account");
        assertCheck(checks, soloBound > 0 && boundAfter == 50L + soloBound, "solo bound cash credited to account");
        assertCheck(checks, scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal j
            JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
            WHERE t.request_key='stage:solo-cash:1:solo-v2-run-1'
              AND j.source_account='system:stage_clear' AND j.sink_account='account:11'
              AND j.asset_type='CASH_POINT' AND j.item_uid=0
              AND j.side=1 AND j.delta_amount=? AND j.balance_after=?
            """, soloCash, cashAfter) == 1L, "solo CASH_POINT grant entry matches account.cash_point");
        assertCheck(checks, scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal j
            JOIN economy_ledger_tx t ON t.tx_id=j.tx_id
            WHERE t.request_key='stage:solo-bound:1:solo-v2-run-1'
              AND j.source_account='system:stage_clear' AND j.sink_account='account:11'
              AND j.asset_type='BOUND_CASH' AND j.item_uid=0
              AND j.side=1 AND j.delta_amount=? AND j.balance_after=?
            """, soloBound, boundAfter) == 1L, "solo BOUND_CASH grant entry matches account.bound_cash_point");
        assertBalancedAndCleanFk(checks, conn, "solo stage settlement");

        // Duplicate request_key replay must throw BusinessRejectionException and write 0 duplicate rows
        long rowsBeforeReplay = scalar(conn, "SELECT count(*) FROM economy_double_entry_journal");
        try (var tx = new WriteTxn(conn)) {
          StageGoldJournal.recordSoloCash(conn, 11L, 1L, "solo-v2-run-1", cashAfter, cashAfter + soloCash, soloCash);
          tx.commit();
          throw new AssertionError("duplicate solo-cash request_key should reject");
        } catch (BusinessRejectionException expected) {
          assertCheck(checks, "Duplicate settlement".equals(expected.getMessage()),
              "duplicate solo-cash request_key rejected");
        }
        try (var tx = new WriteTxn(conn)) {
          StageGoldJournal.recordSoloBoundCash(conn, 11L, 1L, "solo-v2-run-1", boundAfter, boundAfter + soloBound, soloBound);
          tx.commit();
          throw new AssertionError("duplicate solo-bound request_key should reject");
        } catch (BusinessRejectionException expected) {
          assertCheck(checks, "Duplicate settlement".equals(expected.getMessage()),
              "duplicate solo-bound request_key rejected");
        }
        assertCheck(checks, scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") == rowsBeforeReplay,
            "duplicate solo request_key replays wrote 0 rows");
      }
    }
  }

  private static void verifyCrossFlowSingleTableConservationAndOverflow(int[] checks)
      throws Exception {
    Path dir = Files.createTempDirectory("zenith-v2-cross-flow-");
    String dbPath = dir.resolve("cross.db").toString();
    try (var db = new Database(dbPath, SoloBalance.VANILLA);
        var dbSolo = new Database(dbPath, SoloBalance.from(new Properties()))) {
      seedCrossFlowSchema(db);
      var featureDb = new FeatureDb(db);
      var featureDbSolo = new FeatureDb(dbSolo);
      var service = new FeatureService(featureDb);
      var dao = new P12WaveStateDao(db);
      Session alice = new Session("cross-flow", null, null);
      alice.account("CrossAcc");
      alice.accountId(1L);
      alice.characterId(101);

      // 1. 关卡单人奖励 (CASH_POINT +200, BOUND_CASH +20) -> 1200 / 40
      try (var conn = db.open(); var tx = new WriteTxn(conn); var st = conn.createStatement()) {
        st.execute("UPDATE account SET cash_point=1200, bound_cash_point=40 WHERE id=1");
        StageGoldJournal.recordSoloCash(conn, 1L, 101L, "cross-run-1", 1000L, 1200L, 200L);
        StageGoldJournal.recordSoloBoundCash(conn, 1L, 101L, "cross-run-1", 20L, 40L, 20L);
        tx.commit();
      }
      assertRowCount(checks, db, 4L, "stage solo cash + bound wrote 4 rows");

      // 2. 主商城购买 (0xC30D): 混合消费 + 纯点券消费 (产返利)
      var mainMix = featureDbSolo.soloPurchase(1L, 101L, "prod_main_mix");
      assertCheck(checks, mainMix.ok(), "main shop mixed purchase ok");
      assertRowCount(checks, db, 8L, "main shop mixed purchase wrote 4 rows (2 per asset)");
      long mixStorageId;
      try (var conn = db.open()) {
        mixStorageId = scalar(conn, "SELECT MAX(id) FROM character_cash_storage WHERE character_id=101");
      }
      var mainCash = featureDbSolo.soloPurchase(1L, 101L, "prod_main_rebate");
      assertCheck(checks, mainCash.ok(), "main shop cash purchase ok");
      assertRowCount(checks, db, 10L, "main shop cash purchase wrote 2 rows");

      // 3. 特色商店购买 (FeatureLedger): 150 CASH_POINT
      var featureBuy = service.purchase(1L, 101L, "prod_feature_150");
      assertCheck(checks, featureBuy.ok(), "feature shop purchase ok");
      assertRowCount(checks, db, 12L, "feature shop purchase wrote 2 rows (no double-write)");

      // 4. 权益商城点券发货 (P12EntitlementTransactions): 300 CASH_POINT
      Map<String, Object> vipOut = new LinkedHashMap<>();
      P12EconomyService.handleWave2(
          dao, 101, alice, "CashShopSystem",
          new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]), vipOut);
      assertCheck(checks, Integer.valueOf(0).equals(vipOut.get("Result")), "P12 VIP purchase ok");
      assertRowCount(checks, db, 14L, "P12 entitlement purchase wrote 2 rows (no double-write)");

      // 5. 主商城退款 (0x5706): 退回 prod_main_mix (40 cash + 160 bound), 同时作废其返利
      Map<String, Object> refundOut = new LinkedHashMap<>();
      P12EconomyService.handleWave2(
          dao, 101, alice, "CashShopSystem",
          new Packet(
              P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE,
              new PacketWriter().u64(mixStorageId).toByteArray()),
          refundOut);
      assertCheck(checks, Integer.valueOf(0).equals(refundOut.get("Result")), "0x5706 refund ok");
      assertRowCount(checks, db, 18L, "0x5706 mixed refund wrote 4 rows (2 per asset)");

      // 6. 权益商城返利领取 (0x1BAD): 领取 prod_main_rebate 产生的返利
      var rebate = P12EconomyService.claimCashShopPointRebates(dao, 101);
      assertCheck(checks, rebate.claimed() && rebate.claimedPoints() > 0L, "0x1BAD rebate claim ok");
      assertRowCount(checks, db, 20L, "0x1BAD rebate claim wrote 2 rows");

      // 7. 染色购买 (SessionValuesDao.buyDye 0xE036): 80 CASH_POINT
      var dyeOk = new SessionValuesDao(db).buyDye(1L, 101L, 5001L);
      assertCheck(checks, dyeOk.success(), "dye purchase ok");
      assertRowCount(checks, db, 22L, "dye purchase wrote 2 rows");

      // 8. 背包扩容 (InventoryCapacityDao.purchase 0x0591): 150 CASH_POINT
      var expandOk = new InventoryCapacityDao(db).purchase(101L, 1L, "cross-expand-1");
      assertCheck(checks, expandOk.ok() && expandOk.changed(), "inventory expand ok");
      assertRowCount(checks, db, 24L, "inventory expand wrote 2 rows");

      // 单表全链路守恒核对 + 独立点券表不创建
      try (var conn = db.open()) {
        assertBalancedAndCleanFk(checks, conn, "cross-6-flow unified ledger");
        assertCheck(checks,
            scalar(conn, "SELECT coalesce(sum(delta_amount),0) FROM economy_double_entry_journal") == 0L,
            "global journal delta sum == 0");
        assertCheck(checks,
            scalar(conn,
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_cash_double_entry_journal'")
                == 0L,
            "legacy economy_cash_double_entry_journal not created on fresh DB");
        long cashNow = scalar(conn, "SELECT cash_point FROM account WHERE id=1");
        long boundNow = scalar(conn, "SELECT bound_cash_point FROM account WHERE id=1");
        String netSql = """
            SELECT coalesce(sum(
              CASE WHEN side=-1 AND source_account='account:1' THEN delta_amount
                   WHEN side=1 AND sink_account='account:1' THEN delta_amount
                   ELSE 0 END), 0)
            FROM economy_double_entry_journal WHERE asset_type=? AND item_uid=0
            """;
        assertCheck(checks, scalar(conn, netSql, "CASH_POINT") == cashNow - 1000L,
            "account:1 CASH_POINT net journal delta equals account.cash_point delta");
        assertCheck(checks, scalar(conn, netSql, "BOUND_CASH") == boundNow - 20L,
            "account:1 BOUND_CASH net journal delta equals account.bound_cash_point delta");

        // 9. 超 Integer.MAX_VALUE 余额入账被 CashPointJournal.credit 拒绝并抛 BusinessRejectionException
        long rowsBeforeOverflow = scalar(conn, "SELECT count(*) FROM economy_double_entry_journal");
        boolean rejectedDirect = false;
        try (var tx = new WriteTxn(conn)) {
          CashPointJournal.credit(
              conn, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE, "overflow-test", 1L,
              "cash_shop", 10L, 0L, (long) Integer.MAX_VALUE + 1L, 0L);
          tx.commit();
        } catch (BusinessRejectionException expected) {
          rejectedDirect = expected.getMessage().contains("out of range");
        }
        assertCheck(checks, rejectedDirect, "CashPointJournal.credit rejects balance > Integer.MAX_VALUE");

        // 通过返利领取路径触发超 Integer.MAX_VALUE 余额也必须拒绝且零写入
        try (var tx = new WriteTxn(conn); var st = conn.createStatement()) {
          st.execute("UPDATE account SET cash_point=" + (Integer.MAX_VALUE - 5) + " WHERE id=1");
          st.execute("""
              INSERT INTO p12_cashshop_point_ledger(
                purchase_log_id,account_id,character_id,oid_product,spent_points,rebate_points,
                status,created_at,claimed_at,updated_at)
              VALUES (999001,1,101,2002,200,10,'PENDING',1000,0,0)
              """);
          tx.commit();
        }
        boolean rejectedRebate = false;
        try {
          var overflowRebate = P12EconomyService.claimCashShopPointRebates(dao, 101);
          rejectedRebate = !overflowRebate.claimed();
        } catch (BusinessRejectionException expected) {
          rejectedRebate = true;
        }
        assertCheck(checks, rejectedRebate, "rebate claim exceeding Integer.MAX_VALUE rejected");
        assertCheck(checks,
            scalar(conn, "SELECT cash_point FROM account WHERE id=1") == (long) Integer.MAX_VALUE - 5L,
            "rejected overflow rebate rolled back account.cash_point");
        assertCheck(checks,
            scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") == rowsBeforeOverflow,
            "rejected overflow credits wrote 0 journal rows");
      }
    }
  }

  private static void assertRowCount(int[] checks, Database db, long expected, String label)
      throws SQLException {
    try (var conn = db.open()) {
      long actual = scalar(conn, "SELECT count(*) FROM economy_double_entry_journal");
      assertCheck(checks, actual == expected, label + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void seedCrossFlowSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var st = conn.createStatement()) {
      applyFeatureSchema(conn);
      st.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, Name_cn TEXT DEFAULT '',
            IconPath TEXT DEFAULT '', IconPathByGrade_value TEXT DEFAULT '',
            EquipInfo_EquipPart TEXT DEFAULT '', InventoryTab TEXT NOT NULL,
            MaxStackCount INTEGER NOT NULL DEFAULT 1, Grade TEXT DEFAULT 'NORMAL',
            EquipInfo_MaxDurability REAL DEFAULT 100
          )""");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES (10,'Cash_Potion','CashPotion','i','','','CONSUME_TAB',5,'RARE',100)");
      st.execute("""
          CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo (
            ExpandLevel INTEGER NOT NULL, SlotSize INTEGER NOT NULL,
            CashInventoryNumber INTEGER NOT NULL, src_file TEXT NOT NULL
          )""");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES (1,40,0,'GeneralInfo_CN.xml'),(1001,48,1,'GeneralInfo_CN.xml'),(1002,56,2,'GeneralInfo_CN.xml'),(1003,64,3,'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS direct_purchase_product(oid_product INTEGER PRIMARY KEY, price INTEGER NOT NULL, discount_price INTEGER NOT NULL DEFAULT 0, product_type INTEGER NOT NULL DEFAULT 5, enabled INTEGER NOT NULL DEFAULT 1, is_cash_usable INTEGER NOT NULL DEFAULT 1, sold_count INTEGER NOT NULL DEFAULT 0, limit_product_count INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_expansion_product(expand_level INTEGER PRIMARY KEY, oid_product INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_expansion_purchase(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, expand_level INTEGER NOT NULL, oid_product INTEGER NOT NULL, cash_price INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_expansion_request(character_id INTEGER NOT NULL, request_key TEXT NOT NULL, expand_level INTEGER NOT NULL, PRIMARY KEY(character_id, request_key))");
      st.execute("CREATE TABLE IF NOT EXISTS dye_point_product(oid_product INTEGER PRIMARY KEY, points INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS dye_point_purchase(id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL, oid_product INTEGER NOT NULL, cash_cost INTEGER NOT NULL, points_added INTEGER NOT NULL, old_points INTEGER NOT NULL, new_points INTEGER NOT NULL)");
      st.execute("INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES (1,'CrossAcc','h',1000,20)");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia) VALUES (101,1,0,'CrossAcc',1,60,5000,0)");
      st.execute("""
          INSERT INTO cash_product(product_id,oid_product,product_name,category,price_point,on_shelf,
            product_type,is_cash_usable,is_kpoint_usable,is_refundable,item_row_id,item_id,item_count)
          VALUES ('prod_main_mix',2001,'MainMix','PACKAGE',1000,0,1,1,1,1,10,'Cash_Potion',1),
                 ('prod_main_rebate',2002,'MainRebate','PACKAGE',500,1,1,1,0,1,10,'Cash_Potion',1),
                 ('prod_feature_150',2003,'FeaturePack','PACKAGE',150,1,1,1,0,0,10,'Cash_Potion',1),
                 ('entitlement_4977',701,'VipBoost','PACKAGE',300,1,1,1,0,0,10,'Cash_Potion',1)
          """);
      st.execute("INSERT INTO direct_purchase_product(oid_product,price,discount_price,product_type,enabled,is_cash_usable) VALUES (3001,150,0,5,1,1),(5001,80,0,7,1,1)");
      st.execute("INSERT INTO inventory_expansion_product(expand_level,oid_product) VALUES (1003,3001)");
      st.execute("INSERT INTO dye_point_product(oid_product,points) VALUES (5001,10)");
    }
  }

  private static void seedSoloStageSchema(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var st = conn.createStatement()) {
      applyFeatureSchema(conn);
      org.jfzr.data.StageSettlementMigration.createSettlementTables(st);
      st.execute("INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES (11,'SoloAcc','h',100,50)");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia) VALUES (1,11,0,'SoloHero',1,10,0,1000,0)");
      st.execute("""
          CREATE TABLE IF NOT EXISTS StageInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, Level INTEGER, RecommandLevel INTEGER, ClearExp INTEGER, ClearGold INTEGER,
            ClearCardReward_RewardCardCount INTEGER, ClearCardReward_GoldRewardMin INTEGER,
            ClearCardReward_GoldRewardMax INTEGER, ClearCardReward_CategoryDropInfoIds TEXT
          )""");
      st.execute("INSERT INTO StageInfo VALUES (1,'StSoloV2','STAGE',10,10,0,50,1,25,25,'')");
      st.execute("""
          CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT
          )""");
      st.execute("INSERT INTO StageDifficultySettingInfo VALUES (1,'NORMAL','0','0')");
      st.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, ItemLevel INTEGER,
            InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL
          )""");
      st.execute("INSERT INTO ItemInfo VALUES (1,'Event_Bind_EnhanceStone','HIGH',1,'MATERIAL_TAB',999,0,0)");
      st.execute("INSERT OR REPLACE INTO inventory_tab_map(tab_value,scope,code,name_cn) VALUES (3,'ROLE','MATERIAL_TAB','材料')");
      st.execute("""
          CREATE TABLE IF NOT EXISTS character_inventory_expansion(
            character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0
          )""");
      st.execute("""
          CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(
            ExpandLevel INTEGER NOT NULL, SlotSize INTEGER NOT NULL,
            CashInventoryNumber INTEGER NOT NULL, src_file TEXT NOT NULL
          )""");
      st.execute("INSERT INTO InventoryExtendLevelInfo VALUES (1, 32, 0, 'GeneralInfo_CN.xml')");
      st.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute("INSERT INTO character_progression(character_id, skill_points) VALUES (1, 10)");
      st.execute("CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo(MinLevel INTEGER, MaxLevel INTEGER, SkillPoint INTEGER)");
      st.execute("INSERT INTO SkillPointPerLevelInfo VALUES (1, 70, 1)");
      st.execute("CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL, source TEXT NOT NULL, old_level INTEGER NOT NULL, new_level INTEGER NOT NULL, old_exp INTEGER NOT NULL, new_exp INTEGER NOT NULL, old_sp INTEGER NOT NULL, new_sp INTEGER NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))");
      for (int lv = 1; lv <= 70; lv++) {
        st.execute("INSERT OR REPLACE INTO character_exp_curve VALUES (" + lv + ", 1000)");
      }
      st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      st.execute("INSERT OR REPLACE INTO gameplay_setting VALUES ('progression.max_level', '70')");
      st.execute("INSERT OR REPLACE INTO gameplay_setting VALUES ('experience.rate', '1')");
      org.jfzr.balance.SoloProgressionPolicy.init(conn, true);
      st.execute("""
          CREATE TABLE IF NOT EXISTS solo_clear_income(
            character_id INTEGER, run_id TEXT, stage_id TEXT, tier TEXT,
            first_clear INTEGER, gold INTEGER, cash INTEGER, bound INTEGER,
            PRIMARY KEY(character_id, run_id)
          )""");
      st.execute("""
          INSERT INTO stage_settlement_run(
            character_id,run_id,stage_id,difficulty,clear_rank,rule_id,stage_level,vip_active,reward_count,card_count)
          VALUES (1,'solo-v2-run-1','StSoloV2','NORMAL','SS','rule-v2',10,0,1,1)
          """);
      st.execute("""
          INSERT INTO stage_settlement_reward(
            character_id,run_id,card_index,reward_index,reward_type,kind,item_id,item_row_id,quantity,gold,grade,item_level)
          VALUES (1,'solo-v2-run-1',0,0,1,'GOLD','Gold',0,1,25,'LOW',1)
          """);
    }
  }

  private static void applyFeatureSchema(Connection conn) throws Exception {
    try (var st = conn.createStatement()) {
      st.execute("""
          CREATE TABLE IF NOT EXISTS character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,
            item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_id TEXT NOT NULL DEFAULT '', item_row_id INTEGER DEFAULT 0,
            grade TEXT NOT NULL DEFAULT 'NORMAL', durability REAL NOT NULL DEFAULT 100.0,
            stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0,
            tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,
            expire_time TEXT, option_choice TEXT
          )""");
    }
    var layout = Class.forName("org.jfzr.feature.FeatureStorageLayout");
    var createTables = layout.getDeclaredMethod("createTables", Connection.class);
    createTables.setAccessible(true);
    createTables.invoke(null, conn);
    var addColumns = layout.getDeclaredMethod("addColumns", Connection.class);
    addColumns.setAccessible(true);
    addColumns.invoke(null, conn);
  }

  private static void assertBalancedAndCleanFk(int[] checks, Connection conn, String label)
      throws SQLException {
    assertCheck(checks, scalar(conn, """
        SELECT count(*) FROM (
          SELECT tx_id,pair_no FROM economy_double_entry_journal GROUP BY tx_id,pair_no
          HAVING count(*)<>2 OR sum(delta_amount)<>0 OR count(DISTINCT asset_type)<>1
            OR count(DISTINCT item_uid)<>1 OR count(DISTINCT source_account)<>1
            OR count(DISTINCT sink_account)<>1 OR sum(side)<>0
        )
        """) == 0L, label + ": double-entry pairs strictly balanced");
    assertCheck(checks, scalar(conn, "SELECT count(*) FROM pragma_foreign_key_check") == 0L,
        label + ": pragma_foreign_key_check == 0");
  }

  private static long scalar(Connection conn, String sql, Object... args) throws SQLException {
    return UnifiedGameLedgerRepository.scalar(conn, sql, args);
  }

  private static void assertCheck(int[] checks, boolean condition, String detail) {
    if (!condition) {
      throw new AssertionError(detail);
    }
    checks[0]++;
  }
}
