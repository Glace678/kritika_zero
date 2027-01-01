// 【模块职责】验证 L067 容量表列兼容守卫在缺表、精简 schema、大小写列名与完整 schema 下的行为，并复现主路径缺列回滚故障。
// 【上游入口与下游输出】直接调用 L067_FallbackTradeStateGuard，并经反射与 P12StockSaveBridge 在隔离 SQLite 上复现主路径。
// 【线程模型与不变量】单线程隔离临时库运行；验证 PRAGMA 探测不破坏外层 BEGIN IMMEDIATE 事务，结束时关闭批处理引擎并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 inventory_tab_map 兼容守卫后，执行 build.py 并运行本类 main 核对全部断言。

package org.jfzr.redteam.fuzz;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.FeatureConfig;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.redteam.guards.L067_FallbackTradeStateGuard;

public final class L067_StockTradeSchemaCompatTest {
  private static final AtomicInteger CHECKS = new AtomicInteger();

  private L067_StockTradeSchemaCompatTest() {}

  public static void main(String[] args) throws Exception {
    verifyNullConnectionRejected();
    verifyMissingTableFallback();
    verifySimplifiedSchemaFallbackAndTransactionSafety();
    verifyFullSchemaExactExpandedCapacity("scope");
    verifyFullSchemaExactExpandedCapacity("SCOPE");
    verifyMainPathSimplifiedSchemaRollbackReproduction();
    System.out.println("PASS L067_StockTradeSchemaCompatTest checks=" + CHECKS.get());
  }

  private static void verifyNullConnectionRejected() {
    expectThrows(
        IllegalArgumentException.class,
        () -> L067_FallbackTradeStateGuard.hasInventoryTabMapScopeColumn(null),
        "hasInventoryTabMapScopeColumn must reject null connection");
    expectThrows(
        IllegalArgumentException.class,
        () -> L067_FallbackTradeStateGuard.resolveTabCapacitySafely(null, 1, 0),
        "resolveTabCapacitySafely must reject null connection");
  }

