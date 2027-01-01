/* 【模块职责】校验 StockInventoryTransactions 与 L082_JewelUpgradeGuard 私有 UID 分配器跨托管表 ItemSerial 碰撞契约，并对比权威 InventorySerialAllocator。
 * 【上游入口与下游输出】独立 main 入口驱动隔离 SQLite、Database.applySchema()、InventorySerialAllocator 与 L123InvariantSentinel，输出结构化诊断并按模式退出。
 * 【线程模型与不变量】每次用例使用独立临时 SQLite 库并在 finally 完整清理；默认哨兵模式验证文档化碰撞基线，-Dl123.strict.stock.uid=true 门禁要求零碰撞与零违规。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅作零冲突契约测试；生产分配器迁移至 InventorySerialAllocator.nextLowSerial 后以 -Dl123.strict.stock.uid=true 验收退出码 0。
 */

package org.jfzr.contract;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.balance.SoloBalance;
import org.jfzr.contract.L123InvariantSentinel.Report;
import org.jfzr.contract.L123InvariantSentinel.Violation;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventorySerialAllocator;
import org.jfzr.feature.WriteTxn;
import org.jfzr.util.SlotKey;

public final class L123StockUidAllocatorCollisionContractTest {
  private static final String STRICT_PROP = "l123.strict.stock.uid";
  private static final String STOCK_TX_CLASS = "org.jfzr.feature.StockInventoryTransactions";
  private static final String JEWEL_GUARD_CLASS = "org.jfzr.redteam.guards.L082_JewelUpgradeGuard";
  private static final long ACCOUNT_ID = 1L;
  private static final long CHAR_ID = 1001L;
  private static final long SALVAGE_SERIAL = 1L;
  private static final long MERCHANT_SALE_SERIAL = 2L;
  private static final long SAFE_SERIAL_FLOOR = 3L;

  private record AllocatorProbeResult(
      String allocatorName,
      long firstSerial,
      long secondSerial,
      boolean salvageCollision,
      boolean merchantSaleCollision,
      boolean sentinelSalvageDuplicate,
      boolean sentinelMerchantDuplicate,
      Report sentinelReport) {}

  private L123StockUidAllocatorCollisionContractTest() {}

  public static void main(String[] args) throws Exception {
    boolean strictMode = Boolean.getBoolean(STRICT_PROP);
    Path workDir = Files.createTempDirectory("l123-stock-uid-collision-");
    try {
      long authSerial = verifyAuthoritativeAllocator(workDir.resolve("authoritative.db"));
      AllocatorProbeResult stockResult =
          probePrivateAllocator(
              workDir.resolve("stock-tx.db"), "StockInventoryTransactions", STOCK_TX_CLASS);
      AllocatorProbeResult jewelResult =
          probePrivateAllocator(
              workDir.resolve("jewel-guard.db"), "L082_JewelUpgradeGuard", JEWEL_GUARD_CLASS);

      printDiagnostics(strictMode, authSerial, stockResult, jewelResult);
      if (strictMode) {
        assertStrictGate(stockResult, jewelResult);
      } else {
        assertDefaultSentinel(stockResult, jewelResult);
      }
      System.out.printf(
          "PASS L123StockUidAllocatorCollisionContractTest mode=%s authSerial=%d%n",
          strictMode ? "STRICT" : "SENTINEL", authSerial);
    } finally {
      cleanupDirectory(workDir);
    }
  }

