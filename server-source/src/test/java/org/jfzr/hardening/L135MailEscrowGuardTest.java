// 【模块职责】验证 EscrowGuard 未领资产邮件托管检出、返回列表不可变契约与软删拒绝及金币守恒。
// 【上游入口与下游输出】直接驱动 EscrowGuard、MailService、TradeTransactionService 与 CharacterDao，在隔离 SQLite 中校验软删拒绝与账本平衡。
// 【线程模型与不变量】单测独占临时 SQLite 库并在结束时清理；未领资产邮件必须阻断软删且跨角色资产总和严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 EscrowGuard 列表收集逻辑或未领邮件查询后，编译并运行本测试确认退出码为 0。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.economy.EscrowGuard;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.util.SlotKey;

public final class L135MailEscrowGuardTest {
  private static final long SENDER_ID = 401L;
  private static final long GOLD_RECIPIENT_ID = 402L;
  private static final long ITEM_RECIPIENT_ID = 403L;
  private static final long COMBO_RECIPIENT_ID = 404L;
  private static final long DIA_RECIPIENT_ID = 405L;
  private static final int MATERIAL_TAB = 3;

  private L135MailEscrowGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l135-mail-escrow-guard-");
    Path dbPath = work.resolve("l135-mail-escrow-guard.db");
    try (Database db = openIsolatedDb(dbPath)) {
      verifyBoundaryContracts(db);
      verifyUnclaimedGoldMailBlocksSoftDeleteAndConservesGold(db);
      verifyUnclaimedDiaMailBlocksSoftDelete(db);
      verifyUnclaimedAttachmentMailBlocksSoftDelete(db);
      verifyCombinedTradeAndMailEscrowImmutable(db);
      System.out.println("PASS: L135MailEscrowGuardTest");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(work);
    }
  }

  private static void verifyBoundaryContracts(Database db) throws Exception {
    assertThrows(NullPointerException.class,
        () -> EscrowGuard.listActiveEscrowSources(null, SENDER_ID),
        "conn == null 必须抛出 NullPointerException");
    try (Connection conn = db.open()) {
      assertThrows(IllegalArgumentException.class,
          () -> EscrowGuard.listActiveEscrowSources(conn, 0L),
          "characterId <= 0 必须抛出 IllegalArgumentException");
      assertThrows(IllegalArgumentException.class,
          () -> EscrowGuard.listActiveNonMailEscrowSources(conn, -5L),
          "listActiveNonMailEscrowSources 对负数 characterId 必须抛出 IllegalArgumentException");
    }
  }

  private static void verifyUnclaimedGoldMailBlocksSoftDeleteAndConservesGold(Database db)
      throws Exception {
    var mailSvc = new MailService(db);
    var charDao = new CharacterDao(db);

    mailSvc.sendMail(SENDER_ID, "MailGoldRecv", "纯文本", "无资产邮件", 0L, 0L, 0L, List.of());
    assertEscrowSources(db, GOLD_RECIPIENT_ID, List.of(), "纯文本零资产邮件不应触发托管拦截");

    var sent = mailSvc.sendMail(
        SENDER_ID, "MailGoldRecv", "金币邮件", "500 金币", 500L, 0L, 0L, List.of());
    String escrowAcct = "escrow:mail:" + GOLD_RECIPIENT_ID + ":" + sent.mailId();
    assertGoldConservation(db, SENDER_ID, GOLD_RECIPIENT_ID, escrowAcct, 9500L, 0L, 500L);
    assertEscrowSources(db, GOLD_RECIPIENT_ID, List.of("track2_mail"), "未领金币邮件应检出 track2_mail");

    require(!charDao.markDeleted("l135_mail_gold", "MailGoldRecv"), "未领金币邮件时 markDeleted 应返回 false");
    require(!charDao.markDeletedById(GOLD_RECIPIENT_ID), "未领金币邮件时 markDeletedById 应返回 false");
    require(readDeleteAt(db, GOLD_RECIPIENT_ID) == null, "拒绝软删后 delete_at 必须保持 NULL");
    assertGoldConservation(db, SENDER_ID, GOLD_RECIPIENT_ID, escrowAcct, 9500L, 0L, 500L);

    mailSvc.claimDetailed(GOLD_RECIPIENT_ID, sent.mailId());
    assertGoldConservation(db, SENDER_ID, GOLD_RECIPIENT_ID, escrowAcct, 9500L, 500L, 0L);
    assertDoubleEntryBalanced(db);
    assertEscrowSources(db, GOLD_RECIPIENT_ID, List.of(), "领件清空后托管来源应为空");
    require(charDao.markDeletedById(GOLD_RECIPIENT_ID), "领件清空后 markDeletedById 应返回 true");
  }

  private static void verifyUnclaimedDiaMailBlocksSoftDelete(Database db) throws Exception {
    var mailSvc = new MailService(db);
    var charDao = new CharacterDao(db);

    var sent = mailSvc.sendMail(
        SENDER_ID, "MailDiaRecv", "钻石邮件", "仅含钻石", 0L, 50L, 0L, List.of());
    assertEscrowSources(db, DIA_RECIPIENT_ID, List.of("track2_mail"), "未领钻石邮件应检出 track2_mail");
    require(!charDao.markDeleted("l135_mail_dia", "MailDiaRecv"), "未领钻石邮件时 markDeleted 应返回 false");
    require(!charDao.markDeletedById(DIA_RECIPIENT_ID), "未领钻石邮件时 markDeletedById 应返回 false");

    mailSvc.claimDetailed(DIA_RECIPIENT_ID, sent.mailId());
    assertEscrowSources(db, DIA_RECIPIENT_ID, List.of(), "领完钻石邮件后托管来源应为空");
    require(charDao.markDeletedById(DIA_RECIPIENT_ID), "领完钻石邮件后 markDeletedById 应返回 true");
  }

  private static void verifyUnclaimedAttachmentMailBlocksSoftDelete(Database db) throws Exception {
    var mailSvc = new MailService(db);
    var charDao = new CharacterDao(db);

    var sent = mailSvc.sendMail(
        SENDER_ID, "MailItemRecv", "物品邮件", "附件", 0L, 0L, 0L,
        List.of(new MailService.AttachmentSpec(MATERIAL_TAB, 1, 2)));
    assertEscrowSources(db, ITEM_RECIPIENT_ID, List.of("track2_mail"), "未领物品附件邮件应检出 track2_mail");
    require(!charDao.markDeleted("l135_mail_item", "MailItemRecv"), "未领物品邮件时 markDeleted 应返回 false");
    require(!charDao.markDeletedById(ITEM_RECIPIENT_ID), "未领物品邮件时 markDeletedById 应返回 false");

    mailSvc.claimDetailed(ITEM_RECIPIENT_ID, sent.mailId());
    assertEscrowSources(db, ITEM_RECIPIENT_ID, List.of(), "领完物品附件后托管来源应为空");
    require(charDao.markDeletedById(ITEM_RECIPIENT_ID), "领完物品附件后 markDeletedById 应返回 true");
  }

  private static void verifyCombinedTradeAndMailEscrowImmutable(Database db) throws Exception {
    var tradeSvc = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    var mailSvc = new MailService(db);
    var charDao = new CharacterDao(db);

    var trade = tradeSvc.beginOpenTrade(COMBO_RECIPIENT_ID, SENDER_ID, "MailSender");
    var sent = mailSvc.sendMail(
        SENDER_ID, "MailComboRecv", "组合托管", "交易+邮件", 100L, 0L, 0L, List.of());

    try (Connection conn = db.open()) {
      List<String> nonMail = EscrowGuard.listActiveNonMailEscrowSources(conn, COMBO_RECIPIENT_ID);
      require(nonMail.equals(List.of("trade_sessions")), "非邮件托管列表应仅含 trade_sessions: " + nonMail);
      assertUnmodifiable(nonMail, "listActiveNonMailEscrowSources 返回列表必须不可变");
    }
    assertEscrowSources(
        db, COMBO_RECIPIENT_ID, List.of("trade_sessions", "track2_mail"),
        "同时存在交易与未领邮件时应按序追加 track2_mail");
    require(!charDao.markDeleted("l135_mail_combo", "MailComboRecv"), "组合托管时 markDeleted 应返回 false");
    require(!charDao.markDeletedById(COMBO_RECIPIENT_ID), "组合托管时 markDeletedById 应返回 false");

    tradeSvc.cancelTrade(COMBO_RECIPIENT_ID, trade.tradeId());
    mailSvc.claimDetailed(COMBO_RECIPIENT_ID, sent.mailId());
    assertEscrowSources(db, COMBO_RECIPIENT_ID, List.of(), "取消交易并领件后托管来源应为空");
    require(charDao.markDeletedById(COMBO_RECIPIENT_ID), "清空组合托管后 markDeletedById 应返回 true");
  }

  private static void assertEscrowSources(
      Database db, long characterId, List<String> expected, String label) throws Exception {
    try (Connection conn = db.open()) {
      List<String> actual = EscrowGuard.listActiveEscrowSources(conn, characterId);
      boolean active = EscrowGuard.hasActiveEscrow(conn, characterId);
      require(active == !expected.isEmpty(), label + ": hasActiveEscrow=" + active);
      require(actual.equals(expected), label + ": expected=" + expected + " actual=" + actual);
      assertUnmodifiable(actual, label + ": 返回列表必须不可变");
    }
  }

  private static void assertUnmodifiable(List<String> list, String label) {
    assertThrows(UnsupportedOperationException.class, () -> list.add("unexpected"), label);
  }

  private static void assertGoldConservation(
      Database db, long senderId, long recipientId, String escrowAccount,
      long expectedSender, long expectedRecipient, long expectedEscrow) throws Exception {
    long senderGold = readGold(db, senderId);
    long recipientGold = readGold(db, recipientId);
    long escrowGold = readEscrowNetBalance(db, escrowAccount);
    require(senderGold == expectedSender, "发件人金币不匹配: " + senderGold + " != " + expectedSender);
    require(recipientGold == expectedRecipient, "收件人金币不匹配: " + recipientGold + " != " + expectedRecipient);
    require(escrowGold == expectedEscrow, "邮件托管净额不匹配: " + escrowGold + " != " + expectedEscrow);
    require(senderGold + recipientGold + escrowGold == 10000L, "跨角色金币总和必须守恒为 10000");
  }

  private static void assertDoubleEntryBalanced(Database db) throws Exception {
    String sql = """
        SELECT count(*) FROM (
          SELECT tx_id, pair_no FROM economy_double_entry_journal
          GROUP BY tx_id, pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0
        )
        """;
    try (var conn = db.open(); var ps = conn.prepareStatement(sql); var rs = ps.executeQuery()) {
      require(rs.next() && rs.getLong(1) == 0L, "复式账本借贷净额必须严格平衡");
    }
  }

  private static Database openIsolatedDb(Path dbPath) throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    var db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    seedTablesAndFixtures(db);
    return db;
  }

  private static void seedTablesAndFixtures(Database db) throws Exception {
    createInventorySchema(db);
    seedAccountsAndCharacters(db);
  }

  private static void createInventorySchema(Database db) throws Exception {
    exec(db, """
        CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LOW',
            durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,
            equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            option_choice TEXT,
            expire_time TEXT,
            tab INTEGER NOT NULL DEFAULT 0
        )
        """);
    exec(db, """
        CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,
            Id TEXT,
            BindType TEXT DEFAULT 'NONE',
            InventoryTab TEXT DEFAULT 'MATERIAL_TAB',
            MaxStackCount INTEGER DEFAULT 999
        )
        """);
    exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MaxStackCount) "
        + "VALUES(99,'Event_Bind_EnhanceStone','NONE','MATERIAL_TAB',999)");
  }

  private static void seedAccountsAndCharacters(Database db) throws Exception {
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(40,'l135_mail_sender','')");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(41,'l135_mail_gold','')");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(42,'l135_mail_item','')");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(43,'l135_mail_combo','')");
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES(44,'l135_mail_dia','')");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia,delete_at) "
        + "VALUES(" + SENDER_ID + ",40,0,'MailSender',1,60,10000,500,NULL)");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia,delete_at) "
        + "VALUES(" + GOLD_RECIPIENT_ID + ",41,0,'MailGoldRecv',1,60,0,0,NULL)");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia,delete_at) "
        + "VALUES(" + ITEM_RECIPIENT_ID + ",42,0,'MailItemRecv',1,60,0,0,NULL)");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia,delete_at) "
        + "VALUES(" + COMBO_RECIPIENT_ID + ",43,0,'MailComboRecv',1,60,10000,0,NULL)");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,dia,delete_at) "
        + "VALUES(" + DIA_RECIPIENT_ID + ",44,0,'MailDiaRecv',1,60,0,0,NULL)");
    exec(db,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_row_id,item_id,tab,stack_count,equipped,enhance_level,"
            + "grade,durability,option_choice) VALUES("
            + SENDER_ID + "," + SlotKey.of(1) + ",1,400001,0,99,'Event_Bind_EnhanceStone',"
            + MATERIAL_TAB + ",5,0,0,'RARE',100,'')");
  }

  private static long readGold(Database db, long characterId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "角色不存在: " + characterId);
        return rs.getLong(1);
      }
    }
  }

  private static String readDeleteAt(Database db, long characterId) throws Exception {
    try (var conn = db.open();
        var ps = conn.prepareStatement("SELECT delete_at FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static long readEscrowNetBalance(Database db, String account) throws Exception {
    String sql = """
        SELECT coalesce(sum(
          CASE
            WHEN sink_account=? AND side=1 THEN delta_amount
            WHEN source_account=? AND side=-1 THEN delta_amount
            ELSE 0
          END
        ), 0) FROM economy_double_entry_journal
        WHERE sink_account=? OR source_account=?
        """;
    try (var conn = db.open(); var ps = conn.prepareStatement(sql)) {
      ps.setString(1, account);
      ps.setString(2, account);
      ps.setString(3, account);
      ps.setString(4, account);
      try (var rs = ps.executeQuery()) {
        require(rs.next(), "查询邮件托管净额应返回一行");
        return rs.getLong(1);
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void assertThrows(
      Class<? extends Throwable> expectedType, ThrowingAction action, String label) {
    try {
      action.run();
    } catch (Throwable actual) {
      if (expectedType.isInstance(actual)) {
        return;
      }
      throw new AssertionError(label + " 抛出了非预期异常: " + actual, actual);
    }
    throw new AssertionError(label + " 未抛出预期异常: " + expectedType.getSimpleName());
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
