/* 【模块职责】验证 AltSquadCompanionService.inWriteTxn 在嵌套 WriteTxn、外部 autoCommit=false 事务、独立写入与只读异常透传下的原生 SAVEPOINT 回滚语义。
 * 【上游入口与下游输出】独立 main() 入口，仅在临时目录创建隔离 SQLite 数据库；退出码 0 并输出 ALT_SQUAD_TXN_NESTING_REGRESSION_PASSED 表示通过。
 * 【线程模型与不变量】单线程隔离运行，不触碰线上 jfzr.db；验证 autoCommit 不发生隐式漂移，失败子事务不污染外层事务。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py，再编译并运行本类。
 */

package org.jfzr.feature.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.jfzr.feature.WriteTxn;
import org.jfzr.feature.zenith.AltSquadCompanionService.ActionDecision;
import org.jfzr.feature.zenith.AltSquadCompanionService.CompanionMember;
import org.jfzr.feature.zenith.AltSquadCompanionService.TacticalRole;

public final class AltSquadTxnNestingRegression {
  private static final long ACCOUNT_ID = 1L;
  private static final long LEADER_ID = 1L;
  private static final long ALT_A_ID = 2L;
  private static final long ALT_B_ID = 3L;
  private static final long NOW_MS = 10_000L;
  private static final long COOLDOWN_MS = AltSquadCompanionService.DEFAULT_ASSIST_COOLDOWN_MS;

  private AltSquadTxnNestingRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("altsquad-txn-nesting-");
    try {
      var svc = new AltSquadCompanionService();
      verifyOuterWriteTxnCommitAndRollback(tempDir.resolve("outer_write_txn.db"), svc);
      verifyOuterWriteTxnPartialFailureRollback(tempDir.resolve("outer_write_txn_fail.db"), svc);
      verifyExternalAutoCommitFalsePartialFailure(tempDir.resolve("external_ac_false.db"), svc);
      verifyAutoCommitTrueNegativeControl(tempDir.resolve("ac_true_control.db"), svc);
      verifyNonNestingSqlExceptionPassthrough(tempDir.resolve("readonly_passthrough.db"), svc);
      System.out.println("ALT_SQUAD_TXN_NESTING_REGRESSION_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void verifyOuterWriteTxnCommitAndRollback(
      Path dbFile, AltSquadCompanionService svc) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      initFixture(conn, svc);
      try (WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        svc.saveSquad(conn, ACCOUNT_ID, LEADER_ID, List.of(ALT_A_ID), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
        check(conn.getAutoCommit(), "autoCommit must stay true after nested saveSquad");
        svc.triggerAssist(
            conn, ACCOUNT_ID, LEADER_ID, ALT_A_ID, ActionDecision.SYNERGY_BURST, NOW_MS, COOLDOWN_MS, "req-outer-1");
        check(conn.getAutoCommit(), "autoCommit must stay true after nested triggerAssist");
        tx.commit();
      }
      assertSingleCompanion(svc.loadSquad(conn, ACCOUNT_ID, LEADER_ID), ALT_A_ID, "AltA");
      check(
          svc.remainingCooldownMs(conn, ACCOUNT_ID, LEADER_ID, ALT_A_ID, NOW_MS) == COOLDOWN_MS,
          "Committed outer WriteTxn must persist cooldown");

      try (WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        svc.saveSquad(conn, ACCOUNT_ID, LEADER_ID, List.of(ALT_B_ID), List.of(TacticalRole.ROLE_SUPPORTER));
        svc.triggerAssist(
            conn, ACCOUNT_ID, LEADER_ID, ALT_B_ID, ActionDecision.GUARD_AND_HEAL, NOW_MS, COOLDOWN_MS, "req-outer-rb");
        svc.clearSquad(conn, ACCOUNT_ID, LEADER_ID);
        check(conn.getAutoCommit(), "autoCommit must stay true inside rolled-back outer WriteTxn");
        tx.rollback();
      }
      assertSingleCompanion(svc.loadSquad(conn, ACCOUNT_ID, LEADER_ID), ALT_A_ID, "AltA");
      check(
          svc.remainingCooldownMs(conn, ACCOUNT_ID, LEADER_ID, ALT_B_ID, NOW_MS) == 0L,
          "Rolled-back outer WriteTxn must undo nested triggerAssist cooldown");

      try (WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        svc.clearSquad(conn, ACCOUNT_ID, LEADER_ID);
        check(conn.getAutoCommit(), "autoCommit must stay true after nested clearSquad");
        tx.commit();
      }
      check(
          svc.loadSquad(conn, ACCOUNT_ID, LEADER_ID).isEmpty(),
          "Committed outer WriteTxn with clearSquad must empty squad");
    }
    System.out.println("[PASS] outer WriteTxn sequential commit & rollback");
  }

  private static void verifyOuterWriteTxnPartialFailureRollback(
      Path dbFile, AltSquadCompanionService svc) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      initFixture(conn, svc);
      svc.saveSquad(conn, ACCOUNT_ID, LEADER_ID, List.of(ALT_A_ID), List.of(TacticalRole.ROLE_ATTACKER_NEAR));

