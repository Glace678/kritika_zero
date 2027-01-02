// 【职责】固化 L077 UnifiedGameLedgerRepository 异常入参脏写、非法后缀绕过与同事务二次拆单撞键的基线复现与守卫回归。
// 【上下游】在隔离临时 SQLite 上直接实测 UnifiedGameLedgerRepository 与 L077_UnifiedLedgerPostingGuard。
// 【线程与不变量】单测独占临时目录与外键强约束连接，不修改存量代码，断言守卫路径零脏写、借贷净差为 0、同事务多拆单零碰撞。
// 【验证入口】以 java -ea org.jfzr.redteam.race.L077_UnifiedLedgerGuardTest 运行。

package org.jfzr.redteam.race;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.redteam.guards.L077_UnifiedLedgerPostingGuard;

public final class L077_UnifiedLedgerGuardTest {
  private static int assertions;

  private L077_UnifiedLedgerGuardTest() {}

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("L077_UnifiedLedgerGuardTest failed: " + label);
    }
  }

  private static <T extends Throwable> void expectThrows(
      Class<T> expected, ThrowingRunnable action, String label) {
    assertions++;
    try {
      action.run();
    } catch (Throwable caught) {
      if (expected.isInstance(caught)) {
        return;
      }
      throw new AssertionError(
          "Expected " + expected.getSimpleName() + " for [" + label + "] but got " + caught, caught);
    }
    throw new AssertionError("Expected " + expected.getSimpleName() + " for [" + label + "]");
  }

  private static Connection openLedgerDb(Path dbPath) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA foreign_keys = ON");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
              + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER NOT NULL DEFAULT 0,"
              + " stack_count INTEGER NOT NULL DEFAULT 1, item_id TEXT NOT NULL DEFAULT 'MAT_01')");
    }
    return conn;
  }

  private static long queryLong(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static long readTxId(UnifiedGameLedgerRepository ledger) throws Exception {
    Field field = UnifiedGameLedgerRepository.class.getDeclaredField("txId");
    field.setAccessible(true);
    return field.getLong(ledger);
  }

  private static long invokeBaselineSplit(
      UnifiedGameLedgerRepository ledger, long parentUid, int units) throws Exception {
    Method split = UnifiedGameLedgerRepository.class.getDeclaredMethod("split", long.class, int.class);
    split.setAccessible(true);
    try {
      return (Long) split.invoke(ledger, parentUid, units);
    } catch (InvocationTargetException wrapped) {
      Throwable cause = wrapped.getCause();
      if (cause instanceof Exception ex) {
        throw ex;
      }
      throw new RuntimeException(cause);
    }
  }

  /**
   * Baseline defect 1: consumeAccount(-500) and grantAccount(Long.MIN_VALUE) write dirty rows
   * into economy_system_account before transfer() rejects them, leaving 0 journal entries.
   */
  private static void testBaselineInvalidUnitsDirtyWrite(Path dir) throws Exception {
    try (Connection conn = openLedgerDb(dir.resolve("baseline-units.db"))) {
      var ledger = new UnifiedGameLedgerRepository(conn, 0x057B, "l077:baseline:units");

      expectThrows(
          BusinessRejectionException.class,
          () -> ledger.consumeAccount(1001L, "shop_sink", "GOLD", -500L, 500L),
          "baseline consumeAccount(-500) rejects in transfer");
      check(
          queryLong(
                  conn,
                  "SELECT balance FROM economy_system_account WHERE account='system:shop_sink' AND asset='GOLD'")
              == -500L,
          "baseline reproduces -500 dirty write in economy_system_account");

      expectThrows(
          BusinessRejectionException.class,
          () -> ledger.grantAccount(1001L, "stage_clear", "GOLD", Long.MIN_VALUE, 500L),
          "baseline grantAccount(Long.MIN_VALUE) rejects in transfer");
      check(
          queryLong(
                  conn,
                  "SELECT balance FROM economy_system_account WHERE account='system:stage_clear' AND asset='GOLD'")
              == Long.MIN_VALUE,
          "baseline reproduces Long.MIN_VALUE 2s-complement overflow dirty write");

      check(
          queryLong(conn, "SELECT COUNT(*) FROM economy_double_entry_journal") == 0L,
          "baseline leaves 0 double-entry journal rows despite 2 dirty system_account rows");
    }
  }

  /**
   * Baseline defect 2: consumeAccount with sink=null / "" / "   " bypasses systemAccount()
   * and writes "system:null", "system:", and "system:   " directly into ledger tables.
   */
  private static void testBaselineInvalidSuffixBypass(Path dir) throws Exception {
    try (Connection conn = openLedgerDb(dir.resolve("baseline-suffix.db"))) {
      var ledger = new UnifiedGameLedgerRepository(conn, 0x057B, "l077:baseline:suffix");
      ledger.consumeAccount(1001L, null, "GOLD", 100L, 900L);
      ledger.consumeAccount(1001L, "", "GOLD", 50L, 850L);
      ledger.consumeAccount(1001L, "   ", "GOLD", 25L, 825L);

      check(
          queryLong(
                  conn,
                  "SELECT balance FROM economy_system_account WHERE account='system:null' AND asset='GOLD'")
              == 100L,
          "baseline reproduces system:null dirty posting");
      check(
          queryLong(
                  conn,
                  "SELECT balance FROM economy_system_account WHERE account='system:' AND asset='GOLD'")
              == 50L,
          "baseline reproduces empty suffix system: dirty posting");
      check(
          queryLong(
                  conn,
                  "SELECT balance FROM economy_system_account WHERE account='system:   ' AND asset='GOLD'")
              == 25L,
          "baseline reproduces whitespace suffix system:   dirty posting");
    }
  }

  /**
   * Baseline defect 3: second split() within the same transaction collides on child_uid PK
   * and aborts via economy_uid_split_immutable_INSERT trigger.
   */
  private static void testBaselineSameTxSplitCollision(Path dir) throws Exception {
    try (Connection conn = openLedgerDb(dir.resolve("baseline-split.db"))) {
      var ledger = new UnifiedGameLedgerRepository(conn, 0x3356, "l077:baseline:split");
      long txId = readTxId(ledger);
      long first = invokeBaselineSplit(ledger, 90001L, 1);
      check(first == (0x6000000000000000L | txId), "baseline first split uses 0x6000000000000000L | txId");

      expectThrows(
          SQLException.class,
          () -> invokeBaselineSplit(ledger, 90001L, 1),
          "baseline second split in same tx collides on PK/trigger");
      check(
          queryLong(conn, "SELECT COUNT(*) FROM economy_uid_split WHERE tx_id=?", txId) == 1L,
          "baseline only persists 1 split row before collision");
    }
  }

  /**
   * Guarded path 1: all invalid account postings are rejected before DB writes (0 dirty rows),
   * and valid postings maintain strict double-entry conservation (SUM(delta_amount) == 0).
   */
  private static void testGuardedAccountPostingZeroDirtyWrite(Path dir) throws Exception {
    try (Connection conn = openLedgerDb(dir.resolve("guarded-posting.db"))) {
      var ledger = new UnifiedGameLedgerRepository(conn, 0x057B, "l077:guarded:posting");

      assertPostingRejectedZeroWrite(conn, ledger, 1001L, "shop_sink", "GOLD", -500L, true);
      assertPostingRejectedZeroWrite(conn, ledger, 1001L, "stage_clear", "GOLD", Long.MIN_VALUE, false);
      assertPostingRejectedZeroWrite(conn, ledger, 1001L, "shop_sink", "GOLD", 0L, true);
      assertPostingRejectedZeroWrite(
          conn, ledger, 1001L, "shop_sink", "GOLD", (long) Integer.MAX_VALUE + 1L, true);
      assertPostingRejectedZeroWrite(conn, ledger, 0L, "shop_sink", "GOLD", 100L, true);
      assertPostingRejectedZeroWrite(conn, ledger, -1L, "stage_clear", "GOLD", 100L, false);
      assertPostingRejectedZeroWrite(conn, ledger, 1001L, null, "GOLD", 100L, true);
      assertPostingRejectedZeroWrite(conn, ledger, 1001L, "", "GOLD", 100L, true);
      assertPostingRejectedZeroWrite(conn, ledger, 1001L, "   ", "GOLD", 100L, false);
      assertPostingRejectedZeroWrite(conn, ledger, 1001L, "shop_sink", null, 100L, true);
      assertPostingRejectedZeroWrite(conn, ledger, 1001L, "shop_sink", "  ", 100L, false);

      L077_UnifiedLedgerPostingGuard.consumeAccountGuarded(
          conn, ledger, 1001L, "shop_sink", "GOLD", 300L, 700L);
      L077_UnifiedLedgerPostingGuard.grantAccountGuarded(
          conn, ledger, 1001L, "stage_clear", "GOLD", 500L, 1200L);

      check(
          queryLong(
                  conn,
                  "SELECT balance FROM economy_system_account WHERE account='system:shop_sink' AND asset='GOLD'")
              == 300L,
          "guarded consume writes exact +300 to system:shop_sink");
      check(
          queryLong(
                  conn,
                  "SELECT balance FROM economy_system_account WHERE account='system:stage_clear' AND asset='GOLD'")
              == -500L,
          "guarded grant writes exact -500 to system:stage_clear");
      check(
          queryLong(conn, "SELECT COUNT(*) FROM economy_double_entry_journal") == 4L,
          "guarded valid postings write 2 balanced pairs (4 rows)");
      check(
          queryLong(conn, "SELECT COALESCE(SUM(delta_amount), 0) FROM economy_double_entry_journal") == 0L,
          "guarded double-entry journal net sum == 0");
    }
  }

  private static void assertPostingRejectedZeroWrite(
      Connection conn,
      UnifiedGameLedgerRepository ledger,
      long accountId,
      String suffix,
      String asset,
      long units,
      boolean isConsume)
      throws SQLException {
    ThrowingRunnable call =
        isConsume
            ? () -> L077_UnifiedLedgerPostingGuard.consumeAccountGuarded(
                conn, ledger, accountId, suffix, asset, units, 500L)
            : () -> L077_UnifiedLedgerPostingGuard.grantAccountGuarded(
                conn, ledger, accountId, suffix, asset, units, 500L);
    expectThrows(BusinessRejectionException.class, call, "guarded rejects invalid posting");
    check(
        queryLong(conn, "SELECT COUNT(*) FROM economy_system_account") == 0L,
        "guarded invalid posting writes 0 rows to economy_system_account");
    check(
        queryLong(conn, "SELECT COUNT(*) FROM economy_double_entry_journal") == 0L,
        "guarded invalid posting writes 0 rows to economy_double_entry_journal");
  }

  /**
   * Guarded path 2: multiple splits in the same txId (0..15 and boundary 4095) succeed with
   * zero collisions, and splitSeq == 4096 / -1 explicitly throw BusinessRejectionException.
   */
  private static void testGuardedSameTxMultiSplit(Path dir) throws Exception {
    try (Connection conn = openLedgerDb(dir.resolve("guarded-split.db"))) {
      var ledger = new UnifiedGameLedgerRepository(conn, 0x3356, "l077:guarded:split");
      long txId = readTxId(ledger);
      Set<Long> seen = new HashSet<>();

      for (int seq = 0; seq < 16; seq++) {
        long child = L077_UnifiedLedgerPostingGuard.splitGuarded(conn, txId, seq, 90001L, 1);
        check(child > 0L, "child UID must be positive");
        check(seen.add(child), "child UID must be unique for seq=" + seq);
        if (seq == 0) {
          check(child == (0x6000000000000000L | txId), "seq=0 matches legacy bit layout");
        }
      }

      long boundary =
          L077_UnifiedLedgerPostingGuard.splitGuarded(
              conn, txId, L077_UnifiedLedgerPostingGuard.MAX_SPLIT_SEQ, 90001L, 1);
      check(seen.add(boundary), "boundary splitSeq=4095 succeeds without collision");
      check(
          queryLong(conn, "SELECT COUNT(*) FROM economy_uid_split WHERE tx_id=?", txId) == 17L,
          "all 17 guarded splits persisted in same txId");

      expectThrows(
          BusinessRejectionException.class,
          () -> L077_UnifiedLedgerPostingGuard.splitGuarded(
              conn, txId, L077_UnifiedLedgerPostingGuard.MAX_SPLIT_SEQ + 1, 90001L, 1),
          "splitSeq=4096 throws BusinessRejectionException");
      expectThrows(
          BusinessRejectionException.class,
          () -> L077_UnifiedLedgerPostingGuard.splitGuarded(conn, txId, -1, 90001L, 1),
          "splitSeq=-1 throws BusinessRejectionException");
    }
  }

  public static void main(String[] args) throws Exception {
    check(L077_UnifiedLedgerPostingGuard.selfTest(), "guard selfTest passes");
    Path tempDir = Files.createTempDirectory("l077-unified-ledger-guard-");
    try {
      testBaselineInvalidUnitsDirtyWrite(tempDir);
      testBaselineInvalidSuffixBypass(tempDir);
      testBaselineSameTxSplitCollision(tempDir);
      testGuardedAccountPostingZeroDirtyWrite(tempDir);
      testGuardedSameTxMultiSplit(tempDir);
      System.out.println("L077_UnifiedLedgerGuardTest PASSED (" + assertions + " assertions)");
    } finally {
      try (var walk = Files.walk(tempDir)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
          try {
            Files.deleteIfExists(p);
          } catch (Exception cleanupErr) {
            System.err.println("Temp cleanup warning for " + p + ": " + cleanupErr.getMessage());
          }
        });
      }
    }
  }
}
