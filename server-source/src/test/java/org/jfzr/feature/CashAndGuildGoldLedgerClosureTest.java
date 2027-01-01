// 【模块职责】验证点券/绑点 8 条收支路径的双账本 1:1 闭环以及公会改名/技能续期/重置扣金统一记账。
// 【上游入口与下游输出】在隔离临时 SQLite 库中直连调用商城、退单、返利、扩容、染色、单机通关与公会接口。
// 【线程模型与不变量】单线程隔离测试，每次使用独立临时库并验证借贷配平、余额实读一致与失败回滚 0 行。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 CashPointJournal、StageGoldJournal 或 GuildGoldJournal 后必须运行本测试。
package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.DirectPurchaseMigration;
import org.jfzr.data.StageSettlementMigration;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.economy.zenith.StageGoldJournal;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class CashAndGuildGoldLedgerClosureTest {
  private static final long BASE_NOW_MS = 1_767_225_600_000L;

  private CashAndGuildGoldLedgerClosureTest() {}

  public static void main(String[] args) throws Exception {
    int[] checks = new int[1];
    Path dir = Files.createTempDirectory("cash-guild-ledger-closure-");
    try {
      verifySoloPurchaseCancelAndRebate(dir, checks);
      verifyExpandAndDyeDualLedger(dir, checks);
      verifySoloStageDualLedger(dir, checks);
      verifyOrdinaryAndP12NoDuplicate(dir, checks);
      verifyGuildGoldExpenses(dir, checks);
    } finally {
      deleteTree(dir);
    }
    System.out.println("PASS CashAndGuildGoldLedgerClosureTest checks=" + checks[0]);
  }

  private static void verifySoloPurchaseCancelAndRebate(Path dir, int[] checks) throws Exception {
    var solo = new SoloBalance(true, 4, 2, 3, 2, 150, 0);
    try (var db = new Database(dir.resolve("solo-shop.db").toString(), solo)) {
      seedShopDb(db, 1000, 0);
      var featureDb = new FeatureDb(db);
      var stateDao = new P12WaveStateDao(db);

      // 1. soloPurchase 纯点券 (price=200, bound=0) -> cash 1000->800, bound 0->0
      var pureBuy = featureDb.soloPurchase(1L, 101L, "prod_cash_only");
      check(checks, pureBuy.ok() && pureBuy.cashAfter() == 800, "soloPurchase 纯点券成功");
      // 2. 注入 40 绑点后 soloPurchase 混合支付 (solo_offer PACKAGE price=108 -> bound 40 + cash 68) -> cash 800->732, bound 40->0
      try (var conn = db.open()) {
        exec(conn, "UPDATE account SET bound_cash_point=40 WHERE id=1");
      }
      var mixedBuy = featureDb.soloPurchase(1L, 101L, "prod_mixed");
      check(checks, mixedBuy.ok() && mixedBuy.cashAfter() == 732,
          "soloPurchase 混合支付成功 got=" + mixedBuy);

      long pureStorageId;
      long mixedStorageId;
      try (var conn = db.open()) {
        assertDualCashTotals(checks, conn, 1L, 1000L, 40L, 732L, 0L, "soloPurchase 后双账本守恒");
        pureStorageId = scalar(conn, "SELECT id FROM character_cash_storage WHERE product_id='prod_cash_only' ORDER BY id LIMIT 1");
        mixedStorageId = scalar(conn, "SELECT id FROM character_cash_storage WHERE product_id='prod_mixed' ORDER BY id LIMIT 1");
      }

      // 3. cancelPurchase 纯点券退单 -> cash 732->932
      check(checks, CashShopStore.cancelPurchase(stateDao, 1L, 101, pureStorageId), "cancelPurchase 纯点券退单成功");
      // 4. cancelPurchase 混合退单 -> cash 932->1000, bound 0->40
      check(checks, CashShopStore.cancelPurchase(stateDao, 1L, 101, mixedStorageId), "cancelPurchase 混合退单成功");

      // 5. 再买一笔纯点券(200)产生 PENDING 返利并调用 claimPendingRebatesAtomic
      var buyForRebate = featureDb.soloPurchase(1L, 101L, "prod_cash_only");
      check(checks, buyForRebate.ok(), "返利前置购买成功");
      var rebate = P12EconomyService.claimCashShopPointRebates(stateDao, 101);
      check(checks, rebate.claimed() && rebate.claimedPoints() > 0L, "返利领取成功");

      try (var conn = db.open()) {
        long cashNow = scalar(conn, "SELECT cash_point FROM account WHERE id=1");
        long boundNow = scalar(conn, "SELECT bound_cash_point FROM account WHERE id=1");
        assertDualCashTotals(checks, conn, 1L, 1000L, 40L, cashNow, boundNow, "退单与返利后双账本守恒");
        assertRebateAndRefundRows(checks, conn, rebate.claimedPoints(), cashNow);
        verifyShopRollbackZeroRows(checks, conn, featureDb);
      }
    }
  }

  private static void verifyShopRollbackZeroRows(
      int[] checks, Connection conn, FeatureDb featureDb) throws Exception {
    long mainBefore = scalar(conn, "SELECT count(*) FROM economy_double_entry_journal");
    long cashBefore = scalar(conn, "SELECT count(*) FROM economy_cash_double_entry_journal");
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TRIGGER fail_log_solo BEFORE INSERT ON cash_purchase_log"
          + " BEGIN SELECT RAISE(ABORT,'forced'); END");
    }
    boolean threw = false;
    try {
      featureDb.soloPurchase(1L, 101L, "prod_cash_only");
    } catch (RuntimeException expected) {
      threw = true;
    }
    check(checks, threw, "soloPurchase 异常回滚抛出");
    check(checks, scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") == mainBefore,
        "soloPurchase 回滚主账本写 0 行");
    check(checks, scalar(conn, "SELECT count(*) FROM economy_cash_double_entry_journal") == cashBefore,
        "soloPurchase 回滚点券子账本写 0 行");
  }

  private static void assertRebateAndRefundRows(
      int[] checks, Connection conn, long claimedPoints, long cashNow) throws Exception {
    check(checks, scalar(conn, """
        SELECT count(*) FROM economy_double_entry_journal
        WHERE source_account='system:cash_shop' AND sink_account='account:1'
          AND asset_type='CASH_POINT' AND reason_opcode=? AND side=1
        """, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE) == 2L, "退单主账本写入 2 笔 CASH_POINT 贷方");
    check(checks, scalar(conn, """
        SELECT count(*) FROM economy_double_entry_journal
        WHERE source_account='system:cash_shop' AND sink_account='account:1'
          AND asset_type='BOUND_CASH' AND reason_opcode=? AND side=1 AND delta_amount=40
        """, P12EconomyService.OP_CASHSHOP_CANCEL_PURCHASE) == 1L, "混合退单主账本写入 BOUND_CASH=40");
    check(checks, scalar(conn, """
        SELECT count(*) FROM economy_double_entry_journal
        WHERE source_account='system:p12_cashshop_rebate' AND sink_account='account:1'
          AND asset_type='CASH_POINT' AND reason_opcode=? AND side=1
          AND delta_amount=? AND balance_after=?
        """, P12EconomyService.OP_CASHSHOP_POINT_REFUND_LIST, claimedPoints, cashNow) == 1L,
        "返利领取主账本写入 CASH_POINT 且 balance_after 匹配");
  }

  private static void verifyExpandAndDyeDualLedger(Path dir, int[] checks) throws Exception {
    try (var db = new Database(dir.resolve("expand-dye.db").toString())) {
      db.applySchema();
      DirectPurchaseMigration.apply(db);
      try (var conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE IF NOT EXISTS dye_point_product(oid_product INTEGER PRIMARY KEY, points INTEGER NOT NULL)");
        st.execute("CREATE TABLE IF NOT EXISTS account_dye_point(account_id INTEGER PRIMARY KEY, points INTEGER NOT NULL DEFAULT 0)");
        st.execute("CREATE TABLE IF NOT EXISTS dye_point_purchase(id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " account_id INTEGER NOT NULL, oid_product INTEGER NOT NULL, cash_cost INTEGER NOT NULL,"
            + " points_added INTEGER NOT NULL, old_points INTEGER NOT NULL, new_points INTEGER NOT NULL,"
            + " created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        st.execute("CREATE TABLE IF NOT EXISTS InventoryExpandInfo(OidProduct INTEGER, ExpandLevel TEXT,"
            + " CashInventoryNumber TEXT, src_file TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER NOT NULL,"
            + " SlotSize INTEGER NOT NULL, CashInventoryNumber INTEGER NOT NULL, src_file TEXT NOT NULL)");
        st.execute("INSERT INTO InventoryExtendLevelInfo VALUES (1,32,0,'GeneralInfo_CN.xml'),(2,40,1,'GeneralInfo_CN.xml')");
        st.execute("""
            INSERT OR REPLACE INTO direct_purchase_product(
              oid_product,product_id,product_name,item_count,usable_class,price,discount_price,
              category,expire_product,kpoint_limit,account_max_quantity,purchase_interval,
              sale_period_micros,is_refundable,is_presentable,is_cash_usable,is_kpoint_usable,
              is_mileage_usable,is_gold_usable,is_relation_sort_desc,product_type,product_tag,
              limit_product_count,sold_count,order_category,limit_week,limit_time,is_buyable_vip,
              enabled,source_sha256,source)
            VALUES (9001,'exp_lv1','ExpandLv1',1,0,120,0,0,0,0,0,0,0,0,0,1,0,0,0,0,1,0,0,0,0,'','',0,1,'h','test'),
                   (9002,'dye_50','Dye50',1,0,80,0,0,0,0,0,0,0,0,0,1,0,0,0,0,2,0,0,0,0,'','',0,1,'h','test')
            """);
        st.execute("INSERT INTO InventoryExpandInfo VALUES (9001,'2','1','DirectPurchaseProductInfo.xml')");
        st.execute("INSERT INTO account(id,login,password_hash,cash_point) VALUES (1,'ExpandAcc','h',500)");
        st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
            + " VALUES (101,1,0,'ExpandHero',1,60,1000,0)");
        st.execute("INSERT OR REPLACE INTO dye_point_product(oid_product,points) VALUES (9002,50)");
      }
      org.jfzr.data.InventoryCapacityMigration.apply(db);
      var capDao = new InventoryCapacityDao(db);
      var expRes = capDao.purchase(101L, 1L, "req-exp-1");
      check(checks, expRes.ok() && expRes.changed() && expRes.cash() == 380, "背包扩容扣点券成功");

      var dyeDao = new SessionValuesDao(db);
      var dyeRes = dyeDao.buyDye(1L, 101L, 9002L, "req-dye-1");
      check(checks, dyeRes.success() && dyeRes.cash() == 300 && dyeRes.after() == 50, "染色点购买扣点券成功");

      try (var conn = db.open()) {
        assertDualCashTotals(checks, conn, 1L, 500L, 0L, 300L, 0L, "背包扩容与染色点购买双账本守恒");
        check(checks, scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal
            WHERE source_account='account:1' AND sink_account='system:inventory_expand'
              AND asset_type='CASH_POINT' AND reason_opcode=1425 AND side=-1
              AND delta_amount=-120 AND balance_after=380
            """) == 1L, "背包扩容主账本分录与 balance_after=380 匹配");
        check(checks, scalar(conn, """
            SELECT count(*) FROM economy_double_entry_journal
            WHERE source_account='account:1' AND sink_account='system:dye_point'
              AND asset_type='CASH_POINT' AND reason_opcode=57398 AND side=-1
              AND delta_amount=-80 AND balance_after=300
            """) == 1L, "染色点主账本分录与 balance_after=300 匹配");
      }
    }
  }

  private static void verifySoloStageDualLedger(Path dir, int[] checks) throws Exception {
    var policy = new SoloBalance(true, 4, 2, 3, 2, 150, 0);
    try (var db = new Database(dir.resolve("solo-stage.db").toString(), policy)) {
      db.applySchema();
      try (var conn = db.open(); Statement st = conn.createStatement()) {
        seedSoloStageTables(conn, st);
      }
      var claims = new StageSettlementDao(db, new Random(11));
      var claimed = claims.claim(1L, "closure-run-1", 0);
      check(checks, claimed.ok() && !claimed.replay(), "单机通关领奖成功");

      try (var conn = db.open()) {
        long cashNow = scalar(conn, "SELECT cash_point FROM account WHERE id=11");
        long boundNow = scalar(conn, "SELECT bound_cash_point FROM account WHERE id=11");
        check(checks, cashNow > 100L && boundNow > 50L, "单机通关点券与绑点均增发");
        assertDualCashTotals(checks, conn, 11L, 100L, 50L, cashNow, boundNow, "单机通关点券/绑点双账本守恒");
        long cashRowsBefore = scalar(conn, "SELECT count(*) FROM economy_cash_double_entry_journal");
        boolean dupRejected = false;
        try (var tx = new WriteTxn(conn)) {
          StageGoldJournal.recordSoloCash(conn, 11L, 1L, "closure-run-1", cashNow, cashNow + 10L, 10L);
          tx.commit();
        } catch (P12WaveStateDao.BusinessRejectionException expected) {
          dupRejected = "Duplicate settlement".equals(expected.getMessage());
        }
        check(checks, dupRejected, "单机通关重复 requestKey 抛出 Duplicate settlement");
        check(checks, scalar(conn, "SELECT count(*) FROM economy_cash_double_entry_journal") == cashRowsBefore,
            "重复重放未向点券子账本追加行");
      }
    }
  }

  private static void verifyOrdinaryAndP12NoDuplicate(Path dir, int[] checks) throws Exception {
    try (var db = new Database(dir.resolve("no-dup.db").toString())) {
      seedShopDb(db, 1000, 0);
      var service = new FeatureService(new FeatureDb(db));
      var dao = new P12WaveStateDao(db);

      var ordinary = service.purchase(1L, 101L, "prod_cash_only");
      check(checks, ordinary.ok() && ordinary.cashAfter() == 800, "FeatureLedger 常规购买成功");

      Session alice = new Session("p12-nodup", null, null);
      alice.account("ShopAcc");
      alice.accountId(1L);
      alice.characterId(101);
      Map<String, Object> out = new LinkedHashMap<>();
      P12EconomyService.handleWave2(
          dao, 101, alice, "CashShopSystem", new Packet(P12EconomyService.OP_CASHSHOP_VIP_BOOST, new byte[0]), out);
      check(checks, Integer.valueOf(0).equals(out.get("Result")), "P12 常规点券购买成功");

      try (var conn = db.open()) {
        assertDualCashTotals(checks, conn, 1L, 1000L, 0L, 500L, 0L, "常规与 P12 购买双账本守恒且无重复记账");
        check(checks, scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") == 4L,
            "两笔购买主账本恰好 4 行(2 笔借贷对)");
        check(checks, scalar(conn, "SELECT count(*) FROM economy_cash_double_entry_journal") == 4L,
            "两笔购买点券子账本恰好 4 行(2 笔借贷对)");
      }
    }
  }

  private static void verifyGuildGoldExpenses(Path dir, int[] checks) throws Exception {
    try (var db = new Database(dir.resolve("guild-gold.db").toString());
        var conn = db.open()) {
      seedGuildGoldDb(conn, 5000L, 1000L, 300L, 500L);
      // 1. 改名扣 1000: 5000 -> 4000
      try (var tx = new WriteTxn(conn)) {
        var r = GuildDao.renameGuild(conn, 101L, "AlphaGuild", "BetaGuild", BASE_NOW_MS);
        check(checks, r.result() == 0, "公会改名成功");
        tx.commit();
      }
      assertGuildExpenseEntry(checks, conn, 101L, "guild_rename", GuildExpeditionService.OP_CHANGE_GUILD_ID, 1000L, 4000L);

      // 2. 学 2 个技能后单技能续期(300) + 批量续期(2*300=600): 4000 -> 3700 -> 3100
      try (var tx = new WriteTxn(conn)) {
        check(checks, SoloGuildProgress.learnSkill(conn, 101L, "BetaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0, "学习技能1");
        check(checks, SoloGuildProgress.learnSkill(conn, 101L, "BetaGuild", "GUILD_DEF_01", BASE_NOW_MS).result() == 0, "学习技能2");
        check(checks, SoloGuildProgress.extendSkillExpiration(conn, 101L, "BetaGuild", "GUILD_ATK_01", BASE_NOW_MS).result() == 0,
            "单技能续期成功");
        check(checks, SoloGuildProgress.extendSkillExpiration(conn, 101L, "BetaGuild", "", BASE_NOW_MS).result() == 0,
            "批量续期成功(连续第二次续期)");
        tx.commit();
      }
      assertGuildExpenseEntry(checks, conn, 101L, "guild_skill_extend",
          GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION, 300L, 3700L);
      assertGuildExpenseEntry(checks, conn, 101L, "guild_skill_extend",
          GuildExpeditionService.OP_EXTEND_GUILD_SKILL_EXPIRATION, 600L, 3100L);

      // 3. 连续两次技能重置(各 500): 3100 -> 2600 -> 2100
      try (var tx = new WriteTxn(conn)) {
        check(checks, SoloGuildProgress.resetGuildSkills(conn, 101L, "BetaGuild", BASE_NOW_MS).result() == 0, "第一次技能重置成功");
        check(checks, SoloGuildProgress.resetGuildSkills(conn, 101L, "BetaGuild", BASE_NOW_MS + 1000L).result() == 0,
            "第二次技能重置成功");
        tx.commit();
      }
      assertGuildExpenseEntry(checks, conn, 101L, "guild_skill_reset",
          GuildExpeditionService.OP_RESET_GUILD_SKILL, 500L, 2600L);
      assertGuildExpenseEntry(checks, conn, 101L, "guild_skill_reset",
          GuildExpeditionService.OP_RESET_GUILD_SKILL, 500L, 2100L);

      // 4. 余额不足 / 费用为 0 / 事务回滚写 0 行
      verifyGuildEdgeCases(checks, conn);
    }
  }

  private static void verifyGuildEdgeCases(int[] checks, Connection conn) throws Exception {
    long rowsBefore = scalar(conn, "SELECT count(*) FROM economy_double_entry_journal");
    // 余额不足: 把重置费用调到 99999
    try (var tx = new WriteTxn(conn)) {
      exec(conn, "UPDATE guild_rule SET value='99999' WHERE key='GuildSkillResetGoldCost'");
      var poor = SoloGuildProgress.resetGuildSkills(conn, 101L, "BetaGuild", BASE_NOW_MS + 2000L);
      check(checks, poor.result() == 5, "余额不足技能重置返回 5");
      exec(conn, "UPDATE guild_rule SET value='0' WHERE key='GuildSkillResetGoldCost'");
      var free = SoloGuildProgress.resetGuildSkills(conn, 101L, "BetaGuild", BASE_NOW_MS + 3000L);
      check(checks, free.result() == 0, "0 费用技能重置成功");
      tx.commit();
    }
    check(checks, scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") == rowsBefore,
        "余额不足与 0 费用均写 0 行");

    // 事务回滚: 恢复费用 500 后不提交 tx
    exec(conn, "UPDATE guild_rule SET value='500' WHERE key='GuildSkillResetGoldCost'");
    try (var tx = new WriteTxn(conn)) {
      var res = SoloGuildProgress.resetGuildSkills(conn, 101L, "BetaGuild", BASE_NOW_MS + 4000L);
      check(checks, res.result() == 0, "事务内重置扣金成功(待回滚)");
      // 不调用 tx.commit() -> close() 自动回滚
    }
    check(checks, scalar(conn, "SELECT gold FROM game_character WHERE id=101") == 2100L, "回滚后角色金币恢复 2100");
    check(checks, scalar(conn, "SELECT count(*) FROM economy_double_entry_journal") == rowsBefore, "回滚后主账本写 0 行");
    check(checks, scalar(conn, "SELECT COALESCE(SUM(delta_amount),0) FROM economy_double_entry_journal") == 0L,
        "公会金币复式账本总借贷平衡");
  }

  private static void assertGuildExpenseEntry(
      int[] checks, Connection conn, long charId, String sink, int opcode, long cost, long expectedAfter)
      throws Exception {
    String src = "character:" + charId;
    String dst = "system:" + sink;
    long txId = scalar(conn, """
        SELECT tx_id FROM economy_double_entry_journal
        WHERE source_account=? AND sink_account=? AND asset_type='GOLD' AND item_uid=0
          AND reason_opcode=? AND side=-1 AND delta_amount=? AND balance_after=?
        """, src, dst, opcode, -cost, expectedAfter);
    check(checks, txId > 0L,
        "公会扣金借方分录匹配 sink=" + sink + " cost=" + cost + " after=" + expectedAfter);
    check(checks, scalar(conn, """
        SELECT count(*) FROM economy_double_entry_journal
        WHERE tx_id=? AND source_account=? AND sink_account=? AND asset_type='GOLD' AND item_uid=0
          AND reason_opcode=? AND side=1 AND delta_amount=?
        """, txId, src, dst, opcode, cost) == 1L,
        "公会扣金贷方分录同事务配对 sink=" + sink + " cost=" + cost);
  }

  private static void assertDualCashTotals(
      int[] checks, Connection conn, long accountId, long initCash, long initBound,
      long actualCash, long actualBound, String label) throws Exception {
    String acct = "account:" + accountId;
    check(checks, scalar(conn, "SELECT COALESCE(SUM(delta_amount),0) FROM economy_double_entry_journal") == 0L,
        label + ": 主账本全局借贷平衡");
    check(checks, scalar(conn, "SELECT COALESCE(SUM(delta_amount),0) FROM economy_cash_double_entry_journal") == 0L,
        label + ": 点券子账本全局借贷平衡");
    long mainCashNet = accountNet(conn, "economy_double_entry_journal", acct, "CASH_POINT");
    long subCashNet = accountNet(conn, "economy_cash_double_entry_journal", acct, "CASH");
    long mainBoundNet = accountNet(conn, "economy_double_entry_journal", acct, "BOUND_CASH");
    long subBoundNet = accountNet(conn, "economy_cash_double_entry_journal", acct, "BOUND_CASH");
    check(checks, mainCashNet == actualCash - initCash && subCashNet == actualCash - initCash,
        label + ": 点券净变动与实值一致 main=" + mainCashNet + " sub=" + subCashNet);
    check(checks, mainBoundNet == actualBound - initBound && subBoundNet == actualBound - initBound,
        label + ": 绑点净变动与实值一致 main=" + mainBoundNet + " sub=" + subBoundNet);
  }

  private static long accountNet(Connection conn, String table, String account, String asset) throws Exception {
    return scalar(conn, "SELECT COALESCE(SUM(CASE WHEN side=-1 AND source_account=? THEN delta_amount"
        + " WHEN side=1 AND sink_account=? THEN delta_amount ELSE 0 END), 0)"
        + " FROM " + table + " WHERE asset_type=?", account, account, asset);
  }

  private static void seedSoloStageTables(Connection conn, Statement st) throws Exception {
    applyFeatureLayout(conn, st);
    StageSettlementMigration.createSettlementTables(st);
    st.execute("INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point) VALUES (11,'StageAcc','h',100,50)");
    st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,exp,gold,dia)"
        + " VALUES (1,11,0,'StageHero',1,10,0,1000,0)");
    st.execute("CREATE TABLE IF NOT EXISTS StageInfo(row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT, Level INTEGER,"
        + " RecommandLevel INTEGER, ClearExp INTEGER, ClearGold INTEGER, ClearCardReward_RewardCardCount INTEGER,"
        + " ClearCardReward_GoldRewardMin INTEGER, ClearCardReward_GoldRewardMax INTEGER, ClearCardReward_CategoryDropInfoIds TEXT)");
    st.execute("INSERT INTO StageInfo VALUES (1,'StClosure','STAGE',10,10,0,50,1,25,25,'')");
    st.execute("CREATE TABLE IF NOT EXISTS StageDifficultySettingInfo(row_id INTEGER PRIMARY KEY, Id TEXT,"
        + " StageClearBonus_ExpBonusRate TEXT, StageClearBonus_GoldBonusRate TEXT)");
    st.execute("INSERT INTO StageDifficultySettingInfo VALUES (1,'NORMAL','0','0')");
    st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT, ItemLevel INTEGER,"
        + " InventoryTab TEXT, MaxStackCount INTEGER, MaxPossessionLimit INTEGER, EquipInfo_MaxDurability REAL)");
    st.execute("INSERT INTO ItemInfo VALUES (1,'Event_Bind_EnhanceStone','HIGH',1,'MATERIAL_TAB',999,0,0)");
    st.execute("INSERT OR REPLACE INTO inventory_tab_map(tab_value,scope,code,name_cn) VALUES (3,'ROLE','MATERIAL_TAB','材料')");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INTEGER NOT NULL, SlotSize INTEGER NOT NULL,"
        + " CashInventoryNumber INTEGER NOT NULL, src_file TEXT NOT NULL)");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES (1, 32, 0, 'GeneralInfo_CN.xml')");
    st.execute("CREATE TABLE IF NOT EXISTS character_exp_curve(level INTEGER PRIMARY KEY, required_exp INTEGER NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS character_progression(character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0, updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    st.execute("INSERT INTO character_progression(character_id, skill_points) VALUES (1, 10)");
    st.execute("CREATE TABLE IF NOT EXISTS SkillPointPerLevelInfo(MinLevel INTEGER, MaxLevel INTEGER, SkillPoint INTEGER)");
    st.execute("INSERT INTO SkillPointPerLevelInfo VALUES (1, 70, 1)");
    st.execute("CREATE TABLE IF NOT EXISTS character_exp_event(character_id INTEGER NOT NULL, event_key TEXT NOT NULL, amount INTEGER NOT NULL,"
        + " source TEXT NOT NULL, old_level INTEGER NOT NULL, new_level INTEGER NOT NULL, old_exp INTEGER NOT NULL, new_exp INTEGER NOT NULL,"
        + " old_sp INTEGER NOT NULL, new_sp INTEGER NOT NULL, created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(character_id, event_key))");
    for (int lv = 1; lv <= 70; lv++) {
      st.execute("INSERT OR REPLACE INTO character_exp_curve VALUES (" + lv + ", 1000)");
    }
    st.execute("CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
    st.execute("INSERT OR REPLACE INTO gameplay_setting VALUES ('progression.max_level', '70')");
    st.execute("INSERT OR REPLACE INTO gameplay_setting VALUES ('experience.rate', '1')");
    org.jfzr.balance.SoloProgressionPolicy.init(conn, true);
    st.execute("CREATE TABLE IF NOT EXISTS solo_clear_income(character_id INTEGER, run_id TEXT, stage_id TEXT, tier TEXT,"
        + " first_clear INTEGER, gold INTEGER, cash INTEGER, bound INTEGER, PRIMARY KEY(character_id, run_id))");
    st.execute("INSERT INTO stage_settlement_run(character_id,run_id,stage_id,difficulty,clear_rank,rule_id,stage_level,vip_active,reward_count,card_count)"
        + " VALUES (1,'closure-run-1','StClosure','NORMAL','SS','rule-c',10,0,1,1)");
    st.execute("INSERT INTO stage_settlement_reward(character_id,run_id,card_index,reward_index,reward_type,kind,item_id,item_row_id,quantity,gold,grade,item_level)"
        + " VALUES (1,'closure-run-1',0,0,1,'GOLD','Gold',0,1,25,'LOW',1)");
  }

  private static void applyFeatureLayout(Connection conn, Statement st) throws Exception {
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
    FeatureStorageLayout.createTables(conn);
    FeatureStorageLayout.addColumns(conn);
  }

  private static void seedShopDb(Database db, int cash, int bound) throws Exception {
    db.applySchema();
    try (var conn = db.open(); Statement st = conn.createStatement()) {
      applyFeatureLayout(conn, st);
      st.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo (
            row_id INTEGER PRIMARY KEY, Id TEXT, Name TEXT, Name_cn TEXT, IconPath TEXT,
            IconPathByGrade_value TEXT, EquipInfo_EquipPart TEXT, Desc TEXT,
            SubCategory TEXT, InventoryTab TEXT, MaxStackCount INTEGER, Grade TEXT, SellPrice INTEGER
          )""");
      st.execute("INSERT OR REPLACE INTO ItemInfo VALUES (10,'Cash_Potion','CashPotion','点券药水','i','','','','','CONSUME_TAB',5,'RARE',100)");
      st.execute("INSERT OR REPLACE INTO inventory_tab_map(tab_value,scope,code,name_cn) VALUES (2,'ROLE','CONSUME_TAB','消耗')");
      org.jfzr.balance.SoloCatalogPolicy.install(conn);
      st.execute("INSERT INTO account(id,login,password_hash,cash_point,bound_cash_point)"
          + " VALUES (1,'ShopAcc','h'," + cash + "," + bound + ")");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia)"
          + " VALUES (101,1,0,'ShopHero',1,60,5000,0)");
      st.execute("""
          INSERT INTO cash_product(product_id,oid_product,product_name,category,price_point,on_shelf,
            product_type,is_cash_usable,is_kpoint_usable,is_refundable,item_row_id,item_id,item_count)
          VALUES ('prod_cash_only',701,'PurePack','PACKAGE',200,1,1,1,0,1,10,'Cash_Potion',1),
                 ('prod_mixed',702,'MixedPack','PACKAGE',300,0,1,1,1,1,10,'Cash_Potion',1),
                 ('entitlement_4977',703,'VipBoost','PACKAGE',300,1,1,1,0,1,10,'Cash_Potion',1)
          """);
    }
  }

  private static void seedGuildGoldDb(
      Connection conn, long startGold, long renameCost, long extendCost, long resetCost) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT NOT NULL, level INTEGER NOT NULL, gold INTEGER NOT NULL)");
      st.execute("INSERT INTO game_character VALUES (101,'GuildMaster',60," + startGold + ")");
      st.execute("CREATE TABLE game_guild(id INTEGER PRIMARY KEY, guild_id TEXT NOT NULL UNIQUE,"
          + " promotion TEXT NOT NULL DEFAULT '', master_character_id INTEGER, level INTEGER NOT NULL DEFAULT 1,"
          + " capacity INTEGER NOT NULL DEFAULT 30, novice INTEGER NOT NULL DEFAULT 0, hidden INTEGER NOT NULL DEFAULT 0,"
          + " notice_title TEXT NOT NULL DEFAULT '', notice_content TEXT NOT NULL DEFAULT '',"
          + " notice_writer TEXT NOT NULL DEFAULT '', notice_time INTEGER NOT NULL DEFAULT 0)");
      st.execute("INSERT INTO game_guild(id,guild_id,master_character_id,level,novice) VALUES (10,'AlphaGuild',101,5,0)");
      st.execute("CREATE TABLE guild_member(character_id INTEGER PRIMARY KEY, guild_id INTEGER NOT NULL,"
          + " grade TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', title TEXT NOT NULL DEFAULT '',"
          + " contribution INTEGER NOT NULL DEFAULT 0, coin INTEGER NOT NULL DEFAULT 0, joined_at INTEGER NOT NULL DEFAULT 1)");
      st.execute("INSERT INTO guild_member(character_id,guild_id,grade) VALUES (101,10,'MASTER')");
      st.execute("CREATE TABLE guild_rename_cooldown(guild_id INTEGER PRIMARY KEY, last_renamed_at INTEGER, block_expiration_ms INTEGER)");
      st.execute("CREATE TABLE p3_guild_rule(id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL, sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute("INSERT INTO p3_guild_rule VALUES (1,2,2,'GUILD_ATK_01')");
      st.execute("CREATE TABLE Skill(src_file TEXT, Id TEXT, SkillDetailInfo_MaxLevel INTEGER,"
          + " SkillDetailInfo_SpToLearn INTEGER, SkillDetailInfo_MinLevelToLearn INTEGER, SkillDetailInfo_LearnInterval INTEGER)");
      st.execute("INSERT INTO Skill VALUES ('Skill/Guild.xml','GUILD_ATK_01',2,1,2,1),('Skill/Guild.xml','GUILD_DEF_01',3,1,2,1)");
      st.execute("CREATE TABLE guild_skill_state(guild_id INTEGER NOT NULL, skill_id TEXT NOT NULL,"
          + " level INTEGER NOT NULL, sp_cost INTEGER NOT NULL, expiration_time_ms INTEGER NOT NULL,"
          + " buff_active INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(guild_id, skill_id))");
      st.execute("INSERT INTO guild_rule VALUES ('GuildRenameGoldCost','" + renameCost + "','test')");
      st.execute("INSERT INTO guild_rule VALUES ('GuildSkillExtendGoldCost','" + extendCost + "','test')");
      st.execute("INSERT INTO guild_rule VALUES ('GuildSkillResetGoldCost','" + resetCost + "','test')");
    }
  }

  private static void exec(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Connection conn, String sql, Object... args) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new AssertionError("No scalar row for: " + sql);
        }
        return rs.getLong(1);
      }
    }
  }

  private static void check(int[] checks, boolean condition, String msg) {
    if (!condition) {
      throw new AssertionError("CashAndGuildGoldLedgerClosureTest failed: " + msg);
    }
    checks[0]++;
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    }
  }
}