      exec(conn, "CREATE TRIGGER trg_fail_preset BEFORE INSERT ON p14_alt_squad_preset "
          + "BEGIN SELECT RAISE(ABORT, 'injected_preset_fail'); END");
      try (WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        insertOuterAudit(conn, "outer-preset-survived");
        SQLException err = expectSqlException(() -> svc.saveSquad(
            conn, ACCOUNT_ID, LEADER_ID, List.of(ALT_B_ID), List.of(TacticalRole.ROLE_SUPPORTER)));
        check(err.getMessage().contains("injected_preset_fail"), "Expected preset trigger error: " + err);
        check(conn.getAutoCommit(), "autoCommit must stay true after nested saveSquad failure");
        tx.commit();
      }
      exec(conn, "DROP TRIGGER trg_fail_preset");
      assertSingleCompanion(svc.loadSquad(conn, ACCOUNT_ID, LEADER_ID), ALT_A_ID, "AltA");
      check(hasOuterAudit(conn, "outer-preset-survived"), "Outer WriteTxn write must survive saveSquad failure");

      exec(conn, "CREATE TRIGGER trg_fail_ledger BEFORE INSERT ON p14_alt_squad_assist_ledger "
          + "BEGIN SELECT RAISE(ABORT, 'injected_ledger_fail'); END");
      try (WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        insertOuterAudit(conn, "outer-ledger-survived");
        SQLException err = expectSqlException(() -> svc.triggerAssist(
            conn, ACCOUNT_ID, LEADER_ID, ALT_A_ID, ActionDecision.SYNERGY_BURST, NOW_MS, COOLDOWN_MS, "req-fail-wt"));
        check(err.getMessage().contains("injected_ledger_fail"), "Expected ledger trigger error: " + err);
        check(conn.getAutoCommit(), "autoCommit must stay true after nested triggerAssist failure");
        tx.commit();
      }
      exec(conn, "DROP TRIGGER trg_fail_ledger");
      check(
          svc.remainingCooldownMs(conn, ACCOUNT_ID, LEADER_ID, ALT_A_ID, NOW_MS) == 0L,
          "Cooldown must remain 0ms after nested triggerAssist ledger failure");
      check(hasOuterAudit(conn, "outer-ledger-survived"), "Outer WriteTxn write must survive triggerAssist failure");
    }
    System.out.println("[PASS] outer WriteTxn partial failure SAVEPOINT rollback");
  }

  private static void verifyExternalAutoCommitFalsePartialFailure(
      Path dbFile, AltSquadCompanionService svc) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      initFixture(conn, svc);
      svc.saveSquad(conn, ACCOUNT_ID, LEADER_ID, List.of(ALT_A_ID), List.of(TacticalRole.ROLE_ATTACKER_NEAR));

      exec(conn, "CREATE TRIGGER trg_ac_false_preset BEFORE INSERT ON p14_alt_squad_preset "
          + "BEGIN SELECT RAISE(ABORT, 'ac_false_preset_fail'); END");
      conn.setAutoCommit(false);
      insertOuterAudit(conn, "ac-false-preset-survived");
      SQLException presetErr = expectSqlException(() -> svc.saveSquad(
          conn, ACCOUNT_ID, LEADER_ID, List.of(ALT_B_ID), List.of(TacticalRole.ROLE_SUPPORTER)));
      check(presetErr.getMessage().contains("ac_false_preset_fail"), "Expected preset trigger error: " + presetErr);
      check(!conn.getAutoCommit(), "autoCommit must stay false after saveSquad failure");
      conn.commit();
      check(!conn.getAutoCommit(), "autoCommit must stay false after commit");
      assertSingleCompanion(svc.loadSquad(conn, ACCOUNT_ID, LEADER_ID), ALT_A_ID, "AltA");
      check(hasOuterAudit(conn, "ac-false-preset-survived"), "Outer autoCommit=false write must commit");

      exec(conn, "DROP TRIGGER trg_ac_false_preset");
      exec(conn, "CREATE TRIGGER trg_ac_false_ledger BEFORE INSERT ON p14_alt_squad_assist_ledger "
          + "BEGIN SELECT RAISE(ABORT, 'ac_false_ledger_fail'); END");
      conn.commit();

      insertOuterAudit(conn, "ac-false-ledger-survived");
      SQLException ledgerErr = expectSqlException(() -> svc.triggerAssist(
          conn, ACCOUNT_ID, LEADER_ID, ALT_A_ID, ActionDecision.SYNERGY_BURST, NOW_MS, COOLDOWN_MS, "req-fail-ac"));
      check(ledgerErr.getMessage().contains("ac_false_ledger_fail"), "Expected ledger trigger error: " + ledgerErr);
      check(!conn.getAutoCommit(), "autoCommit must stay false after triggerAssist failure");
      conn.commit();
      check(!conn.getAutoCommit(), "autoCommit must stay false after ledger commit");
      check(
          svc.remainingCooldownMs(conn, ACCOUNT_ID, LEADER_ID, ALT_A_ID, NOW_MS) == 0L,
          "Cooldown must remain 0ms after autoCommit=false triggerAssist ledger failure");
      check(hasOuterAudit(conn, "ac-false-ledger-survived"), "Outer autoCommit=false write must survive ledger failure");
    }
    System.out.println("[PASS] external autoCommit=false SAVEPOINT rollback");
  }

  private static void verifyAutoCommitTrueNegativeControl(
      Path dbFile, AltSquadCompanionService svc) throws Exception {
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url)) {
      initFixture(conn, svc);
      svc.saveSquad(conn, ACCOUNT_ID, LEADER_ID, List.of(ALT_A_ID), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
      exec(conn, "CREATE TRIGGER trg_ctrl_preset BEFORE INSERT ON p14_alt_squad_preset "
          + "BEGIN SELECT RAISE(ABORT, 'ctrl_preset_fail'); END");

      SQLException err = expectSqlException(() -> svc.saveSquad(
          conn, ACCOUNT_ID, LEADER_ID, List.of(ALT_B_ID), List.of(TacticalRole.ROLE_SUPPORTER)));
      check(err.getMessage().contains("ctrl_preset_fail"), "Expected control trigger error: " + err);
      check(conn.getAutoCommit(), "autoCommit must stay true on standalone rollback");
      assertSingleCompanion(svc.loadSquad(conn, ACCOUNT_ID, LEADER_ID), ALT_A_ID, "AltA");
    }
    System.out.println("[PASS] autoCommit=true negative control rollback");
  }

  private static void verifyNonNestingSqlExceptionPassthrough(
      Path dbFile, AltSquadCompanionService svc) throws Exception {
    String rwUrl = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    try (Connection rw = DriverManager.getConnection(rwUrl)) {
      initFixture(rw, svc);
      svc.saveSquad(rw, ACCOUNT_ID, LEADER_ID, List.of(ALT_A_ID), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
    }

    String roUrl = "jdbc:sqlite:file:" + dbFile.toAbsolutePath() + "?mode=ro";
    try (Connection ro = DriverManager.getConnection(roUrl)) {
      SQLException triggerErr = expectSqlException(() -> svc.triggerAssist(
          ro, ACCOUNT_ID, LEADER_ID, ALT_A_ID, ActionDecision.SYNERGY_BURST, NOW_MS, COOLDOWN_MS, "req-ro-1"));
      String msg = triggerErr.getMessage() == null ? "" : triggerErr.getMessage().toLowerCase(Locale.ROOT);
      check(msg.contains("readonly"), "Read-only triggerAssist must throw SQLITE_READONLY directly: " + triggerErr);

      SQLException saveErr = expectSqlException(() -> svc.saveSquad(
          ro, ACCOUNT_ID, LEADER_ID, List.of(ALT_B_ID), List.of(TacticalRole.ROLE_SUPPORTER)));
      String saveMsg = saveErr.getMessage() == null ? "" : saveErr.getMessage().toLowerCase(Locale.ROOT);
      check(saveMsg.contains("readonly"), "Read-only saveSquad must throw SQLITE_READONLY directly: " + saveErr);
    }
    System.out.println("[PASS] non-nesting SQLException passthrough");
  }

  private static void initFixture(Connection conn, AltSquadCompanionService svc) throws SQLException {
    exec(conn, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE, banned INTEGER NOT NULL DEFAULT 0)");
    exec(conn, "CREATE TABLE game_character ("
        + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
        + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
    exec(conn, "CREATE TABLE outer_audit_log (tag TEXT PRIMARY KEY)");
    exec(conn, "INSERT INTO account VALUES (1, 'hero1', 0)");
    exec(conn, "INSERT INTO game_character VALUES "
        + "(1, 1, 'Leader', 70, 1, NULL),"
        + "(2, 1, 'AltA', 65, 2, NULL),"
        + "(3, 1, 'AltB', 66, 3, NULL)");
    svc.ensureSchema(conn);
  }

  private static void insertOuterAudit(Connection conn, String tag) throws SQLException {
    try (var ps = conn.prepareStatement("INSERT INTO outer_audit_log(tag) VALUES(?)")) {
      ps.setString(1, tag);
      ps.executeUpdate();
    }
  }

  private static boolean hasOuterAudit(Connection conn, String tag) throws SQLException {
    try (var ps = conn.prepareStatement("SELECT 1 FROM outer_audit_log WHERE tag = ?")) {
      ps.setString(1, tag);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void assertSingleCompanion(
      List<CompanionMember> squad, long expectedId, String expectedName) {
    check(
        squad.size() == 1
            && squad.get(0).characterId() == expectedId
            && expectedName.equals(squad.get(0).name()),
        "Expected squad [" + expectedName + "(" + expectedId + ")], got " + squad);
  }

  private static SQLException expectSqlException(SqlRunnable action) {
    try {
      action.run();
    } catch (SQLException e) {
      return e;
    }
    throw new AssertionError("Expected SQLException but call succeeded");
  }

  private static void exec(Connection conn, String sql) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup
    }
  }

  @FunctionalInterface
  private interface SqlRunnable {
    void run() throws SQLException;
  }
}
