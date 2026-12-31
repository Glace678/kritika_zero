/* 【模块职责】回归验证商城词条写入 equipment_instance_status 时的异源主键冲突预检与事务回滚。
 * 【上游入口与下游输出】直接调用 InventoryActionDao.applyCashOptionStatusInTx 与 P12TownBankTeleportService.applyCashOption，验证异常、Result=1 及落库原子性。
 * 【线程模型与不变量】每个场景使用独立临时 SQLite 库与 EmbeddedChannel，异源占用必须抛出 BusinessRejectionException 且不扣道具、不改写原值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改商城词条落库或主键约束后运行 java -ea org.jfzr.hardening.L131CashOptionPkCollisionTest。
 */

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryActionDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L131CashOptionPkCollisionTest {
  private static int checks;

  private L131CashOptionPkCollisionTest() {}

  public static void main(String[] args) throws Exception {
    verifyForeignSourceSameKeyCollision();
    verifySameSourceOverwriteAndReroll();
    verifyForeignSourceDifferentKeyNoConflict();
    verifyForeignSourceDifferentKindNoConflict();
    System.out.println("PASS L131CashOptionPkCollisionTest checks=" + checks);
  }

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("L131CashOptionPkCollisionTest failed: " + label);
    }
  }

  /** Scenario 1: foreign-source STATUS row with same status_key rejects cleanly and rolls back. */
  private static void verifyForeignSourceSameKeyCollision() throws Exception {
    Path dir = Files.createTempDirectory("l131-cash-pk-collision-");
    Path dbPath = dir.resolve("collision.db");
    var ch = new EmbeddedChannel();
    try (var db = new Database(dbPath.toString())) {
      seedFixture(db);
      exec(
          db,
          "UPDATE character_inventory SET option_choice='PrevOption' WHERE id=1002");
      exec(
          db,
          "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source) "
              + "VALUES(1002, 'STATUS', 'AttackPower', 55.5, 'p12:base_status')");

      // 1a. Direct DAO call throws BusinessRejectionException mentioning the occupying source
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        boolean rejected = false;
        String message = null;
        try {
          InventoryActionDao.applyCashOptionStatusInTx(
              conn, 1, 1002L, "CashOpt_Atk_100", "AttackPower", 100.0);
        } catch (BusinessRejectionException expected) {
          rejected = true;
          message = expected.getMessage();
        } finally {
          conn.rollback();
        }
        check(rejected, "direct DAO call rejects foreign p12:base_status collision");
        check(
            message != null && message.contains("p12:base_status"),
            "rejection message identifies occupying source p12:base_status");
      }

      // 1b. End-to-end service call rolls back item consumption, option_choice, and preserves foreign row
      var dao = new P12WaveStateDao(db);
      Session online = makeOnlineSession(ch, 1, "Alice");
      Map<String, Object> overrides = new HashMap<>();
      boolean ok =
          P12TownConvenienceService.applyCashOption(
              dao, 1, online, 2, 0, 1002L, "CashOpt_Atk_100", overrides);
      check(!ok, "service applyCashOption returns false on p12:base_status collision");
      check(Integer.valueOf(1).equals(overrides.get("Result")), "collision returns Result=1");
      check(
          Long.valueOf(0L).equals(overrides.get("BlockExpiration")),
          "collision returns BlockExpiration=0L");
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=1001") == 3L,
          "cash item stack unchanged after rollback");
      check(
          "PrevOption".equals(
              queryString(db, "SELECT option_choice FROM character_inventory WHERE id=1002")),
          "option_choice unchanged after rollback");
      check(
          queryDouble(
                  db,
                  "SELECT value FROM equipment_instance_status "
                      + "WHERE instance_id=1002 AND kind='STATUS' AND status_key='AttackPower' "
                      + "AND source='p12:base_status'")
              == 55.5,
          "foreign p12:base_status row value preserved");

      // 1c. Also verify with 'identify' foreign source
      exec(
          db,
          "UPDATE equipment_instance_status SET source='identify', value=77.0 "
              + "WHERE instance_id=1002 AND kind='STATUS' AND status_key='AttackPower'");
      Map<String, Object> identifyOverrides = new HashMap<>();
      boolean identifyOk =
          P12TownConvenienceService.applyCashOption(
              dao, 1, online, 2, 0, 1002L, "CashOpt_Atk_100", identifyOverrides);
      check(!identifyOk, "service applyCashOption returns false on identify collision");
      check(
          Integer.valueOf(1).equals(identifyOverrides.get("Result")),
          "identify collision returns Result=1");
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=1001") == 3L,
          "cash item stack still unchanged on identify collision");
      check(
          queryDouble(
                  db,
                  "SELECT value FROM equipment_instance_status "
                      + "WHERE instance_id=1002 AND kind='STATUS' AND status_key='AttackPower' "
                      + "AND source='identify'")
              == 77.0,
          "foreign identify row value preserved");
    } finally {
      ch.finishAndReleaseAll();
      deleteTree(dir);
    }
  }

  /** Scenario 2: same-source p12:cash_option old row (same key or different key) is cleanly replaced. */
  private static void verifySameSourceOverwriteAndReroll() throws Exception {
    Path dir = Files.createTempDirectory("l131-cash-pk-same-");
    Path dbPath = dir.resolve("same.db");
    var ch = new EmbeddedChannel();
    try (var db = new Database(dbPath.toString())) {
      seedFixture(db);
      exec(
          db,
          "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source) "
              + "VALUES(1002, 'STATUS', 'AttackPower', 50.0, 'p12:cash_option')");

      var dao = new P12WaveStateDao(db);
      Session online = makeOnlineSession(ch, 1, "Alice");

      // 2a. Overwrite same status_key owned by p12:cash_option
      Map<String, Object> sameKeyRes = new HashMap<>();
      check(
          P12TownConvenienceService.applyCashOption(
              dao, 1, online, 2, 0, 1002L, "CashOpt_Atk_100", sameKeyRes),
          "same-source same-key overwrite succeeds");
      check(Integer.valueOf(0).equals(sameKeyRes.get("Result")), "same-key overwrite Result=0");
      check(
          queryDouble(
                  db,
                  "SELECT value FROM equipment_instance_status "
                      + "WHERE instance_id=1002 AND kind='STATUS' AND status_key='AttackPower' "
                      + "AND source='p12:cash_option'")
              == 100.0,
          "same-key value updated 50.0 -> 100.0");
      check(
          "CashOpt_Atk_100".equals(
              queryString(db, "SELECT option_choice FROM character_inventory WHERE id=1002")),
          "option_choice updated to CashOpt_Atk_100");
      check(
          queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=1001") == 2L,
          "stack decremented 3 -> 2");

      // 2b. Reroll to a different status_key owned by p12:cash_option
      Map<String, Object> diffKeyRes = new HashMap<>();
      check(
          P12TownConvenienceService.applyCashOption(
              dao, 1, online, 2, 0, 1002L, "CashOpt_Crit_25", diffKeyRes),
          "same-source different-key reroll succeeds");
      check(Integer.valueOf(0).equals(diffKeyRes.get("Result")), "different-key reroll Result=0");
      check(
          queryLong(
                  db,
                  "SELECT COUNT(*) FROM equipment_instance_status "
                      + "WHERE instance_id=1002 AND kind='STATUS' AND source='p12:cash_option'")
              == 1L,
          "only one p12:cash_option STATUS row remains");
      check(
          queryDouble(
                  db,
                  "SELECT value FROM equipment_instance_status "
                      + "WHERE instance_id=1002 AND kind='STATUS' AND status_key='CriticalRate' "
                      + "AND source='p12:cash_option'")
              == 25.0,
          "rerolled CriticalRate row persisted");
      check(
          "CashOpt_Crit_25".equals(
              queryString(db, "SELECT option_choice FROM character_inventory WHERE id=1002")),
          "option_choice updated to CashOpt_Crit_25");
    } finally {
      ch.finishAndReleaseAll();
      deleteTree(dir);
    }
  }

  /** Scenario 3: foreign-source STATUS row with a different status_key does not conflict. */
  private static void verifyForeignSourceDifferentKeyNoConflict() throws Exception {
    Path dir = Files.createTempDirectory("l131-cash-pk-diffkey-");
    Path dbPath = dir.resolve("diffkey.db");
    var ch = new EmbeddedChannel();
    try (var db = new Database(dbPath.toString())) {
      seedFixture(db);
      exec(
          db,
          "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source) "
              + "VALUES(1002, 'STATUS', 'Defense', 40.0, 'identify')");

      var dao = new P12WaveStateDao(db);
      Session online = makeOnlineSession(ch, 1, "Alice");
      Map<String, Object> res = new HashMap<>();
      check(
          P12TownConvenienceService.applyCashOption(
              dao, 1, online, 2, 0, 1002L, "CashOpt_Atk_100", res),
          "foreign-source different status_key succeeds");
      check(Integer.valueOf(0).equals(res.get("Result")), "different status_key Result=0");
      check(
          queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id=1002")
              == 2L,
          "both foreign Defense and cash AttackPower rows coexist");
      check(
          queryDouble(
                  db,
                  "SELECT value FROM equipment_instance_status "
                      + "WHERE instance_id=1002 AND kind='STATUS' AND status_key='Defense' "
                      + "AND source='identify'")
              == 40.0,
          "foreign Defense row untouched");
      check(
          queryDouble(
                  db,
                  "SELECT value FROM equipment_instance_status "
                      + "WHERE instance_id=1002 AND kind='STATUS' AND status_key='AttackPower' "
                      + "AND source='p12:cash_option'")
              == 100.0,
          "cash AttackPower row written");
    } finally {
      ch.finishAndReleaseAll();
      deleteTree(dir);
    }
  }

  /** Scenario 4: foreign-source row with same status_key but different kind does not conflict. */
  private static void verifyForeignSourceDifferentKindNoConflict() throws Exception {
    Path dir = Files.createTempDirectory("l131-cash-pk-diffkind-");
    Path dbPath = dir.resolve("diffkind.db");
    var ch = new EmbeddedChannel();
    try (var db = new Database(dbPath.toString())) {
      seedFixture(db);
      exec(
          db,
          "INSERT INTO equipment_instance_status(instance_id, kind, status_key, value, source) "
              + "VALUES(1002, 'ENCHANT', 'AttackPower', 33.0, 'enchant')");

      var dao = new P12WaveStateDao(db);
      Session online = makeOnlineSession(ch, 1, "Alice");
      Map<String, Object> res = new HashMap<>();
      check(
          P12TownConvenienceService.applyCashOption(
              dao, 1, online, 2, 0, 1002L, "CashOpt_Atk_100", res),
          "foreign-source different kind with same status_key succeeds");
      check(Integer.valueOf(0).equals(res.get("Result")), "different kind Result=0");
      check(
          queryLong(db, "SELECT COUNT(*) FROM equipment_instance_status WHERE instance_id=1002")
              == 2L,
          "ENCHANT and STATUS rows with same status_key coexist");
      check(
          queryDouble(
                  db,
                  "SELECT value FROM equipment_instance_status "
                      + "WHERE instance_id=1002 AND kind='ENCHANT' AND status_key='AttackPower' "
                      + "AND source='enchant'")
              == 33.0,
          "foreign ENCHANT row untouched");
      check(
          queryDouble(
                  db,
                  "SELECT value FROM equipment_instance_status "
                      + "WHERE instance_id=1002 AND kind='STATUS' AND status_key='AttackPower' "
                      + "AND source='p12:cash_option'")
              == 100.0,
          "cash STATUS row written");
    } finally {
      ch.finishAndReleaseAll();
      deleteTree(dir);
    }
  }

  private static Session makeOnlineSession(EmbeddedChannel ch, int charId, String account) {
    Session s = new Session("l131-online-" + charId, ch, Stage.GAME);
    s.account(account);
    s.accountId(100L + charId);
    s.characterId(charId);
    s.playerSerial(500 + charId);
    s.villageEntry(true);
    s.combatPlayerHp(100.0);
    return s;
  }

  private static void seedFixture(Database db) throws Exception {
    db.applySchema();
    exec(db, "INSERT OR IGNORE INTO account(id,login,password_hash) VALUES(101,'Alice','x')");
    exec(
        db,
        "INSERT OR IGNORE INTO game_character(id,account_id,name,class_id,level,exp,gold,dia,slot_index) "
            + "VALUES(1,101,'Alice',1,60,0,10000,100,0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, "
            + "EquipInfo_EquipPart TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
            + "item_serial INTEGER NOT NULL DEFAULT 1, item_serial_hi INTEGER NOT NULL DEFAULT 0, "
            + "item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0, "
            + "grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 100.0, "
            + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, "
            + "tab INTEGER NOT NULL DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0, "
            + "expire_time TEXT, option_choice TEXT NOT NULL DEFAULT '')");
    exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart) VALUES(10,'CashTicket_Atk','')");
    exec(db, "INSERT OR IGNORE INTO ItemInfo(row_id,Id,EquipInfo_EquipPart) VALUES(20,'Weapon_01','WEAPON')");
    exec(
        db,
        "INSERT OR IGNORE INTO character_inventory(id,character_id,tab,slot_index,slot_key,item_serial,item_row_id,item_id,stack_count,equipped,option_choice) "
            + "VALUES(1001,1,2,0,0,1001,10,'CashTicket_Atk',3,0,''),"
            + "(1002,1,0,0,0,1002,20,'Weapon_01',1,0,'')");
    exec(db, "CREATE TABLE CashOption(row_id INTEGER PRIMARY KEY, Id TEXT, StatusKey TEXT, StatusValue REAL, EquipPart TEXT)");
    exec(db, "CREATE TABLE CashOptionTable(row_id INTEGER PRIMARY KEY, Id TEXT, Item_row_id INTEGER, CashOptionId TEXT, CashOption_row_id INTEGER)");
    exec(db, "INSERT INTO CashOption VALUES(1, 'CashOpt_Atk_100', 'AttackPower', 100.0, 'WEAPON')");
    exec(db, "INSERT INTO CashOption VALUES(2, 'CashOpt_Crit_25', 'CriticalRate', 25.0, 'WEAPON')");
    exec(db, "INSERT INTO CashOptionTable VALUES(1, 'CashTicket_Atk', 10, 'CashOpt_Atk_100', 1)");
    exec(db, "INSERT INTO CashOptionTable VALUES(2, 'CashTicket_Atk', 10, 'CashOpt_Crit_25', 2)");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static double queryDouble(Database db, String sql) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getDouble(1) : Double.NaN;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection c = db.open();
        PreparedStatement ps = c.prepareStatement(sql);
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