  private static void verifyMissingTableFallback() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-missing-tabmap-");
    try (Database db = new Database(dir.resolve("missing.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      check(
          !L067_FallbackTradeStateGuard.hasInventoryTabMapScopeColumn(conn),
          "missing inventory_tab_map must report hasScope=false");
      int capacity = L067_FallbackTradeStateGuard.resolveTabCapacitySafely(conn, 1, 0);
      check(
          capacity == InventoryDao.SLOT_COUNT,
          "missing inventory_tab_map must fall back to SLOT_COUNT=" + InventoryDao.SLOT_COUNT);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifySimplifiedSchemaFallbackAndTransactionSafety() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-simplified-tabmap-");
    try (Database db = new Database(dir.resolve("simplified.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      exec(conn, "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      exec(
          conn,
          "INSERT INTO inventory_tab_map VALUES "
              + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB')");
      exec(conn, "CREATE TABLE tx_probe (id INTEGER PRIMARY KEY)");

      check(
          !L067_FallbackTradeStateGuard.hasInventoryTabMapScopeColumn(conn),
          "simplified inventory_tab_map without scope must report hasScope=false");
      int capacity = L067_FallbackTradeStateGuard.resolveTabCapacitySafely(conn, 1, 0);
      check(
          capacity == InventoryDao.SLOT_COUNT,
          "simplified schema must fall back to SLOT_COUNT without throwing SQLiteException");

      exec(conn, "BEGIN IMMEDIATE");
      exec(conn, "INSERT INTO tx_probe VALUES (1)");
      check(
          !L067_FallbackTradeStateGuard.hasInventoryTabMapScopeColumn(conn),
          "probe inside BEGIN IMMEDIATE must still report false");
      check(
          L067_FallbackTradeStateGuard.resolveTabCapacitySafely(conn, 1, 0)
              == InventoryDao.SLOT_COUNT,
          "resolveTabCapacitySafely inside BEGIN IMMEDIATE must return SLOT_COUNT");
      exec(conn, "INSERT INTO tx_probe VALUES (2)");
      exec(conn, "ROLLBACK");
      check(
          queryLong(conn, "SELECT COUNT(*) FROM tx_probe") == 0L,
          "outer BEGIN IMMEDIATE rollback must undo both writes cleanly");
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyFullSchemaExactExpandedCapacity(String scopeColumnName)
      throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-full-tabmap-");
    try (Database db = new Database(dir.resolve("full.db").toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      createFullCapacitySchema(conn, scopeColumnName);
      check(
          L067_FallbackTradeStateGuard.hasInventoryTabMapScopeColumn(conn),
          "full schema with column '" + scopeColumnName + "' must report hasScope=true");

      int roleCapacity = L067_FallbackTradeStateGuard.resolveTabCapacitySafely(conn, 1, 0);
      check(
          roleCapacity == 56,
          "ROLE tab with paid_expand_level=1001 must return expanded capacity 56, got "
              + roleCapacity);

      int accountCapacity = L067_FallbackTradeStateGuard.resolveTabCapacitySafely(conn, 1, 4);
      check(
          accountCapacity == FeatureConfig.INVENTORY_CAP,
          "ACCOUNT tab must return FeatureConfig.INVENTORY_CAP="
              + FeatureConfig.INVENTORY_CAP
              + ", got "
              + accountCapacity);

      exec(conn, "BEGIN IMMEDIATE");
      int inTxCapacity = L067_FallbackTradeStateGuard.resolveTabCapacitySafely(conn, 1, 0);
      check(inTxCapacity == 56, "full schema probe inside BEGIN IMMEDIATE must preserve tx");
      exec(conn, "COMMIT");
    } finally {
      deleteTree(dir);
    }
  }

  private static void createFullCapacitySchema(Connection conn, String scopeColumnName)
      throws SQLException {
    exec(
        conn,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, level INTEGER DEFAULT 1)");
    exec(conn, "INSERT INTO game_character VALUES (1, 'Alice', 60)");
    exec(
        conn,
        "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT, "
            + scopeColumnName
            + " TEXT)");
    exec(
        conn,
        "INSERT INTO inventory_tab_map VALUES "
            + "(0,'EQUIPMENT_TAB','ROLE'),(4,'AVATAR_TAB','ACCOUNT')");
    exec(
        conn,
        "CREATE TABLE character_inventory_expansion "
            + "(character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
    exec(conn, "INSERT INTO character_inventory_expansion VALUES (1, 1001)");
    exec(
        conn,
        "CREATE TABLE InventoryExtendLevelInfo "
            + "(src_file TEXT, ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER)");
    exec(
        conn,
        "INSERT INTO InventoryExtendLevelInfo VALUES "
            + "('GeneralInfo_CN.xml', 1, 32, 0),"
            + "('GeneralInfo_CN.xml', 1, 56, 1)");
  }

  private static void verifyMainPathSimplifiedSchemaRollbackReproduction() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l067-mainpath-repro-");
    try (Database db = new Database(dir.resolve("repro.db").toString(), SoloBalance.VANILLA)) {
      try {
        seedPhaseDSimplifiedTradeSchema(db);
        try (Connection conn = db.open()) {
          Throwable thrown = invokeStockResolveTabCapacity(conn, 1, 0);
          check(
              thrown instanceof SQLException && containsScopeColumnError(thrown),
              "main-path StockInventoryTransactions.resolveTabCapacityInTx must reproduce "
                  + "'no such column: scope', got: "
                  + thrown);
        }
        reproduceFallbackBilateralTradeRollback(db);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      deleteTree(dir);
    }
  }

  private static void reproduceFallbackBilateralTradeRollback(Database db) throws Exception {
    P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    String tradeId = "l067-repro-scope-rollback";
    var before =
        new P12SocialService.TradeEscrowState(
            tradeId, 1, 2, "Bob", 300L, 200L, 100L, 40L, Set.of(1001L), Set.of(2001L), "LOCKED");
    var after =
        new P12SocialService.TradeEscrowState(
            tradeId, 1, 2, "Bob", 100L, 40L, 300L, 200L, Set.of(2001L), Set.of(1001L), "COMMITTED");
    dao.upsertTradeEscrow(tradeId, 1, 2, 300L, 100L, 200L, 40L, "1001", "2001", "LOCKED");

    Throwable commitError = null;
    try {
      P12StockSaveBridge.commitBilateralTradeAtomic(dao, before, after, "2001", "1001");
    } catch (Throwable failure) {
      commitError = failure;
    }
    check(
        commitError != null && containsScopeColumnError(commitError),
        "main-path commitBilateralTradeAtomic on simplified schema must fail with "
            + "'no such column: scope', got: "
            + commitError);
    try (Connection conn = db.open()) {
      check(
          queryLong(conn, "SELECT character_id FROM character_inventory WHERE item_serial=1001")
              == 1L,
          "rollback must keep item 1001 owned by Alice");
      check(
          queryLong(conn, "SELECT character_id FROM character_inventory WHERE item_serial=2001")
              == 2L,
          "rollback must keep item 2001 owned by Bob");
      check(
          queryLong(conn, "SELECT gold FROM game_character WHERE id=1") == 5000L,
          "rollback must preserve Alice gold");
      check(
          queryLong(conn, "SELECT gold FROM game_character WHERE id=2") == 5000L,
          "rollback must preserve Bob gold");
    }
  }

  private static void seedPhaseDSimplifiedTradeSchema(Database db) throws Exception {
    try (Connection conn = db.open()) {
      exec(
          conn,
          "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, "
              + "dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT, updated_at TEXT)");
      exec(conn, "CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      exec(
          conn,
          "INSERT INTO inventory_tab_map VALUES "
              + "(0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB')");
      exec(
          conn,
          "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + "character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, "
              + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, "
              + "durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, "
              + "enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      exec(
          conn,
          "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, "
              + "InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, "
              + "Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, "
              + "MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      exec(
          conn,
          "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
              + "(1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60)");
      exec(
          conn,
          "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,"
              + "MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,"
              + "'RARE',1)");
      exec(
          conn,
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
              + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,"
              + "enhance_level) VALUES "
              + "(1,21346,0,1001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0),"
              + "(2,21346,0,2001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,0,0)");
    }
  }

  private static Throwable invokeStockResolveTabCapacity(Connection conn, int charId, int tab)
      throws Exception {
    Class<?> clazz = Class.forName("org.jfzr.feature.StockInventoryTransactions");
    Method method =
        clazz.getDeclaredMethod("resolveTabCapacityInTx", Connection.class, int.class, int.class);
    method.setAccessible(true);
    try {
      method.invoke(null, conn, charId, tab);
      return null;
    } catch (InvocationTargetException wrapped) {
      return wrapped.getCause();
    }
  }

  private static boolean containsScopeColumnError(Throwable error) {
    Throwable cursor = error;
    while (cursor != null) {
      String message = cursor.getMessage();
      if (message != null && message.toLowerCase().contains("no such column: scope")) {
        return true;
      }
      cursor = cursor.getCause();
    }
    return false;
  }

  private static void exec(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement();
        var rows = st.executeQuery(sql)) {
      return rows.next() ? rows.getLong(1) : 0L;
    }
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectThrows(
      Class<? extends Throwable> expected, ThrowingAction action, String context) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (expected.isInstance(thrown)) {
        CHECKS.incrementAndGet();
        return;
      }
      throw new AssertionError(context + " threw unexpected " + thrown.getClass().getName(), thrown);
    }
    throw new AssertionError(context + " expected " + expected.getSimpleName() + " but succeeded");
  }

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    CHECKS.incrementAndGet();
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      var paths = walk.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path path : paths) {
        Files.deleteIfExists(path);
      }
    }
  }
}
