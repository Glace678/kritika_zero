/* 【模块职责】验证未领邮件清算按真实托管账户未清正余额门禁，禁止虚构 escrow:mail:orphan:* 借记。
 * 【上游入口与下游输出】通过 LedgerFixture 驱动 MailService 与 OrdinaryMailJournal，核对复式账本与孤儿托管余额。
 * 【线程模型与不变量】所有单笔测试在独立临时 SQLite 中顺序执行；未入账邮件不得写入任何分录，真实托管清算后净额归零。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 MailEscrow 或 OrdinaryMailJournal 后运行本回归及 LoopG11/PhaseD/ZenithLedger 回归。
 */

package org.jfzr.economy.zenith;

import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;

public final class MailEscrowLiquidationOrphanGuardRegression {
  private static final String ITEM_ASSET = "ITEM:" + LedgerFixture.MATERIAL;

  private MailEscrowLiquidationOrphanGuardRegression() {}

  public static void main(String[] args) throws Exception {
    int total = 0;
    total += testUnbookedSystemMailSkipsOrphanJournal();
    total += testRealEscrowPositiveBalanceForfeitsExactUnsettled();
    total += testPartialBookedAndUnsettledFallbackPath();
    total += testIdempotentLiquidationAndReplayProtection();
    total += testColdLedgerAndLegacyFallbackSkipCleanly();
    System.out.printf("PASS MailEscrowLiquidationOrphanGuardRegression checks=%d%n", total);
  }

  private static void installMailTables(LedgerFixture fx) throws Exception {
    fx.exec("ALTER TABLE game_character ADD COLUMN delete_at INTEGER");
    fx.exec("""
        CREATE TABLE IF NOT EXISTS track2_mail (
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL,
          sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0),
          item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0),
          is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0,
          deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone)
        )
        """);
    fx.exec("""
        CREATE TABLE IF NOT EXISTS p4_mail_delivery (
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          source_key TEXT NOT NULL,
          mail_id INTEGER NOT NULL UNIQUE REFERENCES track2_mail(id) ON DELETE CASCADE,
          PRIMARY KEY(owner,source_key)
        )
        """);
    fx.exec("CREATE TABLE IF NOT EXISTS p4_character_level (character_id INTEGER PRIMARY KEY, level INTEGER NOT NULL)");
    fx.exec("""
        CREATE TABLE IF NOT EXISTS p12_cash_exchange_order (
          order_id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,
          status TEXT NOT NULL, gold_amount INTEGER NOT NULL
        )
        """);
    fx.exec("CREATE TABLE IF NOT EXISTS economy_escrow_dye (item_uid INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL)");
    TradeModels.runImmediate(fx.db, conn -> {
      MailService.ensureSchema(conn);
      return null;
    });
  }

  private static void installLedgerSchema(LedgerFixture fx) throws Exception {
    TradeModels.runImmediate(fx.db, conn -> {
      LedgerSchema.install(conn);
      return null;
    });
  }

  private static int testUnbookedSystemMailSkipsOrphanJournal() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      installLedgerSchema(fx);
      var mailService = new MailService(fx.db);
      long mailId = mailService.deliver(1L, "sys:probe-a4:1", "系统奖励", "未入账系统邮件", 100, "", 0);
      fx.exec("""
          INSERT INTO mail_currency_meta(mail_id,sender_id,sender_name,dia,quartz,mail_kind)
          VALUES(?,0,'GM',50,0,'SYSTEM')
          """, mailId);
      fx.exec("""
          INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,
            durability,stack_count,enhance_level,option_choice,tab,origin_slot,state)
          VALUES(?,88001,88001,?,1,'COMMON',100.0,2,0,'',3,0,'HELD')
          """, mailId, LedgerFixture.MATERIAL);

      long journalBefore = fx.value("SELECT count(*) FROM economy_double_entry_journal");
      long orphanGoldBefore = accountNet(fx, "system:orphan_escrow", "GOLD", 0L);
      long orphanDiaBefore = accountNet(fx, "system:orphan_escrow", "DIA", 0L);
      long orphanItemBefore = accountNet(fx, "system:orphan_escrow", ITEM_ASSET, 88001L);

