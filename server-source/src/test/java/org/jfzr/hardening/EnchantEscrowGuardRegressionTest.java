/* 【模块职责】回归验证 EnchantService 全写路径的 EscrowGuard 交易托管拦截与卷轴/装备 StockIdentity 托管校验。
 * 【上游入口与下游输出】独立运行于临时 SQLite 库，覆盖 applyEnchant/replaceEnchant/applyEnchantAtSlot/removeEnchant。
 * 【线程模型与不变量】交易活跃期与外部托管冲突均抛 IllegalArgumentException，附魔表与卷轴库存零变更；终态与非托管路径正常放行。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 EnchantService 托管守卫或 StockIdentity 后运行本测试与 L134EnchantGuardTest。
 */
package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Random;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;

public final class EnchantEscrowGuardRegressionTest {
  private static final long CHAR_A = 1L;
  private static final long CHAR_B = 2L;
  private static final long SWORD_FRESH = 101L;
  private static final long SWORD_ENCHANTED = 102L;
  private static final long SCROLL_ATK = 201L;
  private static final long SCROLL_CRIT = 202L;
  private static final long SCROLL_ATK_UID = 6001L;

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("enchant-escrow-guard-reg-");
    try {
      testP12TradeEscrowStatesBlockAllWritePaths(tmp.resolve("p12-trade-escrow.db"));
      testTradeSessionsBlockAllWritePaths(tmp.resolve("trade-sessions.db"));
      testScrollExternalCustodyBlocked(tmp.resolve("scroll-custody.db"));
      testNormalMultiplayerAndNonTradeBankAllowed(tmp.resolve("normal-allow.db"));
      System.out.println("ALL ENCHANT ESCROW GUARD & STOCK IDENTITY CHECKS PASSED!");
    } finally {
      deleteRecursive(tmp);
    }
  }

  private static void testP12TradeEscrowStatesBlockAllWritePaths(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedSchema(db);
      var svc = new EnchantService(db);
      svc.applyEnchant(CHAR_A, SWORD_ENCHANTED, SCROLL_ATK, 0, new Random(1));
      long atkBefore = scrollCount(db, SCROLL_ATK);
      long critBefore = scrollCount(db, SCROLL_CRIT);

      for (String state : List.of("PENDING", "OPEN", "ESCROW", "LOCKED")) {
        exec(db, "DELETE FROM p12_trade_escrow");
        exec(db, "INSERT INTO p12_trade_escrow(trade_id, initiator_id, partner_id, state) "
            + "VALUES('t-" + state + "', " + CHAR_A + ", " + CHAR_B + ", '" + state + "')");
        assertAllFourWritePathsRejected(svc, db, atkBefore, critBefore, "p12_trade_escrow initiator " + state);

        exec(db, "DELETE FROM p12_trade_escrow");
        exec(db, "INSERT INTO p12_trade_escrow(trade_id, initiator_id, partner_id, state) "
            + "VALUES('t-p-" + state + "', " + CHAR_B + ", " + CHAR_A + ", '" + state + "')");
        assertAllFourWritePathsRejected(svc, db, atkBefore, critBefore, "p12_trade_escrow partner " + state);
      }

      exec(db, "DELETE FROM p12_trade_escrow");
      exec(db, "INSERT INTO p12_trade_escrow(trade_id, initiator_id, partner_id, state) "
          + "VALUES('t-done', " + CHAR_A + ", " + CHAR_B + ", 'COMMITTED'),"
          + "('t-rb', " + CHAR_B + ", " + CHAR_A + ", 'ROLLED_BACK')");
      var applied = svc.applyEnchant(CHAR_A, SWORD_FRESH, SCROLL_ATK, 0, new Random(2));
      check(applied.remainingScrolls() == atkBefore - 1, "COMMITTED/ROLLED_BACK must allow applyEnchant");
      var replaced = svc.replaceEnchant(CHAR_A, SWORD_ENCHANTED, SCROLL_CRIT, 0, new Random(3));
      check("Enchant_Crit".equals(replaced.entry().enchantId()), "terminal trade must allow replaceEnchant");
      check(svc.removeEnchant(CHAR_A, SWORD_ENCHANTED, 0), "terminal trade must allow removeEnchant");
    }
    System.out.println("PASS [1/4]: p12_trade_escrow PENDING/OPEN/ESCROW/LOCKED 全写路径拦截与终态放行");
  }

  private static void testTradeSessionsBlockAllWritePaths(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedSchema(db);
      var svc = new EnchantService(db);
      svc.applyEnchant(CHAR_A, SWORD_ENCHANTED, SCROLL_ATK, 0, new Random(10));
      long atkBefore = scrollCount(db, SCROLL_ATK);
      long critBefore = scrollCount(db, SCROLL_CRIT);

      for (String status : List.of("PENDING", "OPEN", "FIRST_CONFIRMED")) {
        exec(db, "DELETE FROM trade_sessions");
        exec(db, "INSERT INTO trade_sessions(trade_id, initiator_id, partner_id, target_name, status) "
            + "VALUES('s-" + status + "', " + CHAR_A + ", " + CHAR_B + ", 'Bob', '" + status + "')");
        assertAllFourWritePathsRejected(svc, db, atkBefore, critBefore, "trade_sessions " + status);
      }

      // Pending invite addressed to Alice by target_name must also block Alice.
      exec(db, "DELETE FROM trade_sessions");
      exec(db, "INSERT INTO trade_sessions(trade_id, initiator_id, partner_id, target_name, status) "
          + "VALUES('s-target', " + CHAR_B + ", 0, 'Alice', 'PENDING')");
      assertAllFourWritePathsRejected(svc, db, atkBefore, critBefore, "trade_sessions PENDING target_name");

      exec(db, "DELETE FROM trade_sessions");
      exec(db, "INSERT INTO trade_sessions(trade_id, initiator_id, partner_id, target_name, status) "
          + "VALUES('s-done', " + CHAR_A + ", " + CHAR_B + ", 'Bob', 'COMMITTED')");
      var slotRes = svc.applyEnchantAtSlot(CHAR_A, 0, 0, false, 1, 0, 0, new Random(11));
      check(slotRes.targetInventoryId() == SWORD_FRESH, "COMMITTED trade_sessions must allow applyEnchantAtSlot");
    }
    System.out.println("PASS [2/4]: trade_sessions PENDING/OPEN/FIRST_CONFIRMED 全写路径拦截与终态放行");
  }

  private static void testScrollExternalCustodyBlocked(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedSchema(db);
      var svc = new EnchantService(db);
      long atkBefore = scrollCount(db, SCROLL_ATK);

      // 1. Auction escrow (economy_auction_escrow)
      exec(db, "INSERT INTO economy_auction_escrow(oid, seller, item_uid) VALUES(1, 1, " + SCROLL_ATK_UID + ")");
      expectReject(() -> svc.applyEnchant(CHAR_A, SWORD_FRESH, SCROLL_ATK, 0, new Random(20)),
          "scroll in economy_auction_escrow must be rejected");
      expectReject(() -> svc.applyEnchantAtSlot(CHAR_A, 0, 0, false, 1, 0, 0, new Random(21)),
          "applyEnchantAtSlot with auction-escrowed scroll must be rejected");
      check(scrollCount(db, SCROLL_ATK) == atkBefore && enchantCount(db, SWORD_FRESH) == 0,
          "auction-escrowed scroll must not be consumed");
      exec(db, "DELETE FROM economy_auction_escrow");

      // 2. Active auction listing (auction_listings)
      exec(db, "INSERT INTO auction_listings(id, seller_id, status, item_uid) VALUES(1, 1, 'ACTIVE', "
          + SCROLL_ATK_UID + ")");
      expectReject(() -> svc.applyEnchant(CHAR_A, SWORD_FRESH, SCROLL_ATK, 0, new Random(22)),
          "scroll in ACTIVE auction_listings must be rejected");
      check(scrollCount(db, SCROLL_ATK) == atkBefore && enchantCount(db, SWORD_FRESH) == 0,
          "auction_listings scroll must not be consumed");
      exec(db, "DELETE FROM auction_listings");

      // 3. Held mail attachment (mail_attachments)
      exec(db, "INSERT INTO mail_attachments(id, mail_id, state, item_uid) VALUES(1, 10, 'HELD', "
          + SCROLL_ATK_UID + ")");
      expectReject(() -> svc.applyEnchant(CHAR_A, SWORD_FRESH, SCROLL_ATK, 0, new Random(23)),
          "scroll in HELD mail_attachments must be rejected");
      check(scrollCount(db, SCROLL_ATK) == atkBefore && enchantCount(db, SWORD_FRESH) == 0,
          "mail_attachments scroll must not be consumed");
      exec(db, "DELETE FROM mail_attachments");

      // 4. Held trade escrow item (trade_escrow_items)
      exec(db, "INSERT INTO trade_escrow_items(id, trade_id, owner_id, state, item_uid) "
          + "VALUES(1, 't1', 1, 'HELD', " + SCROLL_ATK_UID + ")");
      expectReject(() -> svc.applyEnchant(CHAR_A, SWORD_FRESH, SCROLL_ATK, 0, new Random(24)),
          "scroll in HELD trade_escrow_items must be rejected");
      check(scrollCount(db, SCROLL_ATK) == atkBefore && enchantCount(db, SWORD_FRESH) == 0,
          "trade_escrow_items scroll must not be consumed");
      exec(db, "DELETE FROM trade_escrow_items");

      // 5. After clearing custody, scroll can be consumed normally.
      var ok = svc.applyEnchant(CHAR_A, SWORD_FRESH, SCROLL_ATK, 0, new Random(25));
      check(ok.remainingScrolls() == atkBefore - 1 && enchantCount(db, SWORD_FRESH) == 1,
          "non-escrowed scroll must succeed after custody release");
    }
    System.out.println("PASS [3/4]: 拍卖/邮件/交易托管中的附魔卷轴 100% 拒绝消费");
  }

  private static void testNormalMultiplayerAndNonTradeBankAllowed(Path dbPath) throws Exception {
    try (var db = new Database(dbPath.toString())) {
      seedSchema(db);
      // Unrelated bank assets & unrelated auction listing for another item UID (99999) must NOT block enchanting.
      exec(db, "INSERT INTO p8_bank_account(owner_id, category, gold) VALUES(1, 0, 50000)");
      exec(db, "INSERT INTO p8_bank_item(owner_id, category, item_id) VALUES(1, 0, 'Other_Item')");
      exec(db, "INSERT INTO auction_listings(id, seller_id, status, item_uid) VALUES(9, 1, 'ACTIVE', 99999)");

      var svc = new EnchantService(db);
      var applied = svc.applyEnchantAtSlot(CHAR_A, 0, 0, false, 1, 0, 0, new Random(30));
      check("Enchant_Attack".equals(applied.applyResult().entry().enchantId()),
          "normal applyEnchantAtSlot must succeed with unrelated bank/auction rows");
      var replaced = svc.replaceEnchant(CHAR_A, SWORD_FRESH, SCROLL_CRIT, 0, new Random(31));
      check("Enchant_Crit".equals(replaced.entry().enchantId()),
          "normal replaceEnchant must succeed");
      check(svc.removeEnchant(CHAR_A, SWORD_FRESH, 0),
          "normal removeEnchant must succeed");
      check(enchantCount(db, SWORD_FRESH) == 0,
          "enchant row must be removed after removeEnchant");
    }
    System.out.println("PASS [4/4]: 正常非交易附魔/覆盖/剥离与无关银行/拍卖行记录零回归");
  }

  private static void assertAllFourWritePathsRejected(
      EnchantService svc, Database db, long atkBefore, long critBefore, String label)
      throws Exception {
    expectReject(() -> svc.applyEnchant(CHAR_A, SWORD_FRESH, SCROLL_ATK, 0, new Random(101)),
        label + ": applyEnchant must throw IllegalArgumentException");
    expectReject(() -> svc.applyEnchantAtSlot(CHAR_A, 0, 0, false, 1, 0, 0, new Random(102)),
        label + ": applyEnchantAtSlot must throw IllegalArgumentException");
    expectReject(() -> svc.replaceEnchant(CHAR_A, SWORD_ENCHANTED, SCROLL_CRIT, 0, new Random(103)),
        label + ": replaceEnchant must throw IllegalArgumentException");
    expectReject(() -> svc.removeEnchant(CHAR_A, SWORD_ENCHANTED, 0),
        label + ": removeEnchant must throw IllegalArgumentException");

    check(scrollCount(db, SCROLL_ATK) == atkBefore, label + ": SCROLL_ATK stack must not change");
    check(scrollCount(db, SCROLL_CRIT) == critBefore, label + ": SCROLL_CRIT stack must not change");
    check(enchantCount(db, SWORD_FRESH) == 0, label + ": SWORD_FRESH must remain unenchanted");
    check("Enchant_Attack".equals(enchantId(db, SWORD_ENCHANTED)),
        label + ": SWORD_ENCHANTED must retain original Enchant_Attack");
  }

  private static void seedSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, delete_at TEXT, level INT)");
    exec(db, "INSERT INTO game_character VALUES(1, 'Alice', NULL, 60), (2, 'Bob', NULL, 60)");
    exec(db, "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    exec(db, "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE')");
    exec(db, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
        + "MaxStackCount INT, Grade TEXT, EquipInfo_EquipPart TEXT, ItemLevel TEXT, "
        + "UsableInfo_UseEffect TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
    exec(db, "INSERT INTO ItemInfo VALUES"
        + "(1,'Sword_A','EQUIPMENT_TAB',1,'RARE','MAIN_WEAPON','60','','AttackPower','100.0'),"
        + "(10,'Enchant_Attack','CONSUME_TAB',10,'RARE','','60','ENCHANT','AttackPower','120.0'),"
        + "(11,'Enchant_Crit','CONSUME_TAB',10,'RARE','','60','ENCHANT','CriticalRating','45.0')");
    exec(db, "CREATE TABLE EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, AvailableEquipPartInfos TEXT)");
    exec(db, "INSERT INTO EnchantInfo VALUES(1,'Enchant_Attack','MAIN_WEAPON'),(2,'Enchant_Crit','MAIN_WEAPON')");
    exec(db, "CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, "
        + "_parent_row_id TEXT, _ordinal TEXT, Id TEXT, IncreaseType TEXT, Value TEXT)");
    exec(db, "INSERT INTO IncreaseStatus VALUES"
        + "(1,'EnchantInfo','1','0','AttackPower','ADD','120.0'),"
        + "(2,'EnchantInfo','2','0','CriticalRating','ADD','45.0')");
    exec(db, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INT, "
        + "slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT, "
        + "item_id TEXT, item_row_id INT, grade TEXT, stack_count INT, equipped INT, tab INT)");
    exec(db, "INSERT INTO character_inventory VALUES"
        + "(101,1,0,0,5001,0,'Sword_A',1,'RARE',1,0,0),"
        + "(102,1,1,1,5002,0,'Sword_A',1,'RARE',1,0,0),"
        + "(201,1,0,0,6001,0,'Enchant_Attack',10,'RARE',5,0,1),"
        + "(202,1,1,1,6002,0,'Enchant_Crit',11,'RARE',5,0,1)");
    exec(db, "CREATE TABLE p12_trade_escrow(trade_id TEXT PRIMARY KEY, initiator_id INT, partner_id INT, state TEXT)");
    exec(db, "CREATE TABLE trade_sessions(trade_id TEXT PRIMARY KEY, initiator_id INT, partner_id INT, "
        + "target_name TEXT, status TEXT)");
    exec(db, "CREATE TABLE trade_escrow_items(id INTEGER PRIMARY KEY, trade_id TEXT, owner_id INT, "
        + "state TEXT, item_uid INT)");
    exec(db, "CREATE TABLE economy_auction_escrow(oid INTEGER PRIMARY KEY, seller INT, item_uid INT)");
    exec(db, "CREATE TABLE auction_listings(id INTEGER PRIMARY KEY, seller_id INT, status TEXT, item_uid INT)");
    exec(db, "CREATE TABLE mail_attachments(id INTEGER PRIMARY KEY, mail_id INT, state TEXT, item_uid INT)");
    exec(db, "CREATE TABLE p8_bank_account(owner_id INT, category INT, gold INT)");
    exec(db, "CREATE TABLE p8_bank_item(owner_id INT, category INT, item_id TEXT)");
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
  }

  private static long scrollCount(Database db, long id) throws Exception {
    return queryLong(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE id=" + id);
  }

  private static long enchantCount(Database db, long invId) throws Exception {
    return queryLong(db, "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id=" + invId);
  }

  private static String enchantId(Database db, long invId) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery("SELECT enchant_id FROM character_item_enchants WHERE inventory_id=" + invId)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectReject(ThrowingRun action, String message) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private static void deleteRecursive(Path path) {
    try (var walk = Files.walk(path)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort cleanup of temp directory.
        }
      });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp directory.
    }
  }
}
