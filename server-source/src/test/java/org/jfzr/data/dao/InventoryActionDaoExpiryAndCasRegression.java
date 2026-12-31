/* 【模块职责】离线对抗回归验证 InventoryActionDao 的商城附魔过期拦截、全扣 CAS 守卫与 Legacy DB 兼容。
 * 【上游入口与下游输出】直接调用 InventoryActionDao 与 P12TownConvenienceService 操作独立 SQLite 夹具。
 * 【线程模型与不变量】过期/非法时间 fail-closed 拒绝、全扣 DELETE stack_count 失配回滚、缺 expire_time 列兼容通过。
 * 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.data.dao.InventoryActionDaoExpiryAndCasRegression 运行。
 */

package org.jfzr.data.dao;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.WriteTxn;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class InventoryActionDaoExpiryAndCasRegression {
  private static final String PAST = "2000-01-01 00:00:00";
  private static final String FUTURE = "2099-12-31 23:59:59";
  private static final String MALFORMED = "not-a-timestamp";
  private static int checks;

  private InventoryActionDaoExpiryAndCasRegression() {}

  public static void main(String[] args) throws Exception {
    verifyConsumeExpiryGuards();
    verifyCashOptionTargetExpiryGuards();
    verifyEndToEndCashOptionExpiryRollback();
    verifyFullStackDeleteCasGuardAndRollback();
    verifyConcurrentFullStackConsume();
    verifyLegacyDbWithoutExpireTimeColumn();
    System.out.println("PASS InventoryActionDaoExpiryAndCasRegression checks=" + checks);
  }

  private static void verifyConsumeExpiryGuards() throws Exception {
    Path dir = Files.createTempDirectory("inv-dao-consume-expiry-");
    try (var db = new Database(dir.resolve("test.db").toString())) {
      seedStandardSchema(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,expire_time) VALUES"
              + "(101,1,2,0,0,101,10,'CashTicket_Atk',2,0,'" + PAST + "'),"
              + "(102,1,2,1,1,102,10,'CashTicket_Atk',2,0,'" + MALFORMED + "'),"
              + "(103,1,2,2,2,103,10,'CashTicket_Atk',2,0,NULL),"
              + "(104,1,2,3,3,104,10,'CashTicket_Atk',1,0,''),"
              + "(105,1,2,4,4,105,10,'CashTicket_Atk',1,0,'" + FUTURE + "')");

      expectBusinessRejection(
          () -> consumeInTx(db, 1, 2, 0, 1), "expired ticket must be rejected");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=101") == 2L,
          "expired ticket stack must remain unchanged");

      expectBusinessRejection(
          () -> consumeInTx(db, 1, 2, 1, 1), "malformed expire_time ticket must fail closed");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=102") == 2L,
          "malformed expire_time ticket stack must remain unchanged");

      var nullRes = consumeInTx(db, 1, 2, 2, 1);
      check(nullRes.remaining() == 1, "NULL expire_time partial consume succeeds");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=103") == 1L,
          "NULL expire_time stack decremented to 1");

      var emptyRes = consumeInTx(db, 1, 2, 3, 1);
      check(emptyRes.remaining() == 0, "empty expire_time full consume succeeds");
      check(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id=104") == 0L,
          "empty expire_time depleted row deleted");

      var futureRes = consumeInTx(db, 1, 2, 4, 1);
      check(futureRes.remaining() == 0, "future expire_time full consume succeeds");
      check(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id=105") == 0L,
          "future expire_time depleted row deleted");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyCashOptionTargetExpiryGuards() throws Exception {
    Path dir = Files.createTempDirectory("inv-dao-target-expiry-");
    try (var db = new Database(dir.resolve("test.db").toString())) {
      seedStandardSchema(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,expire_time,option_choice) VALUES"
              + "(201,1,0,0,0,201,20,'Weapon_01',1,0,'" + PAST + "',''),"
              + "(202,1,0,1,1,202,20,'Weapon_01',1,0,'" + MALFORMED + "',''),"
              + "(203,1,0,2,2,203,20,'Weapon_01',1,0,NULL,''),"
              + "(204,1,0,3,3,204,20,'Weapon_01',1,0,'',''),"
              + "(205,1,0,4,4,205,20,'Weapon_01',1,0,'" + FUTURE + "','')");

      expectBusinessRejection(
          () -> applyCashOptionInTx(db, 1, 201L, "CashOpt_Atk_100", "AttackPower", 100.0),
          "expired target equipment must be rejected");
      check("".equals(queryString(db, "SELECT option_choice FROM character_inventory WHERE id=201")),
          "expired target option_choice unchanged");
      check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id=201") == 0L,
          "expired target status not written");

      expectBusinessRejection(
          () -> applyCashOptionInTx(db, 1, 202L, "CashOpt_Atk_100", "AttackPower", 100.0),
          "malformed expire_time target equipment must fail closed");
      check("".equals(queryString(db, "SELECT option_choice FROM character_inventory WHERE id=202")),
          "malformed target option_choice unchanged");

      applyCashOptionInTx(db, 1, 203L, "CashOpt_Atk_100", "AttackPower", 100.0);
      applyCashOptionInTx(db, 1, 204L, "CashOpt_Atk_100", "AttackPower", 100.0);
      applyCashOptionInTx(db, 1, 205L, "CashOpt_Atk_100", "AttackPower", 100.0);
      check("CashOpt_Atk_100".equals(queryString(db, "SELECT option_choice FROM character_inventory WHERE id=203")),
          "NULL expire_time target updated");
      check("CashOpt_Atk_100".equals(queryString(db, "SELECT option_choice FROM character_inventory WHERE id=204")),
          "empty expire_time target updated");
      check("CashOpt_Atk_100".equals(queryString(db, "SELECT option_choice FROM character_inventory WHERE id=205")),
          "future expire_time target updated");
      check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id IN (203,204,205)") == 3L,
          "valid targets persisted cash option status");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyEndToEndCashOptionExpiryRollback() throws Exception {
    Path dir = Files.createTempDirectory("inv-dao-e2e-expiry-");
    var ch = new EmbeddedChannel();
    try (var db = new Database(dir.resolve("test.db").toString())) {
      seedStandardSchema(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,expire_time,option_choice) VALUES"
              + "(301,1,2,0,0,301,10,'CashTicket_Atk',1,0,'" + PAST + "',''),"
              + "(302,1,2,1,1,302,10,'CashTicket_Atk',2,0,'" + FUTURE + "',''),"
              + "(303,1,0,0,0,303,20,'Weapon_01',1,0,NULL,''),"
              + "(304,1,0,1,1,304,20,'Weapon_01',1,0,'" + PAST + "','')");

      var dao = new P12WaveStateDao(db);
      Session session = makeOnlineSession(ch, 1, "Alice");

      Map<String, Object> resExpiredVoucher = new HashMap<>();
      boolean ok1 = P12TownConvenienceService.applyCashOption(
          dao, 1, session, 2, 0, 303L, "CashOpt_Atk_100", resExpiredVoucher);
      check(!ok1 && Integer.valueOf(1).equals(resExpiredVoucher.get("Result")),
          "e2e expired voucher on valid weapon rejected with Result=1");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=301") == 1L,
          "e2e expired voucher not consumed");
      check("".equals(queryString(db, "SELECT option_choice FROM character_inventory WHERE id=303")),
          "e2e valid weapon not modified by expired voucher");

      Map<String, Object> resExpiredTarget = new HashMap<>();
      boolean ok2 = P12TownConvenienceService.applyCashOption(
          dao, 1, session, 2, 1, 304L, "CashOpt_Atk_100", resExpiredTarget);
      check(!ok2 && Integer.valueOf(1).equals(resExpiredTarget.get("Result")),
          "e2e valid voucher on expired weapon rejected with Result=1");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=302") == 2L,
          "e2e valid voucher rolled back when target weapon is expired");
      check("".equals(queryString(db, "SELECT option_choice FROM character_inventory WHERE id=304")),
          "e2e expired weapon option_choice untouched");
    } finally {
      ch.finishAndReleaseAll();
      deleteTree(dir);
    }
  }

  private static void verifyFullStackDeleteCasGuardAndRollback() throws Exception {
    Path dir = Files.createTempDirectory("inv-dao-cas-delete-");
    try (var db = new Database(dir.resolve("test.db").toString())) {
      seedStandardSchema(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,expire_time) VALUES"
              + "(401,1,2,0,0,401,10,'CashTicket_Atk',1,0,NULL)",
          "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES"
              + "(401,'STATUS','Marker',1.0,'test')",
          "CREATE TRIGGER mutate_stack_before_delete AFTER DELETE ON equipment_instance_status "
              + "BEGIN UPDATE character_inventory SET stack_count = stack_count + 1 WHERE id = OLD.instance_id; END");

      expectBusinessRejection(
          () -> consumeInTx(db, 1, 2, 0, 1),
          "full-stack delete must reject when stack_count changed before DELETE");
      check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=401") == 1L,
          "CAS rejection rolled back stack_count to original 1");
      check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id=401") == 1L,
          "CAS rejection rolled back aux table deletion");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyConcurrentFullStackConsume() throws Exception {
    Path dir = Files.createTempDirectory("inv-dao-concurrent-consume-");
    try (var db = new Database(dir.resolve("test.db").toString())) {
      seedStandardSchema(db);
      exec(
          db,
          "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,expire_time) VALUES"
              + "(501,1,2,0,0,501,10,'CashTicket_Atk',1,0,'" + FUTURE + "')");

      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> f1 = pool.submit(() -> runConcurrentConsume(db, start));
        Future<Boolean> f2 = pool.submit(() -> runConcurrentConsume(db, start));
        start.countDown();
        int succeeded = (f1.get() ? 1 : 0) + (f2.get() ? 1 : 0);
        check(succeeded == 1, "concurrent 1-stack consume must succeed exactly once, got " + succeeded);
        check(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id=501") == 0L,
            "consumed row deleted exactly once");
      } finally {
        pool.shutdownNow();
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static boolean runConcurrentConsume(Database db, CountDownLatch start) throws Exception {
    start.await();
    try {
      consumeInTx(db, 1, 2, 0, 1);
      return true;
    } catch (BusinessRejectionException expected) {
      return false;
    }
  }

  private static void verifyLegacyDbWithoutExpireTimeColumn() throws Exception {
    Path dir = Files.createTempDirectory("inv-dao-legacy-db-");
    try (var db = new Database(dir.resolve("legacy.db").toString())) {
      exec(
          db,
          "CREATE TABLE equipment_instance_status("
              + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
              + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))",
          "CREATE TABLE character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
              + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 1, item_id TEXT NOT NULL, "
              + "item_row_id INTEGER NOT NULL DEFAULT 0, stack_count INTEGER NOT NULL, "
              + "equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL DEFAULT 0, "
              + "option_choice TEXT NOT NULL DEFAULT '')",
          "INSERT INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,option_choice) VALUES"
              + "(601,1,2,0,0,601,10,'CashTicket_Atk',2,0,''),"
              + "(602,1,0,0,0,602,20,'Weapon_01',1,0,'')");

      var first = consumeInTx(db, 1, 2, 0, 1);
      check(first.remaining() == 1, "legacy DB partial consume succeeds");
      var second = consumeInTx(db, 1, 2, 0, 1);
      check(second.remaining() == 0, "legacy DB full-stack consume succeeds");
      check(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id=601") == 0L,
          "legacy DB depleted row deleted");

      var target = applyCashOptionInTx(db, 1, 602L, "CashOpt_Atk_100", "AttackPower", 100.0);
      check(target.instanceId() == 602L, "legacy DB applyCashOptionStatusInTx succeeds");
      check("CashOpt_Atk_100".equals(queryString(db, "SELECT option_choice FROM character_inventory WHERE id=602")),
          "legacy DB option_choice persisted");
      check(queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id=602") == 1L,
          "legacy DB cash option status persisted");
    } finally {
      deleteTree(dir);
    }
  }

  private static InventoryActionDao.ConsumedItem consumeInTx(
      Database db, int characterId, int tab, int slot, int quantity) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      var res = InventoryActionDao.consumeInventoryStackInTx(conn, characterId, tab, slot, quantity);
      tx.commit();
      return res;
    }
  }

  private static InventoryActionDao.CashOptionTarget applyCashOptionInTx(
      Database db,
      int characterId,
      long targetInstanceId,
      String optionId,
      String statusKey,
      double value)
      throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      var res =
          InventoryActionDao.applyCashOptionStatusInTx(
              conn, characterId, targetInstanceId, optionId, statusKey, value);
      tx.commit();
      return res;
    }
  }

  private static void seedStandardSchema(Database db) throws Exception {
    db.applySchema();
    exec(
        db,
        "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(101,'Alice','x')",
        "INSERT OR IGNORE INTO game_character(id,account_id,name,class_id,level,exp,gold,dia,slot_index) "
            + "VALUES(1,101,'Alice',1,60,0,10000,100,0)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, EquipInfo_EquipPart TEXT)",
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))",
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
            + "item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
            + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
            + "grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 100.0, "
            + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
            + "tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
            + "expire_time TEXT, option_choice TEXT NOT NULL DEFAULT '')",
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart) VALUES(10,'CashTicket_Atk','')",
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart) VALUES(20,'Weapon_01','WEAPON')",
        "CREATE TABLE CashOption(row_id INTEGER PRIMARY KEY, Id TEXT, StatusKey TEXT, StatusValue REAL, EquipPart TEXT)",
        "CREATE TABLE CashOptionTable(row_id INTEGER PRIMARY KEY, Id TEXT, Item_row_id INTEGER, CashOptionId TEXT, CashOption_row_id INTEGER)",
        "INSERT INTO CashOption VALUES(1, 'CashOpt_Atk_100', 'AttackPower', 100.0, 'WEAPON')",
        "INSERT INTO CashOptionTable VALUES(1, 'CashTicket_Atk', 10, 'CashOpt_Atk_100', 1)");
  }

  private static Session makeOnlineSession(EmbeddedChannel ch, int charId, String account) {
    Session s = new Session("inv-dao-expiry-" + charId, ch, Stage.GAME);
    s.account(account);
    s.accountId(100L + charId);
    s.characterId(charId);
    s.playerSerial(500 + charId);
    s.villageEntry(true);
    s.combatPlayerHp(100.0);
    return s;
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }

  private static void expectBusinessRejection(SqlAction action, String label) throws Exception {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      check(true, label);
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException: " + label);
  }

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("InventoryActionDaoExpiryAndCasRegression failed: " + label);
    }
  }

  private static void exec(Database db, String... statements) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : statements) {
        st.execute(sql);
      }
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
