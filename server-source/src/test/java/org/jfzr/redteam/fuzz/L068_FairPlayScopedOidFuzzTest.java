// 【模块职责】实弹验证 L068 FairPlay 跨容器 OID 联合反查与 32 位货币上界守卫胶囊。
// 【上游入口与下游输出】独立 Java 主函数使用内存 SQLite 验证 MAIL/ESCROW vs BAG 碰撞、大批量分批查询、零误报及 Long.MAX_VALUE 货币拦截。
// 【线程模型与不变量】单进程纯内存 SQLite 运行，不触碰生产库或存量代码，且断言守卫执行前后 character_inventory 严格只读无变更。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在独占路径扩展用例；运行前需先通过 server-source/build.py 生成 server.jar。

package org.jfzr.redteam.fuzz;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Collision;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Container;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Entry;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Position;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Source;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L068_FairPlayScopedOidGuard;

public final class L068_FairPlayScopedOidFuzzTest {
  private static int assertions;

  private L068_FairPlayScopedOidFuzzTest() {}

  public static void main(String[] args) throws Exception {
    testMailVsBagCrossContainerParity();
    testEscrowVsBagAndReverseDirections();
    testDeduplicationAndUnrelatedIsolation();
    testLargeOtherBatchedQueryBeyondSqliteLimit();
    testUnsignedLow32AndHigh64OidCollisions();
    testLegitimateLoginZeroFalsePositivesAndReadOnly();
    testCurrencyCapBlocksLongMaxAndDelegatesProperly();
    System.out.println("PASS L068_FairPlayScopedOidFuzzTest assertions=" + assertions);
  }

  private static void testMailVsBagCrossContainerParity() throws SQLException {
    try (Connection conn = openMemoryDb()) {
      insertInventoryRow(conn, 1L, 100L, 10001, 0);
      insertInventoryRow(conn, 2L, 200L, 99001, 0);

      List<Entry> other = List.of(new Entry(99001L, new Position(100L, Container.MAIL, 501L)));

      List<Collision> global = EconomyAndProtocolValidator.inventory(conn, other);
      check(global.size() == 1, "global inventory() must detect 1 MAIL vs BAG DUPLICATE_OID");
      check(
          global.get(0).signal().kind() == Signal.Kind.DUPLICATE_OID,
          "global collision signal must be DUPLICATE_OID");

      List<Collision> baseline = EconomyAndProtocolValidator.inventoryForCharacter(conn, 100L, other);
      check(baseline.isEmpty(), "baseline inventoryForCharacter misses MAIL(100) vs BAG(200)");

      List<Collision> guarded = L068_FairPlayScopedOidGuard.inventoryForCharacter(conn, 100L, other);
      check(guarded.size() == 1, "guard inventoryForCharacter must detect 1 DUPLICATE_OID");
      check(
          guarded.get(0).signal().kind() == Signal.Kind.DUPLICATE_OID,
          "guard signal kind must be DUPLICATE_OID");
      check(guarded.get(0).oid() == 99001L, "guard collision OID must be 99001");
      check(guarded.get(0).signal().hard(), "DUPLICATE_OID signal must be critical/hard");
    }
  }

  private static void testEscrowVsBagAndReverseDirections() throws SQLException {
    try (Connection conn = openMemoryDb()) {
      insertInventoryRow(conn, 10L, 200L, 99002, 0);
      insertInventoryRow(conn, 11L, 100L, 99003, 0);

      List<Entry> other =
          List.of(
              new Entry(99002L, new Position(100L, Container.ESCROW, 601L)),
              new Entry(99003L, new Position(300L, Container.MAIL, 602L)));

      List<Collision> guarded = L068_FairPlayScopedOidGuard.inventoryForCharacter(conn, 100L, other);
      check(guarded.size() == 2, "must detect both ESCROW(100) vs BAG(200) and BAG(100) vs MAIL(300)");

      List<Collision> onlyEscrow =
          L068_FairPlayScopedOidGuard.inventoryForCharacter(
              conn, 100L, List.of(new Entry(99002L, new Position(100L, Container.ESCROW, 601L))));
      check(onlyEscrow.size() == 1, "ESCROW(100) vs BAG(200) must return exactly 1 collision");
      check(onlyEscrow.get(0).oid() == 99002L, "ESCROW collision OID must be 99002");
    }
  }

