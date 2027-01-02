/* 【模块职责】离线回归验证 SalvageVaultSnapshot.checkDestination 跨背包与个人仓库校验 MaxPossessionLimit。
 * 【上游入口与下游输出】创建隔离 SQLite 临时库并驱动 SalvageVaultSnapshot.checkDestination 与事务回滚验证。
 * 【线程模型与不变量】单进程独占临时库；仓库或背包达持有上限时必拒并原子回滚，未超限、无上限或缺仓库表时行为正确。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 SalvageVaultSnapshot.checkDestination 或 RewardInventory.totalCount 后必须重跑本回归。
 */

package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.FeatureDb;

public final class L134SalvagePossessionLimitTest {
  private static final long OWNER = 1L;
  private static final long OTHER_OWNER = 2L;
  private static final long ITEM_ROW_ID = 1L;
  private static final long TARGET_INSTANCE_ID = 101L;
  private static final long TARGET_UID = 200001L;
  private static final int TARGET_SLOT = 5;
  private static final int EQUIP_TAB = 0;
  private static final String GEAR = "EQ_BlueSpring_75_01_Sword_00";
  private static final long START_GOLD = 500_000L;

  private L134SalvagePossessionLimitTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("jfzr-l134-salvage-possession-");
    verifyBankCopyRejectsAndRollsBack(tempDir.resolve("bank-reject.db"));
    verifyBagCopyRejectsAndRollsBack(tempDir.resolve("bag-reject.db"));
    verifyCombinedBagAndBankLimit(tempDir.resolve("combined-limit.db"));
    verifyCleanRestoreAndIsolationAllowed(tempDir.resolve("clean-limit1.db"));
    verifyUnlimitedLimitAllowed(tempDir.resolve("unlimited.db"));
    verifyMinimalSchemaWithoutBankTable(tempDir.resolve("minimal-no-bank.db"));
    verifyMissingItemDefinitionPreserved(tempDir.resolve("missing-def.db"));
    System.out.println(
        "PASS L134SalvagePossessionLimitTest bankReject=true bagReject=true "
            + "combinedLimit=true cleanRestore=true unlimited=true "
            + "minimalNoBankTable=true missingDefPreserved=true");
  }

  private static void verifyBankCopyRejectsAndRollsBack(Path dbFile) throws Exception {
    try (Database db = openSeededDb(dbFile, 1, true)) {
      insertBankCopy(db, OWNER, 0, 0, 0, 1);
      expectRejected(() -> runCheckInTx(db, TARGET_INSTANCE_ID, ITEM_ROW_ID, GEAR),
          "Item possession limit reached");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD,
          "gold mutation must roll back when personal bank copy hits MaxPossessionLimit");
    }
  }

  private static void verifyBagCopyRejectsAndRollsBack(Path dbFile) throws Exception {
    try (Database db = openSeededDb(dbFile, 1, true)) {
      insertBagCopy(db, OWNER, 6, 200501L);
      expectRejected(() -> runCheckInTx(db, TARGET_INSTANCE_ID, ITEM_ROW_ID, GEAR),
          "Item possession limit reached");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD,
          "gold mutation must roll back when bag copy hits MaxPossessionLimit");
    }
  }

  private static void verifyCombinedBagAndBankLimit(Path dbFile) throws Exception {
    try (Database db = openSeededDb(dbFile, 2, true)) {
      insertBankCopy(db, OWNER, 0, 0, 0, 1);
      runCheckInTx(db, TARGET_INSTANCE_ID, ITEM_ROW_ID, GEAR);
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD - 100L,
          "restore should succeed when bank(1)+1 <= MaxPossessionLimit(2)");

      insertBagCopy(db, OWNER, 6, 200502L);
      expectRejected(() -> runCheckInTx(db, TARGET_INSTANCE_ID, ITEM_ROW_ID, GEAR),
          "Item possession limit reached");
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD - 100L,
          "combined bank(1)+bag(1)+1 > MaxPossessionLimit(2) must reject and roll back");
    }
  }

  private static void verifyCleanRestoreAndIsolationAllowed(Path dbFile) throws Exception {
    try (Database db = openSeededDb(dbFile, 1, true)) {
      // Another character's personal bank and non-personal bank categories must not block OWNER.
      insertBankCopy(db, OTHER_OWNER, 0, 0, 0, 1);
      insertBankCopy(db, OWNER, 1, 0, 0, 1);
      runCheckInTx(db, TARGET_INSTANCE_ID, ITEM_ROW_ID, GEAR);
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD - 100L,
          "restore should succeed when OWNER has 0 copies in bag and personal bank");
    }
  }

  private static void verifyUnlimitedLimitAllowed(Path dbFile) throws Exception {
    try (Database db = openSeededDb(dbFile, 0, true)) {
      insertBankCopy(db, OWNER, 0, 0, 0, 2);
      insertBagCopy(db, OWNER, 6, 200503L);
      runCheckInTx(db, TARGET_INSTANCE_ID, ITEM_ROW_ID, GEAR);
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD - 100L,
          "MaxPossessionLimit=0 should allow restore with existing bank and bag copies");

      exec(db, "UPDATE ItemInfo SET MaxPossessionLimit=-1 WHERE row_id=1");
      runCheckInTx(db, TARGET_INSTANCE_ID, ITEM_ROW_ID, GEAR);
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD - 200L,
          "MaxPossessionLimit<0 should allow restore with existing bank and bag copies");
    }
  }

  private static void verifyMinimalSchemaWithoutBankTable(Path dbFile) throws Exception {
    try (Database db = openSeededDb(dbFile, 1, false)) {
      insertBagCopy(db, OWNER, 6, 200504L);
      expectRejected(() -> runCheckInTx(db, TARGET_INSTANCE_ID, ITEM_ROW_ID, GEAR),
          "Item possession limit reached");

      exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND slot_index=6");
      runCheckInTx(db, TARGET_INSTANCE_ID, ITEM_ROW_ID, GEAR);
      require(scalar(db, "SELECT gold FROM game_character WHERE id=?", OWNER) == START_GOLD - 100L,
          "minimal schema without p8_bank_item should succeed when bag has 0 copies");
    }
  }

  private static void verifyMissingItemDefinitionPreserved(Path dbFile) throws Exception {
    try (Database db = openSeededDb(dbFile, 1, true)) {
      expectRejected(() -> runCheckInTx(db, TARGET_INSTANCE_ID, 999L, GEAR),
          "Original item definition is no longer exact");
      expectRejected(() -> runCheckInTx(db, TARGET_INSTANCE_ID, ITEM_ROW_ID, "Wrong_Item_Id"),
          "Original item definition is no longer exact");
    }
  }

  private static void runCheckInTx(Database db, long instanceId, long itemRowId, String itemId)
      throws Exception {
    try (Connection connection = db.open(); Statement tx = connection.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        try (PreparedStatement deduct = connection.prepareStatement(
            "UPDATE game_character SET gold = gold - 100 WHERE id = ?")) {
          deduct.setLong(1, OWNER);
          deduct.executeUpdate();
        }
        invokeCheckDestination(connection, instanceId, itemRowId, itemId);
        tx.execute("COMMIT");
      } catch (Exception e) {
        tx.execute("ROLLBACK");
        throw e;
      }
    }
  }

  private static void invokeCheckDestination(
      Connection connection, long instanceId, long itemRowId, String itemId) throws Exception {
    Class<?> snapshotClass = Class.forName("org.jfzr.economy.SalvageVaultSnapshot");
    Class<?> ticketClass = Class.forName("org.jfzr.economy.SalvageVaultSnapshot$Ticket");
    Constructor<?> ticketCtor = ticketClass.getDeclaredConstructor(
        long.class, long.class, long.class, int.class, FeatureDb.InvRow.class, byte[].class);
    ticketCtor.setAccessible(true);
    var invRow = new FeatureDb.InvRow(
        instanceId, TARGET_SLOT, EQUIP_TAB, itemRowId, itemId, 1, false, null);
    Object ticket = ticketCtor.newInstance(1L, OWNER, TARGET_UID, 0, invRow, new byte[] {1});
    Method checkMethod = snapshotClass.getDeclaredMethod(
        "checkDestination", Connection.class, ticketClass);
    checkMethod.setAccessible(true);
    try {
      checkMethod.invoke(null, connection, ticket);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof Exception cause) {
        throw cause;
      }
      throw e;
    }
  }

  private static Database openSeededDb(Path dbFile, int maxPossessionLimit, boolean withBankTable)
      throws Exception {
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbFile.toString(), SoloBalance.from(props));
    db.applySchema();
    seedTables(db, maxPossessionLimit, withBankTable);
    return db;
  }

  private static void seedTables(Database db, int maxPossessionLimit, boolean withBankTable)
      throws SQLException {
    try (Connection conn = db.open(); Statement sql = conn.createStatement()) {
      sql.execute("INSERT INTO account(id,login,password_hash) VALUES(1,'l134-poss-test','')");
      sql.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) "
          + "VALUES(1,1,0,'PossHero',0,75," + START_GOLD + ")");
      sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
      sql.execute("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE')");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion"
          + "(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_inventory(
            id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,
            item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,
            grade TEXT DEFAULT 'LOW',durability REAL DEFAULT 100,
            stack_count INTEGER DEFAULT 1,equipped INTEGER DEFAULT 0,
            enhance_level INTEGER NOT NULL DEFAULT 0,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,
            expire_time TEXT DEFAULT '',tab INTEGER NOT NULL DEFAULT 0)
          """);
      sql.execute("""
          CREATE TABLE IF NOT EXISTS character_equipment(
            id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER,
            slot TEXT,equip_id INTEGER,instance_id INTEGER)
          """);
      sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo"
          + "(ExpandLevel INT,SlotSize INT,CashInventoryNumber INT,src_file TEXT)");
      sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS ItemInfo(
            row_id INTEGER PRIMARY KEY,Id TEXT,MaxStackCount INTEGER,
            MaxPossessionLimit INTEGER)
          """);
      sql.execute("INSERT INTO ItemInfo VALUES(1,'" + GEAR + "',1," + maxPossessionLimit + ")");
      if (withBankTable) {
        sql.execute("""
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
              is_bound INTEGER NOT NULL DEFAULT 0,
              UNIQUE (owner_id, category, page, slot)
            )
            """);
      }
    }
  }

  private static void insertBankCopy(
      Database db, long ownerId, int category, int page, int slot, int stackCount)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("""
            INSERT INTO p8_bank_item(
              owner_id,category,page,slot,item_row_id,item_id,stack_count,grade,durability)
            VALUES (?,?,?,?,1,?,?,'RARE',100.0)
            """)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, category);
      ps.setInt(3, page);
      ps.setInt(4, slot);
      ps.setString(5, GEAR);
      ps.setInt(6, stackCount);
      ps.executeUpdate();
    }
  }

  private static void insertBagCopy(Database db, long ownerId, int slot, long serial)
      throws SQLException {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("""
            INSERT INTO character_inventory(
              character_id,slot_key,slot_index,item_serial,item_serial_hi,
              item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,expire_time,tab)
            VALUES (?,?,?,?,0,?,1,'RARE',100.0,1,0,0,'',0)
            """)) {
      ps.setLong(1, ownerId);
      ps.setInt(2, slot);
      ps.setInt(3, slot);
      ps.setLong(4, serial);
      ps.setString(5, GEAR);
      ps.executeUpdate();
    }
  }

  private static void exec(Database db, String sql) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql, Object... args) throws SQLException {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "scalar query returned no rows: " + sql);
        return rs.getLong(1);
      }
    }
  }

  @FunctionalInterface
  private interface ThrowingRun {
    void run() throws Exception;
  }

  private static void expectRejected(ThrowingRun action, String expectedSubstring) throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage() != null && expected.getMessage().contains(expectedSubstring),
          "unexpected rejection message: " + expected.getMessage());
      return;
    }
    throw new AssertionError("expected IllegalArgumentException containing: " + expectedSubstring);
  }

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }
}
