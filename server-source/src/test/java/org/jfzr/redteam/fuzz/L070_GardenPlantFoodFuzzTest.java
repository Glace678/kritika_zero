// 【模块职责】隔离 SQLite 边界回归压测套件，验证 L070_GardenPlantFoodGuard 拦截过期肥料并放行永久及未过期肥料。
// 【上游入口与下游输出】通过 JDK 21 直接运行 main；依赖 L070_GardenPlantFoodGuard 与 sqlite-jdbc 内存库，不改动存量数据。
// 【线程模型与不变量】单线程按用例独立建库，互不污染；断言失败即抛出 AssertionError 并返回非零退出码。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增肥料有效期边界用例时保持每方法不超过 50 行，运行 javac/java 验证退出码 0。
package org.jfzr.redteam.fuzz;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.jfzr.redteam.guards.L070_GardenPlantFoodGuard;
import org.jfzr.redteam.guards.L070_GardenPlantFoodGuard.PlantFoodRow;

public final class L070_GardenPlantFoodFuzzTest {
  private static final long OWNER = 10001L;
  private static final int TAB = 2;
  private static final long FIXED_NOW = 1_767_225_600L; // 2026-01-01T00:00:00Z
  private static final DateTimeFormatter SQLITE_UTC =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

  private record TraceSpec(int tab, int slot, int count) {}

  private L070_GardenPlantFoodFuzzTest() {}

  public static void main(String[] args) throws Exception {
    testExpiredPlantFoodRejected();
    testExactBoundarySecondRejected();
    testMalformedExpireTimeRejected();
    testPermanentPlantFoodAllowed();
    testFutureTimedPlantFoodAllowed();
    testWallClockNowMode();
    testLegacySchemaWithoutExpireColumn();
    testMultiTraceRollbackOnExpiredTrace();
    testSameSlotMultiTraceAndBounds();
    testNegativeSlotCoexistencePrefersPositiveSlot();
    testNegativeSlotOnlyAndInsufficientPositiveStackRejected();
    testMinimalSchemaWithoutSlotIndexDegradesGracefully();
    System.out.println("PASS: L070_GardenPlantFoodFuzzTest (12/12 boundary suites passed)");
  }