  private static void testDeduplicationAndUnrelatedIsolation() throws SQLException {
    try (Connection conn = openMemoryDb()) {
      // Char 100 holds serial 77001 in BAG AND in MAIL (both queries return row 1).
      insertInventoryRow(conn, 1L, 100L, 77001, 0);
      // Unrelated collision between char 200 BAG and char 300 MAIL on serial 88001.
      insertInventoryRow(conn, 2L, 200L, 88001, 0);

      List<Entry> other =
          List.of(
              new Entry(77001L, new Position(100L, Container.MAIL, 701L)),
              new Entry(88001L, new Position(300L, Container.MAIL, 702L)));

      List<Collision> char100 = L068_FairPlayScopedOidGuard.inventoryForCharacter(conn, 100L, other);
      check(char100.size() == 1, "overlapping BAG/MAIL query must deduplicate row and isolate char 100");
      check(char100.get(0).oid() == 77001L, "char 100 must only see its own 77001 collision");

      List<Collision> invalidChar =
          L068_FairPlayScopedOidGuard.inventoryForCharacter(conn, 0L, other);
      check(invalidChar.isEmpty(), "characterId <= 0 must return empty list");
    }
  }

  private static void testLargeOtherBatchedQueryBeyondSqliteLimit() throws SQLException {
    try (Connection conn = openMemoryDb()) {
      // Target collision sits at the tail of 1,250 MAIL/ESCROW entries (> SQLite 999 bind limit).
      int targetSerial = 500_000 + 1_249;
      insertInventoryRow(conn, 1L, 100L, 10_001, 0);
      insertInventoryRow(conn, 2L, 200L, targetSerial, 0);

      List<Entry> largeOther = new ArrayList<>(1_250);
      for (int i = 0; i < 1_250; i++) {
        Container container = (i % 2 == 0) ? Container.MAIL : Container.ESCROW;
        largeOther.add(new Entry(500_000L + i, new Position(100L, container, 10_000L + i)));
      }

      List<Collision> global = EconomyAndProtocolValidator.inventory(conn, largeOther);
      List<Collision> guarded =
          L068_FairPlayScopedOidGuard.inventoryForCharacter(conn, 100L, largeOther);
      check(global.size() == 1, "global check must detect 1 collision in large other set");
      check(guarded.size() == 1, "batched guard must handle 1,250 entries without SQLite param overflow");
      check(guarded.get(0).oid() == targetSerial, "batched guard must detect tail collision OID");
    }
  }

  private static void testUnsignedLow32AndHigh64OidCollisions() throws SQLException {
    try (Connection conn = openMemoryDb()) {
      // Bit-31 set in low32 (stored as signed int in SQLite) + non-zero hi32.
      long highBitOid = Integer.toUnsignedLong(0x8000_1234) | (7L << 32);
      insertInventoryRow(conn, 1L, 200L, 0x8000_1234, 7);

      // Low32 == 0 with non-zero hi32.
      long zeroLowOid = 9L << 32;
      insertInventoryRow(conn, 2L, 200L, 0, 9);

      List<Entry> other =
          List.of(
              new Entry(highBitOid, new Position(100L, Container.MAIL, 801L)),
              new Entry(zeroLowOid, new Position(100L, Container.ESCROW, 802L)));

      List<Collision> guarded = L068_FairPlayScopedOidGuard.inventoryForCharacter(conn, 100L, other);
      check(guarded.size() == 2, "must detect both high-bit low32 and zero-low/non-zero-hi OIDs");
    }
  }

  private static void testLegitimateLoginZeroFalsePositivesAndReadOnly() throws SQLException {
    try (Connection conn = openMemoryDb()) {
      for (int i = 1; i <= 40; i++) {
        insertInventoryRow(conn, i, 100L, 20_000 + i, 0);
        insertInventoryRow(conn, 100L + i, 200L, 30_000 + i, 0);
      }
      // Dirty row (character_id <= 0) and zero-serial stackable row must not cause errors or false positives.
      insertInventoryRow(conn, 901L, 0L, 99999, 0);
      insertInventoryRow(conn, 902L, 100L, 0, 0);

      List<Entry> other = new ArrayList<>(600);
      for (int i = 1; i <= 600; i++) {
        Container c = (i % 2 == 0) ? Container.MAIL : Container.ESCROW;
        other.add(new Entry(40_000L + i, new Position(100L, c, 20_000L + i)));
      }

      int rowsBefore = countInventoryRows(conn);
      List<Collision> collisions =
          L068_FairPlayScopedOidGuard.inventoryForCharacter(conn, 100L, other);
      int rowsAfter = countInventoryRows(conn);

      check(collisions.isEmpty(), "legitimate login with unique serials must produce 0 false positives");
      check(rowsBefore == rowsAfter, "guard must be strictly read-only and never mutate character_inventory");
    }
  }