  private static long verifyAuthoritativeAllocator(Path dbPath) throws Exception {
    try (Database db = openBaselineDb(dbPath)) {
      Report baseline = L123InvariantSentinel.assertAll(db);
      require(
          baseline.activeSerialCount() == 2,
          "Expected 2 baseline escrow serials, got " + baseline.activeSerialCount());

      long allocated;
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        allocated = InventorySerialAllocator.nextLowSerial(conn);
        insertInventoryRow(conn, 0, allocated, "EQ_Auth_Check_01", 301);
        tx.commit();
      }

      require(
          allocated >= SAFE_SERIAL_FLOOR,
          "InventorySerialAllocator.nextLowSerial must be >= 3, got " + allocated);
      Report postGrant = L123InvariantSentinel.assertAll(db);
      require(postGrant.ok(), "Authoritative allocator caused sentinel violations");
      return allocated;
    }
  }

  private static AllocatorProbeResult probePrivateAllocator(
      Path dbPath, String label, String className) throws Exception {
    Class<?> targetClass = Class.forName(className);
    Method allocMethod = targetClass.getDeclaredMethod("allocateInventoryUidInTx", Connection.class);
    allocMethod.setAccessible(true);
    resetUidSequenceIfPresent(targetClass);

    try (Database db = openBaselineDb(dbPath)) {
      long firstSerial;
      long secondSerial;
      try (Connection conn = db.open();
          WriteTxn tx = new WriteTxn(conn)) {
        firstSerial = invokeAllocate(allocMethod, conn);
        insertInventoryRow(conn, 0, firstSerial, "EQ_Probe_First", 401);
        secondSerial = invokeAllocate(allocMethod, conn);
        insertInventoryRow(conn, 1, secondSerial, "EQ_Probe_Second", 402);
        tx.commit();
      }

      Report report = L123InvariantSentinel.inspect(db);
      boolean salvageCollision = firstSerial == SALVAGE_SERIAL || secondSerial == SALVAGE_SERIAL;
      boolean merchantCollision =
          firstSerial == MERCHANT_SALE_SERIAL || secondSerial == MERCHANT_SALE_SERIAL;
      boolean sentinelSalvageDup =
          hasDuplicateViolation(report.violations(), "p14_salvage_recovery", SALVAGE_SERIAL);
      boolean sentinelMerchantDup =
          hasDuplicateViolation(report.violations(), "track2_merchant_sale", MERCHANT_SALE_SERIAL);
      return new AllocatorProbeResult(
          label,
          firstSerial,
          secondSerial,
          salvageCollision,
          merchantCollision,
          sentinelSalvageDup,
          sentinelMerchantDup,
          report);
    }
  }

  private static void printDiagnostics(
      boolean strictMode,
      long authSerial,
      AllocatorProbeResult stock,
      AllocatorProbeResult jewel) {
    boolean anySalvage = stock.salvageCollision() || jewel.salvageCollision();
    boolean anyMerchant = stock.merchantSaleCollision() || jewel.merchantSaleCollision();
    System.out.printf("MODE=%s%n", strictMode ? "STRICT" : "SENTINEL");
    System.out.printf("AUTHORITATIVE_NEXT_LOW_SERIAL=%d%n", authSerial);
    System.out.printf("SALVAGE_COLLISION=%s%n", anySalvage);
    System.out.printf("MERCHANT_SALE_COLLISION=%s%n", anyMerchant);
    printSingleProbe(stock);
    printSingleProbe(jewel);
  }

  private static void printSingleProbe(AllocatorProbeResult res) {
    System.out.printf(
        "PROBE allocator=%s first=%d second=%d salvageCollision=%s merchantSaleCollision=%s"
            + " sentinelViolations=%d%n",
        res.allocatorName(),
        res.firstSerial(),
        res.secondSerial(),
        res.salvageCollision(),
        res.merchantSaleCollision(),
        res.sentinelReport().violations().size());
    for (Violation violation : res.sentinelReport().violations()) {
      System.out.println("  VIOLATION " + violation.format());
    }
  }

  private static void assertDefaultSentinel(
      AllocatorProbeResult stock, AllocatorProbeResult jewel) {
    assertDocumentedCollision(stock);
    assertDocumentedCollision(jewel);
  }

  private static void assertDocumentedCollision(AllocatorProbeResult res) {
    String prefix = res.allocatorName() + " [SENTINEL]: ";
    require(
        res.salvageCollision(),
        prefix + "expected documented collision with p14_salvage_recovery(serial=1), got first="
            + res.firstSerial() + ", second=" + res.secondSerial());
    require(
        res.merchantSaleCollision(),
        prefix + "expected documented collision with track2_merchant_sale(serial=2), got first="
            + res.firstSerial() + ", second=" + res.secondSerial());
    require(
        res.sentinelSalvageDuplicate(),
        prefix + "L123InvariantSentinel must report DUPLICATE_ITEM_SERIAL vs p14_salvage_recovery");
    require(
        res.sentinelMerchantDuplicate(),
        prefix + "L123InvariantSentinel must report DUPLICATE_ITEM_SERIAL vs track2_merchant_sale");
  }

  private static void assertStrictGate(
      AllocatorProbeResult stock, AllocatorProbeResult jewel) {
    assertZeroCollision(stock);
    assertZeroCollision(jewel);
  }

  private static void assertZeroCollision(AllocatorProbeResult res) {
    String prefix = res.allocatorName() + " [STRICT]: ";
    require(
        res.firstSerial() >= SAFE_SERIAL_FLOOR && res.secondSerial() >= SAFE_SERIAL_FLOOR,
        prefix + "allocated serials must both be >= 3 (SALVAGE_COLLISION="
            + res.salvageCollision() + ", MERCHANT_SALE_COLLISION=" + res.merchantSaleCollision()
            + "), got first=" + res.firstSerial() + ", second=" + res.secondSerial());
    require(
        !res.salvageCollision() && !res.merchantSaleCollision(),
        prefix + "cross-table serial collision detected (SALVAGE_COLLISION="
            + res.salvageCollision() + ", MERCHANT_SALE_COLLISION="
            + res.merchantSaleCollision() + ")");
    require(
        res.sentinelReport().ok(),
        prefix + "L123InvariantSentinel reported "
            + res.sentinelReport().violations().size() + " violation(s)");
  }

  private static boolean hasDuplicateViolation(
      List<Violation> violations, String expectedTable, long expectedLowSerial) {
    String serialToken = "(hi=0,lo=" + expectedLowSerial + ")";
    for (Violation violation : violations) {
      if ("DUPLICATE_ITEM_SERIAL".equals(violation.kind())
          && violation.table().contains(expectedTable)
          && violation.detail().contains(serialToken)) {
        return true;
      }
    }
    return false;
  }

  private static Database openBaselineDb(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    db.applySchema();
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      ensureInventoryAndSalvageTables(conn);
      InventorySerialAllocator.ensureSchema(conn);
      seedBaselineData(conn);
      tx.commit();
    }
    return db;
  }

  private static void ensureInventoryAndSalvageTables(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,character_id INTEGER NOT NULL,"
              + "slot_key INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
              + "item_serial INTEGER NOT NULL,item_serial_hi INTEGER DEFAULT 0,"
              + "item_id TEXT NOT NULL,item_row_id INTEGER DEFAULT 0,grade TEXT DEFAULT 'LOW',"
              + "durability REAL DEFAULT 100,stack_count INTEGER DEFAULT 1,"
              + "equipped INTEGER DEFAULT 0,enhance_level INTEGER NOT NULL DEFAULT 0,"
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP,option_choice TEXT,"
              + "expire_time TEXT,tab INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_salvage_recovery("
              + "ticket INTEGER PRIMARY KEY AUTOINCREMENT,uid INTEGER NOT NULL UNIQUE,"
              + "fee INTEGER NOT NULL CHECK(fee>=0),native_bytes BLOB NOT NULL "
              + "CHECK(length(native_bytes) BETWEEN 1 AND 16384),id INTEGER NOT NULL UNIQUE,"
              + "character_id INTEGER NOT NULL,slot_key INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,item_serial INTEGER NOT NULL,"
              + "item_serial_hi INTEGER,item_id TEXT NOT NULL,item_row_id INTEGER NOT NULL,"
              + "grade TEXT,durability REAL,stack_count INTEGER NOT NULL CHECK(stack_count=1),"
              + "equipped INTEGER NOT NULL CHECK(equipped=0),enhance_level INTEGER NOT NULL,"
              + "created_at TEXT,option_choice TEXT,expire_time TEXT,tab INTEGER NOT NULL) STRICT");
    }
  }

  private static void seedBaselineData(Connection conn) throws SQLException {
    exec(
        conn,
        "INSERT INTO account(id,login,cash_point) VALUES(?,'l123_uid_probe',1000)",
        ACCOUNT_ID);
    exec(
        conn,
        "INSERT INTO game_character(id,account_id,slot_index,name,gold,dia) "
            + "VALUES(?,?,0,'L123Hero',50000,100)",
        CHAR_ID,
        ACCOUNT_ID);
    exec(
        conn,
        "INSERT INTO p14_salvage_recovery(uid,fee,native_bytes,id,character_id,slot_key,"
            + "slot_index,item_serial,item_serial_hi,item_id,item_row_id,grade,durability,"
            + "stack_count,equipped,enhance_level,tab) "
            + "VALUES(?,1000,X'0102',50001,?,?,0,?,0,'EQ_Salvage_01',102,'RARE',100.0,1,0,0,0)",
        SALVAGE_SERIAL,
        CHAR_ID,
        SlotKey.of(0),
        SALVAGE_SERIAL);
    exec(
        conn,
        "INSERT INTO track2_merchant_sale(owner,vendor,sold_for,original_instance,was_full,"
            + "original_tab,original_slot,item_id,item_row_id,serial_lo,serial_hi,grade,"
            + "durability,enhance_level,amount) "
            + "VALUES(?,'VendorTown',2500,2,1,0,1,'EQ_Rebuy_01',101,?,0,'RARE',100.0,1,1)",
        CHAR_ID,
        MERCHANT_SALE_SERIAL);
  }

  private static void insertInventoryRow(
      Connection conn, int slotIndex, long serialLo, String itemId, int itemRowId)
      throws SQLException {
    exec(
        conn,
        "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,enhance_level,tab) "
            + "VALUES(?,?,?,?,0,?,?,'RARE',100.0,1,0,0)",
        CHAR_ID,
        SlotKey.of(slotIndex),
        slotIndex,
        serialLo,
        itemId,
        itemRowId);
  }

  private static long invokeAllocate(Method allocMethod, Connection conn) throws Exception {
    Object result = allocMethod.invoke(null, conn);
    require(result instanceof Long, "allocateInventoryUidInTx must return long");
    return (Long) result;
  }

  private static boolean resetUidSequenceIfPresent(Class<?> targetClass)
      throws IllegalAccessException {
    for (Field field : targetClass.getDeclaredFields()) {
      if ("UID_SEQUENCE".equals(field.getName())) {
        field.setAccessible(true);
        Object value = field.get(null);
        if (value instanceof AtomicLong seq) {
          seq.set(0L);
          return true;
        }
      }
    }
    return false;
  }

  private static void exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void cleanupDirectory(Path dir) {
    try (var stream = Files.walk(dir)) {
      stream
          .sorted((a, b) -> b.compareTo(a))
          .forEach(L123StockUidAllocatorCollisionContractTest::deleteQuietly);
    } catch (Exception ex) {
      System.err.println("cleanup warning: " + ex.getMessage());
    }
  }

  private static void deleteQuietly(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (Exception ex) {
      System.err.println("delete warning: " + path + ": " + ex.getMessage());
    }
  }
}