      int liquidated = TradeModels.runImmediate(
          fx.db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 1L));
      fx.check(liquidated == 1, "未入账系统邮件应被清算 1 封");
      fx.check(fx.value("SELECT deleted FROM track2_mail WHERE id=?", mailId) == 1L,
          "清算后未入账系统邮件应标记 deleted=1");
      fx.check(fx.value("SELECT count(*) FROM economy_double_entry_journal") == journalBefore,
          "未入账系统/GM/道具邮件清算不得新增任何复式分录");
      fx.check(fx.value("""
          SELECT count(*) FROM economy_double_entry_journal
          WHERE source_account GLOB 'escrow:mail:orphan:*' OR sink_account GLOB 'escrow:mail:orphan:*'
          """) == 0L, "不得写入任何 escrow:mail:orphan:* 分录");
      fx.check(accountNet(fx, "system:orphan_escrow", "GOLD", 0L) == orphanGoldBefore,
          "system:orphan_escrow 金币增量应为 0");
      fx.check(accountNet(fx, "system:orphan_escrow", "DIA", 0L) == orphanDiaBefore,
          "system:orphan_escrow 钻石增量应为 0");
      fx.check(accountNet(fx, "system:orphan_escrow", ITEM_ASSET, 88001L) == orphanItemBefore,
          "system:orphan_escrow 道具增量应为 0");
      fx.audit();
      return fx.checks();
    }
  }

  private static int testRealEscrowPositiveBalanceForfeitsExactUnsettled() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      fx.insert(2, 3, 0, 88002L, 1, 3);
      var mailService = new MailService(fx.db);
      var sent = mailService.sendMail(
          2L, "LedgerAlice", "玩家托管测试", "发件人随后删除", 400L, 75L, 0L,
          List.of(new MailService.AttachmentSpec(3, 0, 3)));
      long mailId = sent.mailId();
      String realEscrow = "escrow:mail:1:" + mailId;

      var beforeUnsettled = TradeModels.runImmediate(
          fx.db, conn -> OrdinaryMailJournal.unsettledEscrow(conn, 1L, mailId));
      fx.check(beforeUnsettled != null && beforeUnsettled.gold() == 400
          && beforeUnsettled.dia() == 75L && beforeUnsettled.items().size() == 1
          && beforeUnsettled.items().getFirst().itemUid() == 88002L
          && beforeUnsettled.items().getFirst().units() == 3,
          "清算前 unsettledEscrow 应准确汇总真实托管正余额");

      fx.exec("DELETE FROM game_character WHERE id=2");
      long orphanGoldBefore = accountNet(fx, "system:orphan_escrow", "GOLD", 0L);
      long orphanDiaBefore = accountNet(fx, "system:orphan_escrow", "DIA", 0L);
      long orphanItemBefore = accountNet(fx, "system:orphan_escrow", ITEM_ASSET, 88002L);

      int liquidated = TradeModels.runImmediate(
          fx.db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 1L));
      fx.check(liquidated == 1, "发件人已删的托管邮件应被清算 1 封");
      fx.check(accountNet(fx, realEscrow, "GOLD", 0L) == 0L, "真实托管账户 GOLD 净额归 0");
      fx.check(accountNet(fx, realEscrow, "DIA", 0L) == 0L, "真实托管账户 DIA 净额归 0");
      fx.check(accountNet(fx, realEscrow, ITEM_ASSET, 88002L) == 0L, "真实托管账户 ITEM 净额归 0");
      fx.check(accountNet(fx, "system:orphan_escrow", "GOLD", 0L) - orphanGoldBefore == 400L,
          "system:orphan_escrow 准确增加 +400 GOLD");
      fx.check(accountNet(fx, "system:orphan_escrow", "DIA", 0L) - orphanDiaBefore == 75L,
          "system:orphan_escrow 准确增加 +75 DIA");
      fx.check(accountNet(fx, "system:orphan_escrow", ITEM_ASSET, 88002L) - orphanItemBefore == 3L,
          "system:orphan_escrow 准确增加 +3 ITEM");
      fx.check(fx.value("""
          SELECT count(*) FROM economy_double_entry_journal
          WHERE source_account GLOB 'escrow:mail:orphan:*'
          """) == 0L, "真实托管清算不得写入 escrow:mail:orphan:*");
      var afterUnsettled = TradeModels.runImmediate(
          fx.db, conn -> OrdinaryMailJournal.unsettledEscrow(conn, 1L, mailId));
      fx.check(afterUnsettled == null, "结转完成后 unsettledEscrow 应返回 null");
      fx.audit();
      return fx.checks();
    }
  }

  private static int testPartialBookedAndUnsettledFallbackPath() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      var mailService = new MailService(fx.db);

      // 场景 A：混合部分入账邮件（仅 GOLD=300 入账托管，DIA=90 与道具未入账）
      long partialMailId = mailService.deliver(1L, "legacy:partial:1", "历史混合邮件", "仅金币入账", 300, "", 0);
      fx.exec("""
          INSERT INTO mail_currency_meta(mail_id,sender_id,sender_name,dia,quartz,mail_kind)
          VALUES(?,0,'GM',90,0,'PLAYER')
          """, partialMailId);
      fx.exec("""
          INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,
            durability,stack_count,enhance_level,option_choice,tab,origin_slot,state)
          VALUES(?,88003,88003,?,1,'COMMON',100.0,2,0,'',3,0,'HELD')
          """, partialMailId, LedgerFixture.MATERIAL);
      TradeModels.runImmediate(fx.db, conn -> {
        OrdinaryMailJournal.sent(conn, 2L, 1L, partialMailId, 300, 999_700L, 0L, 10_000L, List.of());
        return null;
      });

      // 场景 B：bookedEscrow 返回 null，但真实托管账户存在正余额（走 settleLiquidationJournal 的 unsettledEscrow 兜底）
      long fallbackMailId = mailService.deliver(1L, "legacy:fallback:1", "兜底未清托管", "元信息为空但账本有余", 0, "", 0);
      TradeModels.runImmediate(fx.db, conn -> {
        var ledger = new UnifiedGameLedgerRepository(conn, 0x59D4, "custom-escrow:1:" + fallbackMailId);
        ledger.transfer("character:2", "escrow:mail:1:" + fallbackMailId, "GOLD", 0L, 250L, 999_450L, 250L);
        return null;
      });

      int liquidated = TradeModels.runImmediate(
          fx.db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 1L));
      fx.check(liquidated == 2, "混合部分入账与未清兜底邮件共清算 2 封");
      fx.check(accountNet(fx, "escrow:mail:1:" + partialMailId, "GOLD", 0L) == 0L,
          "部分入账邮件真实托管 GOLD 净额归 0");
      fx.check(accountNet(fx, "escrow:mail:1:" + partialMailId, "DIA", 0L) == 0L,
          "部分入账邮件未入账 DIA 不得被借记为负");
      fx.check(accountNet(fx, "escrow:mail:1:" + partialMailId, ITEM_ASSET, 88003L) == 0L,
          "部分入账邮件未入账 ITEM 不得被借记为负");
      fx.check(accountNet(fx, "escrow:mail:1:" + fallbackMailId, "GOLD", 0L) == 0L,
          "bookedEscrow 为 null 时 unsettledEscrow 兜底应将真实托管 GOLD 归 0");
      fx.check(accountNet(fx, "system:orphan_escrow", "GOLD", 0L) == 550L,
          "system:orphan_escrow 仅累加真实未清正余额 300+250=550");
      fx.check(accountNet(fx, "system:orphan_escrow", "DIA", 0L) == 0L,
          "未入账 DIA 不得计入 system:orphan_escrow");
      fx.check(accountNet(fx, "system:orphan_escrow", ITEM_ASSET, 88003L) == 0L,
          "未入账 ITEM 不得计入 system:orphan_escrow");
      fx.audit();
      return fx.checks();
    }
  }

  private static int testIdempotentLiquidationAndReplayProtection() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      var mailService = new MailService(fx.db);
      long mailId = mailService.deliver(1L, "idem:mail:1", "幂等清算", "重复清算不重扣", 0, "", 0);
      TradeModels.runImmediate(fx.db, conn -> {
        var ledger = new UnifiedGameLedgerRepository(conn, 0x59D4, "idem-escrow:1:" + mailId);
        ledger.transfer("character:2", "escrow:mail:1:" + mailId, "GOLD", 0L, 180L, 999_820L, 180L);
        return null;
      });
      int first = TradeModels.runImmediate(
          fx.db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 1L));
      long journalAfterFirst = fx.value("SELECT count(*) FROM economy_double_entry_journal");
      long orphanAfterFirst = accountNet(fx, "system:orphan_escrow", "GOLD", 0L);

      int second = TradeModels.runImmediate(
          fx.db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 1L));
      fx.check(first == 1 && second == 0, "重复调用未领邮件清算第二次返回 0");
      fx.check(fx.value("SELECT count(*) FROM economy_double_entry_journal") == journalAfterFirst,
          "重复清算不得新增任何分录");
      fx.check(accountNet(fx, "system:orphan_escrow", "GOLD", 0L) == orphanAfterFirst,
          "重复清算不得重复累加 system:orphan_escrow");

      boolean duplicateRejected = false;
      try {
        TradeModels.runImmediate(fx.db, conn -> {
          var fake = new OrdinaryMailJournal.BookedEscrow("escrow:mail:1:" + mailId, 180, 0L, List.of());
          OrdinaryMailJournal.forfeited(conn, 1L, mailId, fake, "ordinary-mail:refund:1:" + mailId);
          return null;
        });
      } catch (BusinessRejectionException expected) {
        duplicateRejected = "Duplicate settlement".equals(expected.getMessage());
      }
      fx.check(duplicateRejected, "相同幂等键重放 OrdinaryMailJournal.forfeited 应被拒绝");
      fx.check(accountNet(fx, "system:orphan_escrow", "GOLD", 0L) == 180L,
          "重放被拒后 system:orphan_escrow 仍保持 180");
      fx.audit();
      return fx.checks();
    }
  }

  private static int testColdLedgerAndLegacyFallbackSkipCleanly() throws Exception {
    try (var fx = new LedgerFixture()) {
      installMailTables(fx);
      var mailService = new MailService(fx.db);
      long mailId = mailService.deliver(1L, "cold:sys:1", "冷库邮件", "无账本表清算", 120, "", 0);
      var unsettledCold = TradeModels.runImmediate(
          fx.db, conn -> OrdinaryMailJournal.unsettledEscrow(conn, 1L, mailId));
      fx.check(unsettledCold == null, "冷库无账本表时 unsettledEscrow 应返回 null 且不报 SQLITE_ERROR");

      String prev = System.getProperty("jfzr.ledger.legacyFallback");
      System.setProperty("jfzr.ledger.legacyFallback", "true");
      try {
        int liquidated = TradeModels.runImmediate(
            fx.db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 1L));
        fx.check(liquidated == 1, "legacyFallback=true 下冷库清算应正常完成");
        fx.check(fx.value(
            "SELECT count(*) FROM sqlite_schema WHERE type='table' AND name='economy_ledger_tx'") == 0L,
            "legacyFallback=true 下不应初始化账本表");
      } finally {
        if (prev == null) {
          System.clearProperty("jfzr.ledger.legacyFallback");
        } else {
          System.setProperty("jfzr.ledger.legacyFallback", prev);
        }
      }
      return fx.checks();
    }
  }

  private static long accountNet(LedgerFixture fx, String account, String asset, long itemUid)
      throws SQLException {
    return fx.value("""
        SELECT COALESCE(SUM(CASE WHEN sink_account=? AND side=1 THEN delta_amount
            WHEN source_account=? AND side=-1 THEN delta_amount ELSE 0 END), 0)
        FROM economy_double_entry_journal
        WHERE asset_type=? AND item_uid=?
        """, account, account, asset, itemUid);
  }
}