  private static void testCurrencyCapBlocksLongMaxAndDelegatesProperly() {
    EconomyAndProtocolValidator baselineValidator = new EconomyAndProtocolValidator();
    Signal baselineLongMax =
        baselineValidator.currency(1_000L, Source.MARKET, 0L, Long.MAX_VALUE, Long.MAX_VALUE);
    check(baselineLongMax.allowedEvent(), "baseline validator allows Long.MAX_VALUE currency delta");

    EconomyAndProtocolValidator guardedValidator = new EconomyAndProtocolValidator();

    // 1. Long.MAX_VALUE after must be rejected without polluting lastBusiness.
    Signal afterLongMax =
        L068_FairPlayScopedOidGuard.validateCurrencyWithCap(
            guardedValidator, 5_000L, Source.MARKET, 0L, Long.MAX_VALUE, Long.MAX_VALUE);
    check(!afterLongMax.allowedEvent(), "Long.MAX_VALUE after must return violation signal");
    check(afterLongMax.kind() == Signal.Kind.CURRENCY, "violation kind must be CURRENCY");
    check(
        afterLongMax.allowed() == (double) Integer.MAX_VALUE,
        "violation allowed cap must equal Integer.MAX_VALUE");

    // 2. Integer.MAX_VALUE + 1L for after and before must be rejected.
    long overCap = (long) Integer.MAX_VALUE + 1L;
    Signal afterOverCap =
        L068_FairPlayScopedOidGuard.validateCurrencyWithCap(
            guardedValidator, 6_000L, Source.LOOT, Integer.MAX_VALUE, 1L, overCap);
    check(!afterOverCap.allowedEvent() && afterOverCap.kind() == Signal.Kind.CURRENCY,
        "after == Integer.MAX_VALUE + 1 must be rejected");

    Signal beforeOverCap =
        L068_FairPlayScopedOidGuard.validateCurrencyWithCap(
            guardedValidator, 7_000L, Source.SHOP, overCap, -1L, Integer.MAX_VALUE);
    check(!beforeOverCap.allowedEvent() && beforeOverCap.kind() == Signal.Kind.CURRENCY,
        "before == Integer.MAX_VALUE + 1 must be rejected");

    // 3. Valid 32-bit boundary values pass (and earlier rejected 5_000L did not advance lastBusiness).
    Signal validAtEarlierTimestamp =
        L068_FairPlayScopedOidGuard.validateCurrencyWithCap(
            guardedValidator, 1_000L, Source.MARKET, 0L, Integer.MAX_VALUE, Integer.MAX_VALUE);
    check(validAtEarlierTimestamp.allowedEvent(), "before=0, after=Integer.MAX_VALUE must be OK");

    Signal validSpend =
        L068_FairPlayScopedOidGuard.validateCurrencyWithCap(
            guardedValidator,
            2_000L,
            Source.SHOP,
            Integer.MAX_VALUE,
            -1_000L,
            Integer.MAX_VALUE - 1_000L);
    check(validSpend.allowedEvent(), "valid 32-bit spend must be OK");

    // 4. Delegated validator checks remain enforced.
    Signal mismatch =
        L068_FairPlayScopedOidGuard.validateCurrencyWithCap(
            guardedValidator, 3_000L, Source.MARKET, 100L, 50L, 999L);
    check(!mismatch.allowedEvent() && mismatch.kind() == Signal.Kind.CURRENCY,
        "arithmetic mismatch must still be rejected");

    Signal unspecified =
        L068_FairPlayScopedOidGuard.validateCurrencyWithCap(
            4_000L, Source.UNSPECIFIED, 100L, 50L, 150L);
    check(!unspecified.allowedEvent() && unspecified.kind() == Signal.Kind.CURRENCY,
        "UNSPECIFIED source must still be rejected");
  }

  private static Connection openMemoryDb() throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:");
    try (Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY, "
              + "character_id INTEGER NOT NULL, "
              + "item_serial INTEGER NOT NULL DEFAULT 0, "
              + "item_serial_hi INTEGER DEFAULT 0"
              + ")");
    }
    return conn;
  }

  private static void insertInventoryRow(
      Connection conn, long id, long characterId, int itemSerial, int itemSerialHi)
      throws SQLException {
    try (PreparedStatement stmt =
        conn.prepareStatement(
            "INSERT INTO character_inventory (id, character_id, item_serial, item_serial_hi) "
                + "VALUES (?, ?, ?, ?)")) {
      stmt.setLong(1, id);
      stmt.setLong(2, characterId);
      stmt.setInt(3, itemSerial);
      stmt.setInt(4, itemSerialHi);
      stmt.executeUpdate();
    }
  }

  private static int countInventoryRows(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM character_inventory")) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + label);
    }
    assertions++;
  }
}