  private static void testExpiredPlantFoodRejected() throws Exception {
    try (Connection conn = openDb(true)) {
      insertItem(conn, 0, "Item_Plant_Food_Small", 5, 0, fmt(FIXED_NOW - 60L));
      insertItem(conn, 1, "Item_Plant_Food_Medium", 3, 0, fmt(FIXED_NOW - 1L));
      insertItem(conn, 2, "Item_Plant_Food_Event", 2, 0, "2020-01-01 00:00:00");

      assertNull(
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 0, 1, FIXED_NOW),
          "past -60s plant food must be rejected");
      assertNull(
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 1, 1, FIXED_NOW),
          "past -1s plant food must be rejected");
      assertNull(
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 2, 1, FIXED_NOW),
          "2020 expired plant food must be rejected");
      assertThrowsIllegalArg(
          () ->
              L070_GardenPlantFoodGuard.consumeValidPlantFoodAtSlot(
                  conn, OWNER, TAB, 0, 1, FIXED_NOW),
          "consuming expired plant food must throw");
      assertEq(5, queryStack(conn, 0), "expired row stack must remain untouched");
    }
  }

  private static void testExactBoundarySecondRejected() throws Exception {
    try (Connection conn = openDb(true)) {
      insertItem(conn, 3, "Item_Plant_Food_Boundary", 4, 0, fmt(FIXED_NOW));
      PlantFoodRow row =
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 3, 1, FIXED_NOW);
      assertNull(row, "expire_time == nowEpochSeconds must be rejected");
      assertThrowsIllegalArg(
          () ->
              L070_GardenPlantFoodGuard.consumeValidPlantFoodAtSlot(
                  conn, OWNER, TAB, 3, 1, FIXED_NOW),
          "consuming at exact expiry second must throw");
      assertEq(4, queryStack(conn, 3), "boundary expired row must remain untouched");
    }
  }

  private static void testMalformedExpireTimeRejected() throws Exception {
    try (Connection conn = openDb(true)) {
      insertItem(conn, 4, "Item_Plant_Food_BadDate", 2, 0, "not-a-valid-timestamp");
      PlantFoodRow row =
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 4, 1, FIXED_NOW);
      assertNull(row, "unparseable non-empty expire_time must be rejected");
    }
  }

  private static void testPermanentPlantFoodAllowed() throws Exception {
    try (Connection conn = openDb(true)) {
      insertItem(conn, 10, "Item_Plant_Food_Null", 3, 0, null);
      insertItem(conn, 11, "Item_Plant_Food_Empty", 2, 0, "");
      insertItem(conn, 12, "Item_Plant_Food_Spaces", 1, 0, "   ");

      PlantFoodRow r10 =
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 10, 2, FIXED_NOW);
      assertNotNull(r10, "NULL expire_time permanent plant food must be allowed");
      L070_GardenPlantFoodGuard.consumeValidPlantFoodAtSlot(conn, OWNER, TAB, 10, 2, FIXED_NOW);
      assertEq(1, queryStack(conn, 10), "partial stack deduction must update stack_count");

      L070_GardenPlantFoodGuard.consumeValidPlantFoodAtSlot(conn, OWNER, TAB, 11, 2, FIXED_NOW);
      assertEq(0, queryStack(conn, 11), "exact stack deduction must delete row");

      L070_GardenPlantFoodGuard.consumeValidPlantFoodAtSlot(conn, OWNER, TAB, 12, 1, FIXED_NOW);
      assertEq(0, queryStack(conn, 12), "whitespace expire_time permanent row must be allowed");
    }
  }

  private static void testFutureTimedPlantFoodAllowed() throws Exception {
    try (Connection conn = openDb(true)) {
      insertItem(conn, 20, "Item_Plant_Food_NextSec", 3, 0, fmt(FIXED_NOW + 1L));
      insertItem(conn, 21, "Item_Plant_Food_OneHour", 4, 0, fmt(FIXED_NOW + 3600L));

      PlantFoodRow nextSec =
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 20, 1, FIXED_NOW);
      assertNotNull(nextSec, "now + 1s plant food must be allowed");
      L070_GardenPlantFoodGuard.consumeValidPlantFoodAtSlot(conn, OWNER, TAB, 20, 1, FIXED_NOW);
      assertEq(2, queryStack(conn, 20), "now + 1s stack must decrease from 3 to 2");

      L070_GardenPlantFoodGuard.consumeValidPlantFoodAtSlot(conn, OWNER, TAB, 21, 4, FIXED_NOW);
      assertEq(0, queryStack(conn, 21), "now + 3600s full stack must be deleted");
    }
  }

  private static void testWallClockNowMode() throws Exception {
    try (Connection conn = openDb(true)) {
      String sql = L070_GardenPlantFoodGuard.buildUnexpiredPlantFoodQuery(conn, false);
      assertTrue(sql.contains("julianday('now')"), "useEpochNow=false must use julianday('now')");

      insertItem(conn, 30, "Item_Plant_Food_Old", 2, 0, "2010-01-01 00:00:00");
      insertItem(conn, 31, "Item_Plant_Food_FarFuture", 2, 0, "2099-12-31 23:59:59");

      assertNull(
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 30, 1, 0L),
          "2010 expired item must be rejected under julianday('now')");
      assertNotNull(
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 31, 1, 0L),
          "2099 unexpired item must be allowed under julianday('now')");
    }
  }

  private static void testLegacySchemaWithoutExpireColumn() throws Exception {
    try (Connection conn = openDb(false)) {
      assertTrue(
          !L070_GardenPlantFoodGuard.hasExpireTimeColumn(conn),
          "legacy table must report expire_time absent");
      String sql = L070_GardenPlantFoodGuard.buildUnexpiredPlantFoodQuery(conn, true);
      assertTrue(!sql.contains("expire_time"), "legacy query must omit expire_time predicate");

      insertLegacyItem(conn, 40, "Item_Plant_Food_Legacy", 5, 0);
      PlantFoodRow row =
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 40, 2, FIXED_NOW);
      assertNotNull(row, "legacy schema without expire_time must degrade gracefully");
      L070_GardenPlantFoodGuard.consumeValidPlantFoodAtSlot(conn, OWNER, TAB, 40, 2, FIXED_NOW);
      assertEq(3, queryStack(conn, 40), "legacy deduction must still update stack_count");
    }
  }

  private static void testMultiTraceRollbackOnExpiredTrace() throws Exception {
    try (Connection conn = openDb(true)) {
      long initialReady = FIXED_NOW + 600L;
      insertGardenCrop(conn, 0, initialReady);
      insertItem(conn, 50, "Item_Plant_Food_Perm", 5, 0, null);
      insertItem(conn, 51, "Item_Plant_Food_Expired", 5, 0, fmt(FIXED_NOW - 10L));

      List<TraceSpec> mixed = List.of(new TraceSpec(TAB, 50, 2), new TraceSpec(TAB, 51, 1));
      assertThrowsIllegalArg(
          () -> runAccelerateTx(conn, 0, mixed, FIXED_NOW),
          "mixed valid+expired traces must abort transaction");
      assertEq(5, queryStack(conn, 50), "trace 1 valid stack must be rolled back");
      assertEq(5, queryStack(conn, 51), "trace 2 expired stack must remain unchanged");
      assertEq(initialReady, queryGardenReady(conn, 0), "p9_garden.ready must be rolled back");
    }
  }

  private static void testSameSlotMultiTraceAndBounds() throws Exception {
    try (Connection conn = openDb(true)) {
      long initialReady = FIXED_NOW + 600L;
      insertGardenCrop(conn, 0, initialReady);
      insertItem(conn, 60, "Item_Plant_Food_Valid", 3, 0, fmt(FIXED_NOW + 120L));
      insertItem(conn, 61, "Item_Plant_Food_Equipped", 5, 1, null);
      insertItem(conn, 62, "Item_Normal_Potion", 5, 0, null);

      List<TraceSpec> replayOverflow =
          List.of(new TraceSpec(TAB, 60, 2), new TraceSpec(TAB, 60, 2));
      assertThrowsIllegalArg(
          () -> runAccelerateTx(conn, 0, replayOverflow, FIXED_NOW),
          "same-slot replay exceeding stack must roll back");
      assertEq(3, queryStack(conn, 60), "same-slot replay rollback must preserve stack");

      List<TraceSpec> validSameSlot =
          List.of(new TraceSpec(TAB, 60, 1), new TraceSpec(TAB, 60, 2));
      int consumed = runAccelerateTx(conn, 0, validSameSlot, FIXED_NOW);
      assertEq(3, consumed, "valid same-slot split traces must consume 3");
      assertEq(0, queryStack(conn, 60), "full stack across split traces must be deleted");
      assertEq(initialReady - 45L, queryGardenReady(conn, 0), "ready must decrease by 45s");

      assertNull(
          L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 61, 1, FIXED_NOW),
          "equipped=1 item must never be selected");
      assertThrowsIllegalArg(
          () ->
              L070_GardenPlantFoodGuard.consumeValidPlantFoodAtSlot(
                  conn, OWNER, TAB, 62, 1, FIXED_NOW),
          "non-plantfood item must be rejected");
      assertThrowsIllegalArg(
          () ->
              L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 4096, 1, FIXED_NOW),
          "slot_index >= 4096 must be rejected");
      assertThrowsIllegalArg(
          () -> L070_GardenPlantFoodGuard.findValidPlantFoodRow(conn, OWNER, TAB, 0, 101, FIXED_NOW),
          "count > 100 must be rejected");
    }
  }

  private static void testNegativeSlotCoexistencePrefersPositiveSlot() throws Exception {
    try (Connection conn = openDb(true)) {
      String itemId = "Item_Homestead_Ticket";
      insertItem(conn, -1, itemId, 5, 0, null);
      insertItem(conn, 0, itemId, 5, 1, null);
      insertItem(conn, 1, itemId, 5, 0, fmt(FIXED_NOW - 10L));
      insertItem(conn, 2, itemId, 5, 0, fmt(FIXED_NOW + 600L));
      insertItem(conn, 5, itemId, 5, 0, null);

      long slot2RowId = queryRowId(conn, 2);
      String sql = L070_GardenPlantFoodGuard.buildConsumableByItemIdQuery(conn, TAB, true);
      assertTrue(sql.contains("AND slot_index>=0"), "query must enforce slot_index>=0");
      assertTrue(
          sql.endsWith("ORDER BY slot_index,rowid LIMIT 1"),
          "query must sort by slot_index,rowid LIMIT 1");

      PlantFoodRow row =
          L070_GardenPlantFoodGuard.findConsumableRowByItemId(conn, OWNER, itemId, 3, TAB, FIXED_NOW);
      assertNotNull(row, "valid slot_index=2 row must be selected");
      assertEq(slot2RowId, row.rowId(), "must hit slot_index=2 row, never slot_index=-1");
      assertEq(5, row.stackCount(), "selected slot_index=2 row stack must be 5");

      boolean consumed =
          L070_GardenPlantFoodGuard.consumeConsumableByItemId(conn, OWNER, itemId, 3, TAB, FIXED_NOW);
      assertTrue(consumed, "consumeConsumableByItemId must succeed on slot_index=2");
      assertEq(5, queryStack(conn, -1), "negative slot_index=-1 must remain untouched");
      assertEq(2, queryStack(conn, 2), "normal slot_index=2 must be deducted from 5 to 2");
      assertEq(5, queryStack(conn, 5), "higher slot_index=5 must remain untouched");
    }
  }

  private static void testNegativeSlotOnlyAndInsufficientPositiveStackRejected() throws Exception {
    try (Connection conn = openDb(true)) {
      String itemId = "Item_Plant_Food_System";
      insertItem(conn, -1, itemId, 5, 0, null);

      PlantFoodRow onlyNeg =
          L070_GardenPlantFoodGuard.findConsumableRowByItemId(conn, OWNER, itemId, 1, -1, FIXED_NOW);
      assertNull(onlyNeg, "negative-slot-only inventory must return null");
      assertTrue(
          !L070_GardenPlantFoodGuard.consumeConsumableByItemId(conn, OWNER, itemId, 1, -1, FIXED_NOW),
          "consume must reject negative-slot-only inventory");
      assertEq(5, queryStack(conn, -1), "negative slot stack must remain untouched");

      insertItem(conn, 2, itemId, 2, 0, null);
      PlantFoodRow insufficientPos =
          L070_GardenPlantFoodGuard.findConsumableRowByItemId(conn, OWNER, itemId, 5, -1, FIXED_NOW);
      assertNull(
          insufficientPos,
          "insufficient positive stack must not fall back to sufficient negative slot");
      assertTrue(
          !L070_GardenPlantFoodGuard.consumeConsumableByItemId(conn, OWNER, itemId, 5, -1, FIXED_NOW),
          "consume must return false when only negative slot has enough stack");
      assertEq(5, queryStack(conn, -1), "negative slot must remain 5");
      assertEq(2, queryStack(conn, 2), "positive slot must remain 2");
    }
  }

  private static void testMinimalSchemaWithoutSlotIndexDegradesGracefully() throws Exception {
    try (Connection conn = openMinimalDbWithoutSlotIndex()) {
      String itemId = "Item_Minimal_Ticket";
      insertMinimalItem(conn, itemId, 4);
      insertMinimalItem(conn, itemId, 6);

      String sql = L070_GardenPlantFoodGuard.buildConsumableByItemIdQuery(conn, TAB, true);
      assertTrue(!sql.contains("slot_index"), "minimal schema query must omit slot_index");
      assertTrue(
          sql.endsWith("ORDER BY rowid LIMIT 1"),
          "minimal schema query must fall back to ORDER BY rowid LIMIT 1");

      PlantFoodRow row =
          L070_GardenPlantFoodGuard.findConsumableRowByItemId(conn, OWNER, itemId, 2, TAB, FIXED_NOW);
      assertNotNull(row, "minimal schema lookup must succeed without slot_index column");
      assertEq(1L, row.rowId(), "minimal schema must select lowest rowid first");
      assertTrue(
          L070_GardenPlantFoodGuard.consumeConsumableByItemId(conn, OWNER, itemId, 2, TAB, FIXED_NOW),
          "minimal schema consume must succeed");
      assertEq(2, queryMinimalStackByRowId(conn, 1L), "rowid=1 stack must decrease from 4 to 2");
      assertEq(6, queryMinimalStackByRowId(conn, 2L), "rowid=2 stack must remain untouched");
    }
  }

  private static int runAccelerateTx(
      Connection conn, int gardenSlot, List<TraceSpec> traces, long nowEpochSeconds)
      throws SQLException {
    boolean prevAuto = conn.getAutoCommit();
    conn.setAutoCommit(false);
    try {
      int total = 0;
      for (TraceSpec trace : traces) {
        total = Math.addExact(total, trace.count());
        if (total > L070_GardenPlantFoodGuard.MAX_TOTAL_PLANT_FOOD) {
          throw new IllegalArgumentException("Total plant food exceeds limit");
        }
        L070_GardenPlantFoodGuard.consumeValidPlantFoodAtSlot(
            conn, OWNER, trace.tab(), trace.slot(), trace.count(), nowEpochSeconds);
      }
      long reduction =
          Math.multiplyExact((long) total, L070_GardenPlantFoodGuard.PLANT_FOOD_ACCELERATE_SECONDS);
      updateGardenReady(conn, gardenSlot, nowEpochSeconds, reduction);
      conn.commit();
      return total;
    } catch (RuntimeException | SQLException ex) {
      conn.rollback();
      throw ex;
    } finally {
      conn.setAutoCommit(prevAuto);
    }
  }

  private static void updateGardenReady(
      Connection conn, int gardenSlot, long nowEpochSeconds, long reduction) throws SQLException {
    String sql = "UPDATE p9_garden SET ready=max(?,ready-?) WHERE owner=? AND slot=? AND ready>?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, nowEpochSeconds);
      ps.setLong(2, reduction);
      ps.setLong(3, OWNER);
      ps.setInt(4, gardenSlot);
      ps.setLong(5, nowEpochSeconds);
      if (ps.executeUpdate() != 1) {
        throw new IllegalArgumentException("Garden slot not ready for acceleration");
      }
    }
  }

  private static Connection openDb(boolean withExpireTime) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
    try (Statement st = conn.createStatement()) {
      String expireCol = withExpireTime ? ", expire_time TEXT" : "";
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL,"
              + " tab INTEGER NOT NULL,"
              + " slot_index INTEGER NOT NULL,"
              + " item_id TEXT NOT NULL,"
              + " stack_count INTEGER NOT NULL,"
              + " equipped INTEGER NOT NULL DEFAULT 0"
              + expireCol
              + ")");
      st.execute(
          "CREATE TABLE p9_garden ("
              + "owner INTEGER NOT NULL,"
              + " slot INTEGER NOT NULL,"
              + " kind TEXT NOT NULL,"
              + " ready INTEGER NOT NULL,"
              + " PRIMARY KEY(owner, slot))");
    }
    return conn;
  }

  private static void insertItem(
      Connection conn, int slot, String itemId, int stack, int equipped, String expireTime)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory(character_id,tab,slot_index,item_id,stack_count,equipped,"
            + "expire_time) VALUES(?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, TAB);
      ps.setInt(3, slot);
      ps.setString(4, itemId);
      ps.setInt(5, stack);
      ps.setInt(6, equipped);
      ps.setString(7, expireTime);
      ps.executeUpdate();
    }
  }

  private static void insertLegacyItem(
      Connection conn, int slot, String itemId, int stack, int equipped) throws SQLException {
    String sql =
        "INSERT INTO character_inventory(character_id,tab,slot_index,item_id,stack_count,equipped)"
            + " VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, TAB);
      ps.setInt(3, slot);
      ps.setString(4, itemId);
      ps.setInt(5, stack);
      ps.setInt(6, equipped);
      ps.executeUpdate();
    }
  }

  private static void insertGardenCrop(Connection conn, int slot, long ready) throws SQLException {
    String sql = "INSERT INTO p9_garden(owner,slot,kind,ready) VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, slot);
      ps.setString(3, "Herb_A");
      ps.setLong(4, ready);
      ps.executeUpdate();
    }
  }

  private static Connection openMinimalDbWithoutSlotIndex() throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL,"
              + " item_id TEXT NOT NULL,"
              + " stack_count INTEGER NOT NULL)");
    }
    return conn;
  }

  private static void insertMinimalItem(Connection conn, String itemId, int stack)
      throws SQLException {
    String sql =
        "INSERT INTO character_inventory(character_id,item_id,stack_count) VALUES(?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, OWNER);
      ps.setString(2, itemId);
      ps.setInt(3, stack);
      ps.executeUpdate();
    }
  }

  private static long queryRowId(Connection conn, int slot) throws SQLException {
    String sql =
        "SELECT rowid FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, TAB);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), "expected row at slot_index=" + slot);
        return rs.getLong(1);
      }
    }
  }

  private static int queryMinimalStackByRowId(Connection conn, long rowId) throws SQLException {
    String sql = "SELECT stack_count FROM character_inventory WHERE rowid=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int queryStack(Connection conn, int slot) throws SQLException {
    String sql =
        "SELECT stack_count FROM character_inventory WHERE character_id=? AND tab=? AND"
            + " slot_index=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, TAB);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long queryGardenReady(Connection conn, int slot) throws SQLException {
    String sql = "SELECT ready FROM p9_garden WHERE owner=? AND slot=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, OWNER);
      ps.setInt(2, slot);
      try (ResultSet rs = ps.executeQuery()) {
        assertTrue(rs.next(), "garden row must exist");
        return rs.getLong(1);
      }
    }
  }

  private static String fmt(long epochSeconds) {
    return SQLITE_UTC.format(Instant.ofEpochSecond(epochSeconds));
  }

  @FunctionalInterface
  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void assertThrowsIllegalArg(ThrowingAction action, String message)
      throws Exception {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
  }

  private static void assertNull(Object value, String message) {
    if (value != null) {
      throw new AssertionError(message + " (actual=" + value + ")");
    }
  }

  private static void assertNotNull(Object value, String message) {
    if (value == null) {
      throw new AssertionError(message);
    }
  }

  private static void assertTrue(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError(message);
    }
  }

  private static void assertEq(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
