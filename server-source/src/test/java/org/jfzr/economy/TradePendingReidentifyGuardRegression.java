// 【模块职责】定向回归验证待确认重鉴定装备在托管提取与原子过户入口的 fail-closed 拦截与无表兼容。
// 【上游入口与下游输出】在隔离临时 SQLite 库中调用 TradeTransactionService、TradeModels 与 TradeJournal，核对库存、托管、快照及待确认表状态。
// 【线程模型与不变量】覆盖入托拦截零副作用、结清后放行、最小化无表兼容与 TradeJournal.move 拦截，不接触真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后编译并运行本类，确认四组用例全部 PASS。

package org.jfzr.economy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.TradeJournal;
import org.jfzr.feature.P12SocialService.TradeEscrowState;

public final class TradePendingReidentifyGuardRegression {
  private static int checks;

  private TradePendingReidentifyGuardRegression() {}

  public static void main(String[] args) throws Exception {
    verifyEscrowBlocksPendingReidentifyAndAllowsAfterClear();
    verifyMinimalDbWithoutPendingTableSucceeds();
    verifyTradeJournalMoveBlocksPendingReidentify();
    System.out.println("PASS TradePendingReidentifyGuardRegression checks=" + checks);
  }

  private static void verifyEscrowBlocksPendingReidentifyAndAllowsAfterClear() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-pending-reidentify-escrow-");
    try (Database db = new Database(dir.resolve("escrow.db").toString(), SoloBalance.VANILLA)) {
      initTradeSchema(db, true);
      long origUid = 91001L;
      long origRow = insertGear(db, 1L, 0, origUid);
      long cleanUid = 91002L;
      insertGear(db, 1L, 1, cleanUid);
      insertPendingReidentify(db, 1L, origRow);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var sess = trade.beginOpenTrade(1L, 2L, "Bob");

      // 用例 A：存在 pending_reidentify_options 时 putItem 与 extractItemForEscrow 均拒绝且零副作用
      boolean rejected = false;
      try {
        trade.putItem(1L, sess.tradeId(), 0, 0, 1, origUid);
      } catch (IllegalArgumentException ex) {
        rejected = ex.getMessage() != null && ex.getMessage().contains("pending reidentify");
      }
      check(rejected, "case A: putItem rejected pending reidentify item");
      boolean directRejected = false;
      try (Connection conn = db.open()) {
        TradeModels.extractItemForEscrow(conn, 1L, 0, 0, 1, origUid);
      } catch (IllegalArgumentException ex) {
        directRejected = ex.getMessage() != null && ex.getMessage().contains("pending reidentify");
      }
      check(directRejected, "case A: extractItemForEscrow rejected pending reidentify item");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE id=" + origRow
          + " AND character_id=1") == 1L, "case A: original inventory row preserved");
      check(scalar(db, "SELECT count(*) FROM trade_escrow_items") == 0L,
          "case A: no trade_escrow_items row inserted");
      check(scalar(db, "SELECT count(*) FROM pending_reidentify_options WHERE character_id=1"
          + " AND instance_id=" + origRow) == 1L, "case A: pending_reidentify_options intact");
      try (Connection conn = db.open()) {
        check(!EscrowMetadataSnapshot.hasSnapshot(conn, origUid),
            "case A: zero escrow metadata snapshot written");
      }

      // 无待确认记录的同角色其他装备不受影响
      trade.putItem(1L, sess.tradeId(), 0, 1, 1, cleanUid);
      check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='"
          + sess.tradeId() + "' AND item_uid=" + cleanUid + " AND state='HELD'") == 1L,
          "case A: unrelated clean item still allowed into escrow");
      trade.cancelTrade(1L, sess.tradeId());
      var sessClear = trade.beginOpenTrade(1L, 2L, "Bob");

      // 用例 B：清除待确认记录（模拟 confirmPendingReidentify 结清）后可正常入托、取消与成交
      exec(db, "DELETE FROM pending_reidentify_options WHERE character_id=1 AND instance_id=" + origRow);
      trade.putItem(1L, sessClear.tradeId(), 0, 0, 1, origUid);
      check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='"
          + sessClear.tradeId() + "' AND state='HELD'") == 1L, "case B: putItem succeeded after clear");
      trade.cancelTrade(1L, sessClear.tradeId());
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1") == 2L,
          "case B: cancelTrade restored item to seller");
      check(scalar(db, "SELECT count(*) FROM pending_reidentify_options") == 0L,
          "case B: zero orphan pending_reidentify_options after cancel");

      var sess2 = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, sess2.tradeId(), 0, 0, 1, origUid);
      var confirmed = trade.firstConfirm(1L, sess2.tradeId(), trade.getSession(sess2.tradeId()).version());
      trade.secondConfirmAndSettle(2L, sess2.tradeId(), confirmed.version());
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2") == 1L,
          "case B: settled item transferred to partner");
      check(scalar(db, "SELECT count(*) FROM pending_reidentify_options") == 0L,
          "case B: zero orphan pending_reidentify_options after settle");
    }
  }

  private static void verifyMinimalDbWithoutPendingTableSucceeds() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-pending-reidentify-minimal-");
    try (Database db = new Database(dir.resolve("minimal.db").toString(), SoloBalance.VANILLA)) {
      initTradeSchema(db, false);
      long origUid = 92001L;
      insertGear(db, 1L, 0, origUid);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var sess = trade.beginOpenTrade(1L, 2L, "Bob");
      trade.putItem(1L, sess.tradeId(), 0, 0, 1, origUid);
      var confirmed = trade.firstConfirm(1L, sess.tradeId(), trade.getSession(sess.tradeId()).version());
      trade.secondConfirmAndSettle(2L, sess.tradeId(), confirmed.version());
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2") == 1L,
          "case C: minimal DB without pending_reidentify_options settled cleanly");
      check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1") == 0L,
          "case C: minimal DB seller inventory deducted");

      // 用例 C（续）：最小化无 pending_reidentify_options 表时，TradeJournal.move 同样正常放行
      initJournalSchema(db);
      long jUid = 92002L;
      long jRow = insertGear(db, 2L, 1, jUid);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        seedLockedTrade(conn, "trade-minimal-journal", 1L, 2L, jUid);
        var before = new TradeEscrowState(
            "trade-minimal-journal", 1, 2, "Bob", 0L, 0L, 0L, 0L, Set.of(jUid), Set.of(), "LOCKED");
        var after = new TradeEscrowState(
            "trade-minimal-journal", 1, 2, "Bob", 0L, 0L, 0L, 0L, Set.of(), Set.of(jUid), "COMMITTED");
        var journal = new TradeJournal(conn, before, after, Map.of(jUid, 1));
        journal.move(conn, 1L, 2L, jRow, jUid);
        st.execute("COMMIT");
      }
      check(scalar(db, "SELECT count(*) FROM economy_ledger_tx WHERE request_key='trade:trade-minimal-journal'") == 1L,
          "case C: minimal DB TradeJournal.move succeeded without pending table");
    }
  }

  private static void verifyTradeJournalMoveBlocksPendingReidentify() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-pending-reidentify-journal-");
    try (Database db = new Database(dir.resolve("journal.db").toString(), SoloBalance.VANILLA)) {
      initTradeSchema(db, true);
      initJournalSchema(db);
      long uid = 93001L;
      long rowId = insertGear(db, 2L, 0, uid);
      insertPendingReidentify(db, 1L, rowId);

      // 用例 D：存在卖方 pending_reidentify_options 时 TradeJournal.move 必须抛 BusinessRejectionException
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        seedLockedTrade(conn, "trade-pending-guard", 1L, 2L, uid);
        var before = new TradeEscrowState(
            "trade-pending-guard", 1, 2, "Bob", 0L, 0L, 0L, 0L, Set.of(uid), Set.of(), "LOCKED");
        var after = new TradeEscrowState(
            "trade-pending-guard", 1, 2, "Bob", 0L, 0L, 0L, 0L, Set.of(), Set.of(uid), "COMMITTED");
        var journal = new TradeJournal(conn, before, after, Map.of(uid, 1));
        boolean rejected = false;
        try {
          journal.move(conn, 1L, 2L, rowId, uid);
        } catch (BusinessRejectionException ex) {
          rejected = ex.getMessage() != null && ex.getMessage().contains("pending reidentify");
        }
        check(rejected, "case D: TradeJournal.move rejected pending reidentify item");
        st.execute("ROLLBACK");
      }

      // 清除待确认记录后，TradeJournal.move 应正常完成过户
      exec(db, "DELETE FROM pending_reidentify_options WHERE character_id=1 AND instance_id=" + rowId);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("BEGIN IMMEDIATE");
        seedLockedTrade(conn, "trade-pending-clear", 1L, 2L, uid);
        var before = new TradeEscrowState(
            "trade-pending-clear", 1, 2, "Bob", 0L, 0L, 0L, 0L, Set.of(uid), Set.of(), "LOCKED");
        var after = new TradeEscrowState(
            "trade-pending-clear", 1, 2, "Bob", 0L, 0L, 0L, 0L, Set.of(), Set.of(uid), "COMMITTED");
        var journal = new TradeJournal(conn, before, after, Map.of(uid, 1));
        journal.move(conn, 1L, 2L, rowId, uid);
        st.execute("COMMIT");
      }
      check(scalar(db, "SELECT count(*) FROM economy_ledger_tx WHERE request_key='trade:trade-pending-clear'") == 1L,
          "case D: TradeJournal.move succeeded after pending cleared");
    }
  }

  private static void initTradeSchema(Database db, boolean createPendingTable) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
          + "dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),"
          + "(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
          + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
          + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
          + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
          + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
          + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
          + "Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
          + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) "
          + "VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,"
          + "Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',"
          + "60,'RARE',1)");
      if (createPendingTable) {
        st.execute("CREATE TABLE pending_reidentify_options("
            + "character_id INTEGER NOT NULL, instance_id INTEGER NOT NULL, "
            + "candidate_options_json TEXT NOT NULL, baseline_options_json TEXT NOT NULL DEFAULT '', "
            + "locked_indices_json TEXT NOT NULL, protector_item_id TEXT NOT NULL DEFAULT '', "
            + "evaluation_item_id TEXT NOT NULL DEFAULT '', catalyst_item_id TEXT NOT NULL DEFAULT '', "
            + "created_at_ms INTEGER NOT NULL, PRIMARY KEY(character_id, instance_id))");
      }
    }
  }

  private static void initJournalSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE p12_trade_escrow("
          + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL, "
          + "partner_name TEXT NOT NULL, state TEXT NOT NULL, gold_a INTEGER NOT NULL, "
          + "gold_b INTEGER NOT NULL, dia_a INTEGER NOT NULL, dia_b INTEGER NOT NULL, "
          + "items_a TEXT NOT NULL, items_b TEXT NOT NULL, updated_at INTEGER NOT NULL)");
    }
  }

  private static void seedLockedTrade(
      Connection conn, String tradeId, long from, long to, long uid) throws Exception {
    String sql = "INSERT INTO p12_trade_escrow(trade_id,initiator_id,partner_id,partner_name,"
        + "state,gold_a,gold_b,dia_a,dia_b,items_a,items_b,updated_at) "
        + "VALUES(?,?,?,'Bob','LOCKED',0,0,0,0,?,'',1700000000)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, tradeId);
      ps.setLong(2, from);
      ps.setLong(3, to);
      ps.setString(4, String.valueOf(uid));
      ps.executeUpdate();
    }
  }

  private static long insertGear(Database db, long ownerId, int slot, long uid) throws Exception {
    String sql = "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
        + "enhance_level,option_choice) VALUES(?,?,?,?,?,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0,'') "
        + "RETURNING id";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, slot + 1);
      ps.setInt(3, slot);
      ps.setLong(4, uid & 0xFFFFFFFFL);
      ps.setLong(5, uid >>> 32);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void insertPendingReidentify(Database db, long ownerId, long rowId) throws Exception {
    String sql = "INSERT INTO pending_reidentify_options(character_id,instance_id,"
        + "candidate_options_json,baseline_options_json,locked_indices_json,created_at_ms) "
        + "VALUES(?,?,'[{\"id\":\"ATK\",\"val\":120}]','{}','[]',1700000000000)";
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, ownerId);
      ps.setLong(2, rowId);
      ps.executeUpdate();
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    checks++;
  }
}
