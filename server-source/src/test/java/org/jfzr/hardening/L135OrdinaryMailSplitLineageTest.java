// 【模块职责】验证普通邮件部分拆分寄送补写 economy_uid_split 血缘与母堆叠借方余量，覆盖领件/退信/没收与端到端链路。
// 【上游入口与下游输出】驱动 OrdinaryMailJournal 与 MailService/MailEscrow 在隔离临时 SQLite 库上执行，输出 PASS 或断言失败。
// 【线程模型与不变量】单线程临时库并开启外键约束，测试结束清理临时目录；要求全部复式分录严格借贷平衡且血缘表不可变。
// 【安全修改指南】修改普通邮件拆分记账或余量传递后，运行本类与 L135OrdinaryMailIdempotencyTest 验证回归。
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.MailService.AttachmentSpec;
import org.jfzr.economy.MailService.Message;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.OrdinaryMailJournal;
import org.jfzr.economy.zenith.OrdinaryMailJournal.BookedEscrow;

public final class L135OrdinaryMailSplitLineageTest {
  private static final long SPLIT_UID_BASE = 0x5000000000000001L;

  private L135OrdinaryMailSplitLineageTest() {}

  public static void main(String[] args) throws Exception {
    runJournalUnitTests();
    runEndToEndMailServiceTests();
    System.out.println("PASS: L135OrdinaryMailSplitLineageTest");
  }

