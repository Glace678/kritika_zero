/* 【模块职责】L028 红队安全回归测试：验证 AltSquadCompanionService 封禁拦截、等级下界、事务原子性、表级唯一约束、读库去重截断容错与只读零 DDL/PRAGMA。
 * 【上游入口与下游输出】独立 main() 入口，仅在临时目录创建隔离 SQLite 库；退出码 0 代表全部安全断言通过。
 * 【线程模型与不变量】单进程隔离运行，绝不触碰线上 jfzr.db 或共享业务类。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py，再编译运行本类与 LoopG14ZenithPillarsRegression。
 */

package org.jfzr.zenith;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.feature.zenith.AltSquadCompanionService;
import org.jfzr.feature.zenith.AltSquadCompanionService.ActionDecision;
import org.jfzr.feature.zenith.AltSquadCompanionService.CompanionMember;
import org.jfzr.feature.zenith.AltSquadCompanionService.TacticalRole;

public final class L028RosterSecurityTest {
  private static final long NOW_SEC = System.currentTimeMillis() / 1000L;

  private L028RosterSecurityTest() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static void checkThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String msg) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(
          "FAIL (" + msg + "): expected " + expected.getSimpleName() + ", got " + t, t);
    }
    throw new AssertionError(
        "FAIL (" + msg + "): expected " + expected.getSimpleName() + " but succeeded");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l028_roster_sec_");
    try {
      var svc = new AltSquadCompanionService();
      verifyAccountBannedFlag(tempDir, svc);
      verifyFairPlayAccountBans(tempDir, svc);
      verifyFairPlayAccountLoginBans(tempDir, svc);
      verifyFairPlayCharacterBans(tempDir, svc);
      verifyNonPositiveLevelRejected(tempDir, svc);
      verifyTableUniqueConstraintAndAtomicRollback(tempDir, svc);
      verifyLoadSquadDedupCapDirtyRoleAndSelfGuard(tempDir, svc);
      verifyReadOnlyZeroDdlAndPragma(tempDir, svc);
      System.out.println("L028_ROSTER_SECURITY_TEST_PASSED");
    } finally {
      deleteTree(tempDir);
    }
  }

  private static void createStandardTables(Statement st) throws SQLException {
    st.execute(
        "CREATE TABLE account ("
            + "id INTEGER PRIMARY KEY, "
            + "login TEXT NOT NULL UNIQUE, "
            + "banned INTEGER NOT NULL DEFAULT 0)");
    st.execute(
        "CREATE TABLE game_character ("
            + "id INTEGER PRIMARY KEY, "
            + "account_id INTEGER NOT NULL, "
            + "name TEXT NOT NULL, "
            + "level INTEGER NOT NULL, "
            + "class_id INTEGER NOT NULL, "
            + "delete_at TEXT)");
    st.execute(
        "CREATE TABLE p9_fairplay_bans ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
            + "created_at INTEGER NOT NULL, "
            + "expires_at INTEGER NOT NULL, "
            + "target_type TEXT NOT NULL, "
            + "target_value TEXT NOT NULL, "
            + "reason TEXT NOT NULL, "
            + "actor TEXT NOT NULL, "
            + "active INTEGER NOT NULL DEFAULT 1, "
            + "unbanned_at INTEGER, "
            + "unbanned_by TEXT)");
  }

  private static void verifyAccountBannedFlag(Path dir, AltSquadCompanionService svc)
      throws Exception {
    String url = "jdbc:sqlite:" + dir.resolve("acct_banned.db").toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        Statement st = conn.createStatement()) {
      createStandardTables(st);
      st.execute("INSERT INTO account VALUES (10, 'hero10', 0), (20, 'banned20', 1)");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'Main10', 70, 1, NULL),"
              + "(102, 10, 'Alt10', 65, 2, NULL),"
              + "(201, 20, 'Main20', 70, 1, NULL),"
              + "(202, 20, 'Alt20', 65, 2, NULL)");

      // Unbanned account succeeds and persists squad
      var saved = svc.saveSquad(conn, 10L, 101L, List.of(102L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
      check(saved.size() == 1, "Unbanned account must save squad");

      // Banned account rejected across all paths
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.listEligibleCompanions(conn, 20L, 201L),
          "account.banned=1 must block listEligibleCompanions");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 20L, 201L, List.of(202L), List.of(TacticalRole.ROLE_ATTACKER_NEAR)),
          "account.banned=1 must block saveSquad");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.loadSquad(conn, 20L, 201L),
          "account.banned=1 must block loadSquad");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.clearSquad(conn, 20L, 201L),
          "account.banned=1 must block clearSquad");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 20L, 201L, 202L, ActionDecision.SYNERGY_BURST, 1_000L, 5_000L),
          "account.banned=1 must block triggerAssist");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.remainingCooldownMs(conn, 20L, 201L, 202L, 1_000L),
          "account.banned=1 must block 5-arg remainingCooldownMs");

      // Ban account 10 after saving squad -> loadSquad & triggerAssist must now reject
      st.execute("UPDATE account SET banned = 1 WHERE id = 10");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.loadSquad(conn, 10L, 101L),
          "Newly banned account must be blocked on loadSquad");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 10L, 101L, 102L, ActionDecision.BASIC_COMBO, 2_000L, 5_000L),
          "Newly banned account must be blocked on triggerAssist");
    }
    System.out.println("[PASS] account.banned=1 enforcement");
  }

  private static void verifyFairPlayAccountBans(Path dir, AltSquadCompanionService svc)
      throws Exception {
    String url = "jdbc:sqlite:" + dir.resolve("fp_acct_bans.db").toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        Statement st = conn.createStatement()) {
      createStandardTables(st);
      st.execute(
          "INSERT INTO account VALUES "
              + "(10, 'perm', 0), (11, 'temp', 0), (12, 'expired', 0), (13, 'inactive', 0)");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'M10', 70, 1, NULL), (102, 10, 'A10', 65, 2, NULL),"
              + "(111, 11, 'M11', 70, 1, NULL), (112, 11, 'A11', 65, 2, NULL),"
              + "(121, 12, 'M12', 70, 1, NULL), (122, 12, 'A12', 65, 2, NULL),"
              + "(131, 13, 'M13', 70, 1, NULL), (132, 13, 'A13', 65, 2, NULL)");

      // Permanent ACCOUNT ban (expires_at = 0)
      st.execute(
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
              + "VALUES (" + NOW_SEC + ", 0, 'ACCOUNT', '10', 'cheat', 'gm', 1)");
      // Active temporary ACCOUNT ban (expires_at > now)
      st.execute(
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
              + "VALUES (" + NOW_SEC + ", " + (NOW_SEC + 3600) + ", 'ACCOUNT', '11', 'temp', 'gm', 1)");
      // Expired ACCOUNT ban (expires_at < now)
      st.execute(
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
              + "VALUES (" + (NOW_SEC - 7200) + ", " + (NOW_SEC - 60) + ", 'ACCOUNT', '12', 'old', 'gm', 1)");
      // Inactive ACCOUNT ban (active = 0)
      st.execute(
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
              + "VALUES (" + NOW_SEC + ", 0, 'ACCOUNT', '13', 'revoked', 'gm', 0)");

      checkThrows(
          IllegalArgumentException.class,
          () -> svc.listEligibleCompanions(conn, 10L, 101L),
          "Permanent FairPlay ACCOUNT ban must block listEligibleCompanions");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 10L, 101L, List.of(102L), List.of(TacticalRole.ROLE_ATTACKER_NEAR)),
          "Permanent FairPlay ACCOUNT ban must block saveSquad");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 11L, 111L, List.of(112L), List.of(TacticalRole.ROLE_DEFENDER_NEAR)),
          "Active temp FairPlay ACCOUNT ban must block saveSquad");

      // Expired and inactive bans must allow normal operation
      check(
          svc.listEligibleCompanions(conn, 12L, 121L).size() == 1,
          "Expired FairPlay ACCOUNT ban must allow listEligibleCompanions");
      check(
          svc.saveSquad(conn, 12L, 121L, List.of(122L), List.of(TacticalRole.ROLE_SUPPORTER)).size() == 1,
          "Expired FairPlay ACCOUNT ban must allow saveSquad");
      check(
          svc.saveSquad(conn, 13L, 131L, List.of(132L), List.of(TacticalRole.ROLE_ATTACKER_FAR)).size() == 1,
          "Inactive FairPlay ACCOUNT ban must allow saveSquad");
    }
    System.out.println("[PASS] p9_fairplay_bans ACCOUNT permanent/temp/expired/inactive");
  }

  private static void verifyFairPlayAccountLoginBans(Path dir, AltSquadCompanionService svc)
      throws Exception {
    Path dbFile = dir.resolve("fp_acct_login_bans.db");
    String url = "jdbc:sqlite:" + dbFile.toAbsolutePath();
    long tempBanId;
    long permBanId;
    try (Connection conn = DriverManager.getConnection(url);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account ("
              + "id INTEGER PRIMARY KEY, "
              + "login TEXT NOT NULL UNIQUE, "
              + "banned INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, "
              + "account_id INTEGER NOT NULL, "
              + "name TEXT NOT NULL, "
              + "level INTEGER NOT NULL, "
              + "class_id INTEGER NOT NULL, "
              + "delete_at TEXT)");
      FairPlayBanStore.ensureSchema(conn);
      st.execute(
          "INSERT INTO account VALUES "
              + "(10, 'HeroTen', 0), (11, 'PermMixCase', 0), (12, 'ExpiredHero', 0), (13, 'CleanHero', 0)");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'M10', 70, 1, NULL), (102, 10, 'A10', 65, 2, NULL),"
              + "(111, 11, 'M11', 70, 1, NULL), (112, 11, 'A11', 65, 2, NULL),"
              + "(121, 12, 'M12', 70, 1, NULL), (122, 12, 'A12', 65, 2, NULL),"
              + "(131, 13, 'M13', 70, 1, NULL), (132, 13, 'A13', 65, 2, NULL)");

      // Save squads before FairPlay login bans are applied
      svc.saveSquad(conn, 10L, 101L, List.of(102L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
      svc.saveSquad(conn, 11L, 111L, List.of(112L), List.of(TacticalRole.ROLE_DEFENDER_NEAR));
      svc.saveSquad(conn, 12L, 121L, List.of(122L), List.of(TacticalRole.ROLE_SUPPORTER));
      svc.saveSquad(conn, 13L, 131L, List.of(132L), List.of(TacticalRole.ROLE_ATTACKER_FAR));

      // Apply real FairPlayBanStore ACCOUNT bans with mixed-case logins (stored lowercase)
      tempBanId = FairPlayBanStore.ban(conn, "ACCOUNT", "HeroTen", 3600L, "cheat_temp", "gm");
      permBanId = FairPlayBanStore.ban(conn, "ACCOUNT", "PermMixCase", 0L, "cheat_perm", "gm");
      long expBanId = FairPlayBanStore.ban(conn, "ACCOUNT", "ExpiredHero", 60L, "cheat_exp", "gm");
      st.execute(
          "UPDATE p9_fairplay_bans SET expires_at = " + (NOW_SEC - 30) + " WHERE id = " + expBanId);

      // 1) Temporary & permanent login-based ACCOUNT bans must block all 8 DB entry points
      assertAllEntriesBlockedByAccountBan(conn, svc, 10L, 101L, 102L, "temp login ban HeroTen");
      assertAllEntriesBlockedByAccountBan(conn, svc, 11L, 111L, 112L, "perm login ban PermMixCase");

      // 2) Expired login ban must immediately allow normal operation
      assertAllEntriesAllowed(conn, svc, 12L, 121L, 122L, 10_000L, "expired login ban ExpiredHero");

      // 3) Read-only (?mode=ro) check while tempBanId is active: zero DDL / zero PRAGMA
      List<String> executedSql = new ArrayList<>();
      try (Connection rawRo =
          DriverManager.getConnection("jdbc:sqlite:file:" + dbFile.toAbsolutePath() + "?mode=ro")) {
        Connection roConn = spyReadOnlyConnection(rawRo, executedSql);
        check(
            svc.listEligibleCompanions(roConn, 13L, 131L).size() == 1,
            "Read-only listEligibleCompanions must succeed for clean account");
        check(
            svc.loadSquad(roConn, 13L, 131L).size() == 1,
            "Read-only loadSquad must succeed for clean account");
        check(
            svc.remainingCooldownMs(roConn, 13L, 131L, 132L, 1_000L) == 0L,
            "Read-only 5-arg remainingCooldownMs must succeed for clean account");
        check(
            svc.remainingCooldownMs(roConn, 131L, 132L, 1_000L) == 0L,
            "Read-only 4-arg remainingCooldownMs must succeed for clean account");
        checkThrows(
            IllegalArgumentException.class,
            () -> svc.loadSquad(roConn, 10L, 101L),
            "Read-only loadSquad must still block login-banned HeroTen");
        checkThrows(
            IllegalArgumentException.class,
            () -> svc.remainingCooldownMs(roConn, 101L, 102L, 1_000L),
            "Read-only 4-arg remainingCooldownMs must still block login-banned HeroTen");
      }
      check(!executedSql.isEmpty(), "Expected read-only SELECT queries for login ban checks");
      for (String sql : executedSql) {
        String trimmed = sql.stripLeading().toUpperCase(Locale.ROOT);
        check(trimmed.startsWith("SELECT "), "Read-only login-ban path executed non-SELECT: " + sql);
        check(!trimmed.startsWith("PRAGMA "), "Read-only login-ban path executed PRAGMA: " + sql);
      }

      // 4) Unbanning via FairPlayBanStore.unban must immediately restore all entry points
      check(FairPlayBanStore.unban(conn, tempBanId, "gm"), "unban(tempBanId) must return true");
      check(FairPlayBanStore.unban(conn, permBanId, "gm"), "unban(permBanId) must return true");
      assertAllEntriesAllowed(conn, svc, 10L, 101L, 102L, 20_000L, "unbanned HeroTen");
      assertAllEntriesAllowed(conn, svc, 11L, 111L, 112L, 20_000L, "unbanned PermMixCase");
    }

    // 5) Account table without login column must gracefully fall back to numeric accountId
    String noLoginUrl = "jdbc:sqlite:" + dir.resolve("fp_acct_no_login_col.db").toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(noLoginUrl);
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      FairPlayBanStore.ensureSchema(conn);
      st.execute("INSERT INTO account VALUES (10, 0), (11, 0)");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'M10', 70, 1, NULL), (102, 10, 'A10', 65, 2, NULL),"
              + "(111, 11, 'M11', 70, 1, NULL), (112, 11, 'A11', 65, 2, NULL)");
      svc.saveSquad(conn, 10L, 101L, List.of(102L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
      FairPlayBanStore.ban(conn, "ACCOUNT", "10", 3600L, "numeric_id_ban", "gm");

      assertAllEntriesBlockedByAccountBan(conn, svc, 10L, 101L, 102L, "no-login-col numeric ban");
      check(
          svc.listEligibleCompanions(conn, 11L, 111L).size() == 1,
          "No-login-col unbanned account must work normally");
    }
    System.out.println("[PASS] p9_fairplay_bans ACCOUNT login-based bans");
  }

  @SuppressWarnings("deprecation")
  private static void assertAllEntriesBlockedByAccountBan(
      Connection conn,
      AltSquadCompanionService svc,
      long accountId,
      long leaderId,
      long companionId,
      String label)
      throws SQLException {
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.listEligibleCompanions(conn, accountId, leaderId),
        label + " must block listEligibleCompanions");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.saveSquad(conn, accountId, leaderId, List.of(companionId), List.of(TacticalRole.ROLE_ATTACKER_NEAR)),
        label + " must block saveSquad");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.loadSquad(conn, accountId, leaderId),
        label + " must block loadSquad");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.clearSquad(conn, accountId, leaderId),
        label + " must block clearSquad");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.triggerAssist(conn, accountId, leaderId, companionId, ActionDecision.SYNERGY_BURST, 1_000L, 5_000L),
        label + " must block triggerAssist");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.remainingCooldownMs(conn, accountId, leaderId, companionId, 1_000L),
        label + " must block 5-arg remainingCooldownMs");
    checkThrows(
        IllegalArgumentException.class,
        () -> svc.remainingCooldownMs(conn, leaderId, companionId, 1_000L),
        label + " must block 4-arg remainingCooldownMs");
    try {
      var bonus = svc.computeSquadBonus(conn, accountId, leaderId);
      check(
          bonus.activeCompanions() == 0 && bonus.attackBonusRate() == 0.0,
          label + " must zero computeSquadBonus when not throwing, got " + bonus);
    } catch (IllegalArgumentException expectedBeforePr2251) {
      // Expected on main prior to PR #2251 where computeSquadBonus delegates to loadSquad
    }
  }

  @SuppressWarnings("deprecation")
  private static void assertAllEntriesAllowed(
      Connection conn,
      AltSquadCompanionService svc,
      long accountId,
      long leaderId,
      long companionId,
      long nowMs,
      String label)
      throws SQLException {
    check(
        svc.listEligibleCompanions(conn, accountId, leaderId).size() == 1,
        label + " must allow listEligibleCompanions");
    check(
        svc.saveSquad(conn, accountId, leaderId, List.of(companionId), List.of(TacticalRole.ROLE_ATTACKER_NEAR))
                .size()
            == 1,
        label + " must allow saveSquad");
    check(svc.loadSquad(conn, accountId, leaderId).size() == 1, label + " must allow loadSquad");
    var triggered =
        svc.triggerAssist(conn, accountId, leaderId, companionId, ActionDecision.BASIC_COMBO, nowMs, 5_000L);
    check(triggered.nextReadyAtMs() == nowMs + 5_000L, label + " must allow triggerAssist");
    check(
        svc.remainingCooldownMs(conn, accountId, leaderId, companionId, nowMs + 1_000L) == 4_000L,
        label + " must allow 5-arg remainingCooldownMs");
    check(
        svc.remainingCooldownMs(conn, leaderId, companionId, nowMs + 1_000L) == 4_000L,
        label + " must allow 4-arg remainingCooldownMs");
    check(
        svc.computeSquadBonus(conn, accountId, leaderId).activeCompanions() == 1,
        label + " must restore computeSquadBonus");
    svc.clearSquad(conn, accountId, leaderId);
    check(svc.loadSquad(conn, accountId, leaderId).isEmpty(), label + " must allow clearSquad");
  }

  private static void verifyFairPlayCharacterBans(Path dir, AltSquadCompanionService svc)
      throws Exception {
    String url = "jdbc:sqlite:" + dir.resolve("fp_char_bans.db").toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        Statement st = conn.createStatement()) {
      createStandardTables(st);
      st.execute("INSERT INTO account VALUES (10, 'hero', 0)");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'Leader', 70, 1, NULL),"
              + "(102, 10, 'AltOk', 70, 2, NULL),"
              + "(103, 10, 'AltPermBan', 70, 3, NULL),"
              + "(104, 10, 'AltTempBan', 70, 4, NULL),"
              + "(105, 10, 'AltExpiredBan', 70, 2, NULL),"
              + "(106, 10, 'BannedLeader', 70, 1, NULL)");

      // Save squad with 102 and 103 before banning 103
      svc.saveSquad(
          conn,
          10L,
          101L,
          List.of(102L, 103L, 105L),
          List.of(TacticalRole.ROLE_ATTACKER_NEAR, TacticalRole.ROLE_DEFENDER_NEAR, TacticalRole.ROLE_SUPPORTER));

      st.execute(
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) VALUES "
              + "(" + NOW_SEC + ", 0, 'CHARACTER', '103', 'perm_alt', 'gm', 1),"
              + "(" + NOW_SEC + ", " + (NOW_SEC + 1800) + ", 'CHARACTER', '104', 'temp_alt', 'gm', 1),"
              + "(" + (NOW_SEC - 3600) + ", " + (NOW_SEC - 30) + ", 'CHARACTER', '105', 'exp_alt', 'gm', 1),"
              + "(" + NOW_SEC + ", 0, 'CHARACTER', '106', 'perm_leader', 'gm', 1)");

      // listEligibleCompanions excludes 103, 104, 106; keeps 102 and 105
      List<Long> eligibleIds =
          svc.listEligibleCompanions(conn, 10L, 101L).stream()
              .map(CompanionMember::characterId)
              .toList();
      check(
          eligibleIds.equals(List.of(102L, 105L)),
          "listEligibleCompanions must exclude banned alts and keep expired-ban alt, got " + eligibleIds);

      // saveSquad rejects banned companions 103 and 104
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 10L, 101L, List.of(103L), List.of(TacticalRole.ROLE_ATTACKER_NEAR)),
          "Permanently banned companion must be rejected by saveSquad");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 10L, 101L, List.of(104L), List.of(TacticalRole.ROLE_ATTACKER_NEAR)),
          "Temporarily banned companion must be rejected by saveSquad");

      // Banned leader 106 rejected on all paths
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.listEligibleCompanions(conn, 10L, 106L),
          "Banned leader must be rejected by listEligibleCompanions");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.loadSquad(conn, 10L, 106L),
          "Banned leader must be rejected by loadSquad");

      // loadSquad skips newly banned companion 103 while keeping 102 and 105
      List<Long> loadedIds =
          svc.loadSquad(conn, 10L, 101L).stream().map(CompanionMember::characterId).toList();
      check(
          loadedIds.equals(List.of(102L, 105L)),
          "loadSquad must skip banned companion 103, got " + loadedIds);

      // triggerAssist rejects banned companion 103, succeeds for 102 and expired-ban 105
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.triggerAssist(conn, 10L, 101L, 103L, ActionDecision.BASIC_COMBO, 1_000L, 5_000L),
          "triggerAssist must reject banned companion");
      var okTrig = svc.triggerAssist(conn, 10L, 101L, 105L, ActionDecision.GUARD_AND_HEAL, 1_000L, 5_000L);
      check(okTrig.nextReadyAtMs() == 6_000L, "Expired-ban companion assist must succeed");
    }
    System.out.println("[PASS] p9_fairplay_bans CHARACTER permanent/temp/expired");
  }

  private static void verifyNonPositiveLevelRejected(Path dir, AltSquadCompanionService svc)
      throws Exception {
    String url = "jdbc:sqlite:" + dir.resolve("level_bounds.db").toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'Main', 70, 1, NULL),"
              + "(102, 10, 'ValidLv1', 1, 2, NULL),"
              + "(103, 10, 'ZeroLv', 0, 3, NULL),"
              + "(104, 10, 'NegLv', -10, 4, NULL)");

      List<Long> eligibleIds =
          svc.listEligibleCompanions(conn, 10L, 101L).stream()
              .map(CompanionMember::characterId)
              .toList();
      check(
          eligibleIds.equals(List.of(102L)),
          "listEligibleCompanions must exclude level <= 0, got " + eligibleIds);

      checkThrows(
          IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 10L, 101L, List.of(103L), List.of(TacticalRole.ROLE_ATTACKER_NEAR)),
          "level=0 companion must be rejected by saveSquad");
      checkThrows(
          IllegalArgumentException.class,
          () -> svc.saveSquad(conn, 10L, 101L, List.of(104L), List.of(TacticalRole.ROLE_ATTACKER_NEAR)),
          "level<0 companion must be rejected by saveSquad");

      svc.saveSquad(conn, 10L, 101L, List.of(102L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
      st.execute("INSERT INTO p14_alt_squad_preset VALUES (101, 1, 103, 'ROLE_DEFENDER_NEAR')");
      st.execute("INSERT INTO p14_alt_squad_preset VALUES (101, 2, 104, 'ROLE_SUPPORTER')");
      List<Long> loadedIds =
          svc.loadSquad(conn, 10L, 101L).stream().map(CompanionMember::characterId).toList();
      check(
          loadedIds.equals(List.of(102L)),
          "loadSquad must skip level <= 0 companions, got " + loadedIds);
    }
    System.out.println("[PASS] level <= 0 rejection across list/save/load");
  }

  private static void verifyTableUniqueConstraintAndAtomicRollback(
      Path dir, AltSquadCompanionService svc) throws Exception {
    String url = "jdbc:sqlite:" + dir.resolve("unique_atomic.db").toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'Main', 70, 1, NULL),"
              + "(102, 10, 'Alt1', 70, 2, NULL),"
              + "(103, 10, 'AltZero', 0, 3, NULL)");

      svc.saveSquad(conn, 10L, 101L, List.of(102L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));

      // Table-level UNIQUE(leader_character_id, companion_character_id) must reject duplicate pair
      checkThrows(
          SQLException.class,
          () -> st.execute("INSERT INTO p14_alt_squad_preset VALUES (101, 1, 102, 'ROLE_SUPPORTER')"),
          "p14_alt_squad_preset must enforce UNIQUE(leader_character_id, companion_character_id)");

      // Failed saveSquad inside WriteTxn must preserve existing preset untouched
      checkThrows(
          IllegalArgumentException.class,
          () ->
              svc.saveSquad(
                  conn,
                  10L,
                  101L,
                  List.of(102L, 103L),
                  List.of(TacticalRole.ROLE_DEFENDER_NEAR, TacticalRole.ROLE_SUPPORTER)),
          "saveSquad with invalid companion must fail");
      var loaded = svc.loadSquad(conn, 10L, 101L);
      check(
          loaded.size() == 1
              && loaded.get(0).characterId() == 102L
              && loaded.get(0).role() == TacticalRole.ROLE_ATTACKER_NEAR,
          "Failed saveSquad must leave prior squad intact, got " + loaded);
    }
    System.out.println("[PASS] UNIQUE(leader_character_id, companion_character_id) & atomic rollback");
  }

  private static void verifyLoadSquadDedupCapDirtyRoleAndSelfGuard(
      Path dir, AltSquadCompanionService svc) throws Exception {
    String url = "jdbc:sqlite:" + dir.resolve("legacy_dirty.db").toAbsolutePath();
    try (Connection conn = DriverManager.getConnection(url);
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "level INTEGER NOT NULL, class_id INTEGER NOT NULL, delete_at TEXT)");
      // Simulate legacy p14_alt_squad_preset without UNIQUE constraint
      st.execute(
          "CREATE TABLE p14_alt_squad_preset ("
              + "leader_character_id INTEGER NOT NULL, "
              + "slot INTEGER NOT NULL, "
              + "companion_character_id INTEGER NOT NULL, "
              + "tactical_role TEXT NOT NULL, "
              + "PRIMARY KEY(leader_character_id, slot))");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'Main', 70, 1, NULL),"
              + "(102, 10, 'Alt1', 70, 2, NULL),"
              + "(103, 10, 'Alt2', 69, 3, NULL),"
              + "(104, 10, 'Alt3', 68, 4, NULL),"
              + "(105, 10, 'Alt4', 67, 2, NULL),"
              + "(106, 10, 'Alt5', 66, 3, NULL)");

      // Dirty role on slot 0, duplicate 102 on slot 2, plus > 3 distinct companions (102,103,104,105,106)
      st.execute(
          "INSERT INTO p14_alt_squad_preset VALUES "
              + "(101, 0, 102, 'CORRUPTED_ROLE_XYZ'),"
              + "(101, 1, 102, 'ROLE_ATTACKER_NEAR'),"
              + "(101, 2, 102, 'ROLE_SUPPORTER'),"
              + "(101, 3, 103, ''),"
              + "(101, 4, 103, 'ROLE_DEFENDER_NEAR'),"
              + "(101, 5, 104, 'ROLE_SUPPORTER'),"
              + "(101, 6, 105, 'ROLE_ATTACKER_FAR'),"
              + "(101, 7, 106, 'ROLE_ATTACKER_NEAR')");

      var loaded = svc.loadSquad(conn, 10L, 101L);
      List<Long> ids = loaded.stream().map(CompanionMember::characterId).toList();
      check(
          ids.equals(List.of(102L, 103L, 104L)),
          "loadSquad must skip dirty roles, deduplicate, and cap at MAX_COMPANIONS=3, got " + ids);
      check(
          loaded.get(0).role() == TacticalRole.ROLE_ATTACKER_NEAR
              && loaded.get(1).role() == TacticalRole.ROLE_DEFENDER_NEAR
              && loaded.get(2).role() == TacticalRole.ROLE_SUPPORTER,
          "loadSquad must keep first valid role per companion");

      // Corrupted self-companion row must still throw IllegalStateException even when 3 valid rows exist
      st.execute("INSERT INTO p14_alt_squad_preset VALUES (101, 8, 101, 'ROLE_ATTACKER_NEAR')");
      checkThrows(
          IllegalStateException.class,
          () -> svc.loadSquad(conn, 10L, 101L),
          "Self companion row must throw IllegalStateException");
    }
    System.out.println("[PASS] loadSquad dedup, MAX_COMPANIONS cap, dirty tactical_role & self-guard");
  }

  private static void verifyReadOnlyZeroDdlAndPragma(Path dir, AltSquadCompanionService svc)
      throws Exception {
    Path dbFile = dir.resolve("ro_full_schema.db");
    try (Connection init = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toAbsolutePath());
        Statement st = init.createStatement()) {
      createStandardTables(st);
      st.execute("INSERT INTO account VALUES (10, 'ro_hero', 0)");
      st.execute(
          "INSERT INTO game_character VALUES "
              + "(101, 10, 'Main', 70, 1, NULL),"
              + "(102, 10, 'AltOk', 68, 2, NULL),"
              + "(103, 10, 'AltBanned', 68, 3, NULL)");
      st.execute(
          "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
              + "VALUES (" + NOW_SEC + ", 0, 'CHARACTER', '103', 'banned', 'gm', 1)");
      svc.saveSquad(init, 10L, 101L, List.of(102L), List.of(TacticalRole.ROLE_ATTACKER_NEAR));
    }

    List<String> executedSql = new ArrayList<>();
    try (Connection raw =
        DriverManager.getConnection("jdbc:sqlite:file:" + dbFile.toAbsolutePath() + "?mode=ro")) {
      Connection roConn = spyReadOnlyConnection(raw, executedSql);
      var eligible = svc.listEligibleCompanions(roConn, 10L, 101L);
      check(
          eligible.size() == 1 && eligible.get(0).characterId() == 102L,
          "Read-only listEligibleCompanions must filter banned alt without DDL/PRAGMA");
      var loaded = svc.loadSquad(roConn, 10L, 101L);
      check(
          loaded.size() == 1 && loaded.get(0).characterId() == 102L,
          "Read-only loadSquad must work without DDL/PRAGMA");
      check(
          svc.remainingCooldownMs(roConn, 10L, 101L, 102L, 1_000L) == 0L,
          "Read-only 5-arg remainingCooldownMs must work without DDL/PRAGMA");
    }

    check(!executedSql.isEmpty(), "Expected read-only SELECT queries to be recorded");
    for (String sql : executedSql) {
      String trimmed = sql.stripLeading().toUpperCase(Locale.ROOT);
      check(trimmed.startsWith("SELECT "), "Read-only path executed non-SELECT SQL: " + sql);
      check(!trimmed.startsWith("PRAGMA "), "Read-only path must not execute PRAGMA: " + sql);
    }
    System.out.println("[PASS] read-only zero-DDL and zero-PRAGMA with ban tables present");
  }

  private static Connection spyReadOnlyConnection(Connection delegate, List<String> sqlLog) {
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              if ("prepareStatement".equals(method.getName())
                  && args != null
                  && args.length > 0
                  && args[0] instanceof String s) {
                sqlLog.add(s);
              } else if ("createStatement".equals(method.getName())) {
                throw new AssertionError(
                    "Read-only path must not call createStatement() (use PreparedStatement SELECT)");
              }
              return method.invoke(delegate, args);
            });
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path p : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