  private static void runJournalUnitTests() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l135-mail-split-journal-");
    Path dbPath = dir.resolve("journal.db");
    try (Connection conn = openLedgerDb(dbPath)) {
      testSinglePartialSplitLifecycle(conn);
      testTwoPartialSplitsInSingleMailTx(conn);
      testFullStackAndZeroOriginSkipSplitLineage(conn);
      testDuplicateChildUidAndNegativeRemainderRejected(conn);
      assertAllJournalPairsBalanced(conn);
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  private static void testSinglePartialSplitLifecycle(Connection conn) throws SQLException {
    long parentUid = 70001L;
    long childClaim = SPLIT_UID_BASE;
    var itemClaim = stackSpec(childClaim, parentUid, "Material_Crystal_01", 30, 0);
    var msgClaim = new Message(6001L, "部分拆分领件", "测试", 0L, 0, "Material_Crystal_01", 30, false, false);

    OrdinaryMailJournal.sent(
        conn, 101L, 202L, 6001L, 0, 0L, 0L, 0L, List.of(itemClaim), Map.of(childClaim, 70));
    long sendTx = queryTxId(conn, "ordinary-mail:send:202:6001");
    assertSplitRow(conn, childClaim, parentUid, sendTx, 30);
    check(queryDebitBalanceAfter(conn, sendTx, childClaim) == 70L, "领件路径借方 balance_after 应为 70");

    BookedEscrow booked = OrdinaryMailJournal.bookedEscrow(conn, 202L, msgClaim, 0L, List.of(itemClaim));
    check(booked != null && booked.items().size() == 1, "部分拆分寄送后 bookedEscrow 应有效");
    OrdinaryMailJournal.claimed(conn, 202L, msgClaim, booked, 0L, 0L);
    check(accountNet(conn, booked.account(), "ITEM:Material_Crystal_01") == 0L, "领件后托管净余额应为 0");

    long childReturn = SPLIT_UID_BASE + 1L;
    var itemReturn = stackSpec(childReturn, parentUid, "Material_Crystal_01", 10, 0);
    var msgReturn = new Message(6002L, "部分拆分退信", "测试", 0L, 0, "Material_Crystal_01", 10, false, false);
    OrdinaryMailJournal.sent(
        conn, 101L, 202L, 6002L, 0, 0L, 0L, 0L, List.of(itemReturn), Map.of(childReturn, 60));
    long returnTx = queryTxId(conn, "ordinary-mail:send:202:6002");
    assertSplitRow(conn, childReturn, parentUid, returnTx, 10);
    BookedEscrow bookedRet = OrdinaryMailJournal.bookedEscrow(conn, 202L, msgReturn, 0L, List.of(itemReturn));
    OrdinaryMailJournal.returned(conn, 202L, 6002L, 101L, 6003L, bookedRet);
    check(accountNet(conn, bookedRet.account(), "ITEM:Material_Crystal_01") == 0L, "退信后托管净余额应为 0");

    long childForfeit = SPLIT_UID_BASE + 2L;
    var itemForfeit = stackSpec(childForfeit, parentUid, "Material_Crystal_01", 15, 0);
    var msgForfeit = new Message(6004L, "部分拆分没收", "测试", 0L, 0, "Material_Crystal_01", 15, false, false);
    OrdinaryMailJournal.sent(
        conn, 101L, 202L, 6004L, 0, 0L, 0L, 0L, List.of(itemForfeit), Map.of(childForfeit, 45));
    long forfeitTx = queryTxId(conn, "ordinary-mail:send:202:6004");
    assertSplitRow(conn, childForfeit, parentUid, forfeitTx, 15);
    BookedEscrow bookedForf = OrdinaryMailJournal.bookedEscrow(conn, 202L, msgForfeit, 0L, List.of(itemForfeit));
    OrdinaryMailJournal.forfeited(conn, 202L, 6004L, bookedForf, "ordinary-mail:refund:202:6004");
    check(accountNet(conn, bookedForf.account(), "ITEM:Material_Crystal_01") == 0L, "没收后托管净余额应为 0");
  }

  private static void testTwoPartialSplitsInSingleMailTx(Connection conn) throws SQLException {
    long parentUid = 71001L;
    long child1 = SPLIT_UID_BASE + 10L;
    long child2 = SPLIT_UID_BASE + 11L;
    var first = stackSpec(child1, parentUid, "Material_Crystal_01", 20, 0);
    var second = stackSpec(child2, parentUid, "Material_Crystal_01", 15, 0);

    OrdinaryMailJournal.sent(
        conn, 101L, 202L, 6101L, 0, 0L, 0L, 0L,
        List.of(first, second), Map.of(child1, 80, child2, 65));

    long txId = queryTxId(conn, "ordinary-mail:send:202:6101");
    check(countSplitsByTx(conn, txId) == 2L, "同邮件两次部分拆分应在单 tx_id 下写入 2 行");
    assertSplitRow(conn, child1, parentUid, txId, 20);
    assertSplitRow(conn, child2, parentUid, txId, 15);
    check(queryDebitBalanceAfter(conn, txId, child1) == 80L, "第一笔拆分借方 balance_after 应为 80");
    check(queryDebitBalanceAfter(conn, txId, child2) == 65L, "第二笔拆分借方 balance_after 应为 65");
  }

  private static void testFullStackAndZeroOriginSkipSplitLineage(Connection conn) throws SQLException {
    long beforeSplits = countAllSplits(conn);
    var whole = stackSpec(72001L, 72001L, "Material_Crystal_01", 50, 1);
    var synthetic = stackSpec(72002L, 0L, "Material_Crystal_01", 10, 2);

    OrdinaryMailJournal.sent(conn, 101L, 202L, 6201L, 0, 0L, 0L, 0L, List.of(whole, synthetic));

    check(countAllSplits(conn) == beforeSplits, "整堆寄送与 originUid=0 不应写入 economy_uid_split");
    long txId = queryTxId(conn, "ordinary-mail:send:202:6201");
    check(queryDebitBalanceAfter(conn, txId, 72001L) == 0L, "整堆寄送借方 balance_after 应保持 0");
    check(queryDebitBalanceAfter(conn, txId, 72002L) == 0L, "未传余量映射借方 balance_after 应保持 0");
  }

  private static void testDuplicateChildUidAndNegativeRemainderRejected(Connection conn)
      throws SQLException {
    long dupChild = SPLIT_UID_BASE;
    var dupSpec = stackSpec(dupChild, 70001L, "Material_Crystal_01", 5, 0);
    expectSqlException(
        () -> OrdinaryMailJournal.sent(
            conn, 101L, 202L, 6301L, 0, 0L, 0L, 0L, List.of(dupSpec), Map.of(dupChild, 10)),
        "重复 child_uid 写入必须被 economy_uid_split 不可变触发器拒绝");

    long negChild = SPLIT_UID_BASE + 99L;
    var negSpec = stackSpec(negChild, 73001L, "Material_Crystal_01", 5, 0);
    expectSqlException(
        () -> OrdinaryMailJournal.sent(
            conn, 101L, 202L, 6302L, 0, 0L, 0L, 0L, List.of(negSpec), Map.of(negChild, -1)),
        "负余量必须被拒绝并抛出 SQLException");
  }

  private static void runEndToEndMailServiceTests() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l135-mail-split-e2e-");
    Path dbPath = dir.resolve("e2e.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      initEndToEndSchema(db);
      var mailService = new MailService(db);
      long parentUid = 88001L;
      seedMaterial(db, 1L, 0, parentUid, 100);

      // 场景 A：从 100 个堆叠中部分寄出 30 个并领件
      var send1 = mailService.sendMail(
          1L, "Bob", "部分拆分1", "寄出30个", 0L, 0L, 0L, List.of(new AttachmentSpec(3, 0, 30)));
      long child1 = queryAttachmentUid(db, send1.mailId(), 0);
      check(child1 >= SPLIT_UID_BASE && child1 != parentUid, "部分拆分附件应分配新子 UID");
      try (Connection conn = db.open()) {
        long tx1 = queryTxId(conn, "ordinary-mail:send:2:" + send1.mailId());
        assertSplitRow(conn, child1, parentUid, tx1, 30);
        check(queryDebitBalanceAfter(conn, tx1, child1) == 70L, "端到端首次拆分借方余量应为 70");
        check(queryStackCount(conn, 1L, 3, 0) == 70L, "寄件人背包余量应为 70");
      }
      mailService.claimDetailed(2L, send1.mailId());
      try (Connection conn = db.open()) {
        check(accountNet(conn, "escrow:mail:2:" + send1.mailId(), "ITEM:Material_Crystal_01") == 0L,
            "端到端领件后托管账户净余额应为 0");
        check(queryStackCount(conn, 2L, 3, 0) == 30L, "收件人应收到 30 个材料");
      }

      // 场景 B：同封邮件从同一槽位连续两次部分拆分（20 + 15），剩余 35
      var send2 = mailService.sendMail(
          1L, "Bob", "同槽双拆分", "连续寄出20与15", 0L, 0L, 0L,
          List.of(new AttachmentSpec(3, 0, 20), new AttachmentSpec(3, 0, 15)));
      long child2a = queryAttachmentUid(db, send2.mailId(), 0);
      long child2b = queryAttachmentUid(db, send2.mailId(), 1);
      check(child2a != child2b && child2a >= SPLIT_UID_BASE && child2b >= SPLIT_UID_BASE,
          "同槽双拆分应分配两个不同子 UID");
      try (Connection conn = db.open()) {
        long tx2 = queryTxId(conn, "ordinary-mail:send:2:" + send2.mailId());
        check(countSplitsByTx(conn, tx2) == 2L, "端到端同槽双拆分应在单 tx_id 下写 2 行");
        assertSplitRow(conn, child2a, parentUid, tx2, 20);
        assertSplitRow(conn, child2b, parentUid, tx2, 15);
        check(queryDebitBalanceAfter(conn, tx2, child2a) == 50L, "同槽第一次拆分借方余量应为 50");
        check(queryDebitBalanceAfter(conn, tx2, child2b) == 35L, "同槽第二次拆分借方余量应为 35");
        check(queryStackCount(conn, 1L, 3, 0) == 35L, "寄件人背包余量应递减为 35");
      }

      // 场景 C：将剩余 35 个整堆寄出，不应新增 economy_uid_split 行
      var send3 = mailService.sendMail(
          1L, "Bob", "整堆寄出", "寄出剩余35个", 0L, 0L, 0L, List.of(new AttachmentSpec(3, 0, 35)));
      try (Connection conn = db.open()) {
        long tx3 = queryTxId(conn, "ordinary-mail:send:2:" + send3.mailId());
        check(countSplitsByTx(conn, tx3) == 0L, "整堆寄出不应写入 economy_uid_split");
        check(countAllSplits(conn) == 3L, "全流程 economy_uid_split 总行数应精确为 3");
        check(queryDebitBalanceAfter(conn, tx3, parentUid) == 0L, "整堆寄出借方余量应为 0");
        assertAllJournalPairsBalanced(conn);
      }
    } finally {
      deleteTempDb(dir, dbPath);
    }
  }

  private static void initEndToEndSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 999, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 0)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES (20,'Material_Crystal_01','NONE','MATERIAL_TAB','030101',10,'RARE',999)");
      MailService.ensureSchema(conn);
    }
  }

  private static void seedMaterial(Database db, long ownerId, int slot, long uid, int stack)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
                + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab)"
                + " VALUES(?,?,?,?,0,'Material_Crystal_01',20,'RARE',0.0,?,0,3)")) {
      ps.setLong(1, ownerId);
      ps.setInt(2, 300 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, uid);
      ps.setInt(5, stack);
      ps.executeUpdate();
    }
  }

  private static EscrowedItemSpec stackSpec(
      long itemUid, long originUid, String itemId, int count, int slot) {
    return new EscrowedItemSpec(itemUid, originUid, itemId, 20L, "RARE", 0.0, count, 0, "", 3, slot);
  }

  private static Connection openLedgerDb(Path dbPath) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
    try (var st = conn.createStatement()) {
      st.execute("PRAGMA foreign_keys = ON");
    }
    return conn;
  }

  private static void deleteTempDb(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  private static long queryTxId(Connection conn, String requestKey) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT tx_id FROM economy_ledger_tx WHERE request_key=?")) {
      ps.setString(1, requestKey);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "未找到对应 request_key 的账本事务: " + requestKey);
        return rs.getLong(1);
      }
    }
  }

  private static void assertSplitRow(
      Connection conn, long childUid, long parentUid, long txId, int units) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT parent_uid, tx_id, units FROM economy_uid_split WHERE child_uid=?")) {
      ps.setLong(1, childUid);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "缺少 economy_uid_split 血缘记录: child_uid=" + childUid);
        check(rs.getLong(1) == parentUid, "parent_uid 不匹配");
        check(rs.getLong(2) == txId, "tx_id 不匹配");
        check(rs.getInt(3) == units, "units 不匹配");
      }
    }
  }

  private static long queryDebitBalanceAfter(Connection conn, long txId, long itemUid)
      throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT balance_after FROM economy_double_entry_journal "
            + "WHERE tx_id=? AND item_uid=? AND side=-1")) {
      ps.setLong(1, txId);
      ps.setLong(2, itemUid);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "缺少借方分录: tx_id=" + txId + ", item_uid=" + itemUid);
        return rs.getLong(1);
      }
    }
  }

  private static long countSplitsByTx(Connection conn, long txId) throws SQLException {
    try (var ps = conn.prepareStatement("SELECT count(*) FROM economy_uid_split WHERE tx_id=?")) {
      ps.setLong(1, txId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long countAllSplits(Connection conn) throws SQLException {
    try (var st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT count(*) FROM economy_uid_split")) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static long queryAttachmentUid(Database db, long mailId, int offset) throws Exception {
    try (Connection conn = db.open();
        var ps = conn.prepareStatement(
            "SELECT item_uid FROM mail_attachments WHERE mail_id=? ORDER BY rowid LIMIT 1 OFFSET ?")) {
      ps.setLong(1, mailId);
      ps.setInt(2, offset);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "缺少邮件附件记录: mailId=" + mailId + ", offset=" + offset);
        return rs.getLong(1);
      }
    }
  }

  private static long queryStackCount(Connection conn, long owner, int tab, int slot)
      throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT stack_count FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0")) {
      ps.setLong(1, owner);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long accountNet(Connection conn, String account, String asset) throws SQLException {
    String sql = """
        SELECT coalesce(sum(
          CASE WHEN sink_account=? AND side=1 THEN delta_amount
               WHEN source_account=? AND side=-1 THEN delta_amount
               ELSE 0 END), 0)
          FROM economy_double_entry_journal
         WHERE asset_type=?
        """;
    try (var ps = conn.prepareStatement(sql)) {
      ps.setString(1, account);
      ps.setString(2, account);
      ps.setString(3, asset);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void assertAllJournalPairsBalanced(Connection conn) throws SQLException {
    String sql = """
        SELECT COUNT(*) FROM (
          SELECT tx_id, pair_no
            FROM economy_double_entry_journal
           GROUP BY tx_id, pair_no
          HAVING count(*) <> 2 OR sum(delta_amount) <> 0
        )
        """;
    try (var st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      check(rs.next() && rs.getLong(1) == 0L, "所有复式分录必须严格成对且借贷平衡");
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws SQLException;
  }

  private static void expectSqlException(SqlAction action, String message) {
    try {
      action.run();
    } catch (SQLException expected) {
      return;
    }
    throw new AssertionError("期望抛出 SQLException 但未抛出: " + message);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
  }
}
