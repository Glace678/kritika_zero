/* 【模块职责】复现并回归验证 L074 账号级黑名单与禁言全生命周期防逃逸守卫胶囊（VULN-C03/C04/C05）。
 * 【上游入口与下游输出】在临时合成 SQLite 数据库上调用 L074_IdentityLifecycleGuard 与 FriendLedger，输出断言统计。
 * 【线程模型与不变量】所有测试在 /tmp 临时库独立执行并清理；不触碰真实存档，确保 SQLite 故障严格 Fail-Closed。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L074_IdentityLifecycleGuard 或接线点后编译运行本类 main 方法。
 */

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import org.jfzr.data.Database;
import org.jfzr.redteam.guards.L074_IdentityLifecycleGuard;
import org.jfzr.social.community.FriendLedger;

public final class L074_ChatWhisperChannelFuzzTest_PR1337 {
  private static final long NOW_SEC = 1_760_000_000L;
  private static final long SEVEN_DAYS_SEC = 7L * 24L * 3600L;
  private static final long SEVENTY_TWO_HOURS_SEC = 72L * 3600L;
  private static int assertions;

  private L074_ChatWhisperChannelFuzzTest_PR1337() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l074-identity-lifecycle-");
    try {
      verifyVulnC03SoftDeleteBypassAndGuard(workDir.resolve("c03.db"));
      verifyVulnC04RenameCollisionPreservesBlocked(workDir.resolve("c04.db"));
      verifyVulnC05PurgePreservesMuteBlockAndProtectsInnocent(workDir.resolve("c05.db"));
      verifyEdgeCasesAndFailClosed(workDir.resolve("edge.db"));
      System.out.println(
          "L074_IDENTITY_LIFECYCLE_GUARD_OK: assertions="
              + assertions
              + " [VULN-C03 soft-delete, VULN-C04 rename-merge, VULN-C05 72h-purge+innocent, edge+fail-closed]");
    } finally {
      cleanupDir(workDir);
    }
  }

  private static void verifyVulnC03SoftDeleteBypassAndGuard(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT INTO account(id, login) VALUES (100, 'victim'), (200, 'attacker')");
        st.execute(
            "INSERT INTO game_character(id, account_id, name, delete_at) VALUES "
                + "(10, 100, 'VictimMain', NULL), "
                + "(20, 200, 'TrollMain', NULL), "
                + "(21, 200, 'TrollAlt', NULL)");
        st.execute(
            "INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) "
                + "VALUES (10, 'TrollMain', 'BLOCKED', 'spam', 1000)");

        check(
            FriendLedger.isBlockedBetweenAccounts(conn, 100L, 200L),
            "baseline: active block should hold before soft delete");
        check(
            L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(db, 100L, 200L),
            "guard: active block should hold before soft delete");

        // Attacker soft-deletes TrollMain and switches to TrollAlt
        st.execute("UPDATE game_character SET delete_at = '2026-12-31T00:00:00' WHERE id = 20");
        check(
            FriendLedger.isBlockedBetweenAccounts(conn, 100L, 200L),
            "fixed VULN-C03: FriendLedger still blocks account after soft delete");
        check(
            L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(db, 100L, 200L),
            "guard VULN-C03: account block still holds for alt after blocked char soft delete");
        check(
            L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(db, 200L, 100L),
            "guard VULN-C03: symmetric block check holds in reverse direction");

        // Blocker also soft-deletes VictimMain
        st.execute("UPDATE game_character SET delete_at = '2026-12-31T00:00:00' WHERE id = 10");
        check(
            L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(conn, 100L, 200L),
            "guard VULN-C03: block still holds even when blocker character is soft-deleted");
      }
    }
  }

  private static void verifyVulnC04RenameCollisionPreservesBlocked(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        // Case A: oldName=BLOCKED collides with newName=FRIEND -> must stay BLOCKED
        // Case B: oldName=FRIEND collides with newName=BLOCKED -> must stay BLOCKED
        // Case C: bidirectional conflict (char 10 blocks oldName while char 20 blocks Victim)
        // Case D: non-colliding rename preserves original relation_type
        // Case E: BEST_FRIEND rows are never downgraded or renamed
        st.execute(
            "INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) VALUES "
                + "(10, 'TrollOld', 'BLOCKED', 'blocked-note', 1000), "
                + "(10, 'FriendlyAlias', 'FRIEND', 'friend-note', 1000), "
                + "(11, 'TrollOld', 'FRIEND', 'friend-note', 1000), "
                + "(11, 'FriendlyAlias', 'BLOCKED', 'blocked-note', 1000), "
                + "(12, 'TrollOld', 'BLOCKED', 'solo-block', 1000), "
                + "(13, 'TrollOld', 'BEST_FRIEND', 'login-ref', 1000), "
                + "(14, 'TrollOld', 'BLOCKED', 'blocked-note', 1000), "
                + "(14, 'FriendlyAlias', 'BEST_FRIEND', 'best-ref', 1000), "
                + "(20, 'VictimMain', 'BLOCKED', 'reverse-block', 1000)");

        int merged =
            L074_IdentityLifecycleGuard.resolveRenameRelationMerge(
                conn, "TrollOld", "FriendlyAlias", 2000L);
        check(merged >= 3, "rename merge should update colliding and non-colliding rows");

        check(
            "BLOCKED".equals(queryRelationType(conn, 10, "FriendlyAlias")),
            "guard VULN-C04 Case A: old=BLOCKED + new=FRIEND must retain BLOCKED");
        check(
            queryRelationType(conn, 10, "TrollOld") == null,
            "guard VULN-C04 Case A: stale oldName row must be removed");
        check(
            "BLOCKED".equals(queryRelationType(conn, 11, "FriendlyAlias")),
            "guard VULN-C04 Case B: old=FRIEND + new=BLOCKED must retain BLOCKED");
        check(
            queryRelationType(conn, 11, "TrollOld") == null,
            "guard VULN-C04 Case B: stale oldName row must be removed");
        check(
            "BLOCKED".equals(queryRelationType(conn, 12, "FriendlyAlias")),
            "guard VULN-C04 Case D: non-colliding BLOCKED row must rename cleanly");
        check(
            "BEST_FRIEND".equals(queryRelationType(conn, 13, "TrollOld")),
            "guard VULN-C04 Case E: non-colliding BEST_FRIEND row must remain untouched");
        check(
            "BEST_FRIEND".equals(queryRelationType(conn, 14, "FriendlyAlias")),
            "guard VULN-C04 Case E: colliding BEST_FRIEND target must not be downgraded");
        check(
            "BLOCKED".equals(queryRelationType(conn, 20, "VictimMain")),
            "guard VULN-C04 Case C: reverse-direction BLOCKED row must remain intact");
      }
    }
  }

  private static void verifyVulnC05PurgePreservesMuteBlockAndProtectsInnocent(Path dbPath)
      throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      seedBaseSchema(db);
      long muteUntil = NOW_SEC + SEVEN_DAYS_SEC;
      long afterPurgeNow = NOW_SEC + SEVENTY_TWO_HOURS_SEC + 60L;
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO account(id, login) VALUES "
                + "(100, 'victim'), (200, 'troll'), (300, 'innocent')");
        st.execute(
            "INSERT INTO game_character(id, account_id, name, delete_at) VALUES "
                + "(10, 100, 'VictimMain', NULL), "
                + "(20, 200, 'BannedName', '2026-12-01T00:00:00'), "
                + "(21, 200, 'TrollAlt', NULL)");
        st.execute(
            "INSERT INTO p9_character_mutes(character_id, mute_until, updated_at, updated_by) "
                + "VALUES (20, "
                + muteUntil
                + ", "
                + NOW_SEC
                + ", 'gm_audit')");
        st.execute(
            "INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) "
                + "VALUES (10, 'BannedName', 'BLOCKED', 'harassment', "
                + NOW_SEC
                + ")");

        // Snapshot before 72h physical purge, then delete expired character row
        L074_IdentityLifecycleGuard.snapshotBeforePurge(conn, 20L, 200L, afterPurgeNow);
        st.execute("DELETE FROM game_character WHERE id = 20");

        // 1) 7-day mute continues to silence TrollAlt on account 200
        check(
            L074_IdentityLifecycleGuard.isAccountSilencedWithAnchors(db, 200L, afterPurgeNow),
            "guard VULN-C05: 7-day mute must continue on account 200 after 72h purge");
        check(
            !L074_IdentityLifecycleGuard.isAccountSilencedWithAnchors(db, 200L, muteUntil + 1L),
            "guard VULN-C05: mute must expire once past mute_until");

        // 2) Account-level block continues between account 100 and account 200 (TrollAlt)
        check(
            L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(db, 100L, 200L),
            "guard VULN-C05: block must continue on TrollAlt after 72h purge");
        check(
            FriendLedger.isBlockedBetweenAccounts(conn, 100L, 200L),
            "wired VULN-C05: FriendLedger must read block anchor after 72h purge");

        // 3) Even with 0 remaining active characters on account 200, mute & block still hold
        st.execute("DELETE FROM game_character WHERE id = 21");
        check(
            L074_IdentityLifecycleGuard.isAccountSilencedWithAnchors(db, 200L, afterPurgeNow),
            "guard VULN-C05: mute anchor holds with 0 remaining characters");
        check(
            L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(db, 100L, 200L),
            "guard VULN-C05: block anchor holds with 0 remaining characters");

        // 4) Innocent player creates new character with the exact purged name 'BannedName'
        st.execute(
            "INSERT INTO game_character(id, account_id, name, delete_at) "
                + "VALUES (30, 300, 'BannedName', NULL)");
        check(
            !L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(db, 100L, 300L),
            "guard VULN-C05: innocent player reusing purged name must NOT be blocked");
        check(
            !L074_IdentityLifecycleGuard.isAccountSilencedWithAnchors(db, 300L, afterPurgeNow),
            "guard VULN-C05: innocent player reusing purged name must NOT be muted");
      }
    }
  }

  private static void verifyEdgeCasesAndFailClosed(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      // Missing tables -> safe false for valid distinct accounts
      check(
          !L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(db, 100L, 200L),
          "edge: missing tables should return false");
      check(
          !L074_IdentityLifecycleGuard.isAccountSilencedWithAnchors(db, 200L, NOW_SEC),
          "edge: missing mute tables should return false");

      // Invalid / empty account IDs and self checks
      check(
          !L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(db, 0L, 200L),
          "edge: empty accountA=0 must return false");
      check(
          !L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(db, 100L, -5L),
          "edge: negative accountB must return false");
      check(
          !L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(db, 100L, 100L),
          "edge: same account must return false");
      check(
          !L074_IdentityLifecycleGuard.isAccountSilencedWithAnchors(db, 0L, NOW_SEC),
          "edge: empty accountId=0 mute check must return false");

      // Null database/connection -> Fail-Closed (true)
      check(
          L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(
              (Database) null, 100L, 200L),
          "fail-closed: null Database must return blocked=true");
      check(
          L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(
              (Connection) null, 100L, 200L),
          "fail-closed: null Connection must return blocked=true");
      check(
          L074_IdentityLifecycleGuard.isAccountSilencedWithAnchors((Database) null, 200L, NOW_SEC),
          "fail-closed: null Database mute check must return silenced=true");
    }

    // Closed Database -> SQLException -> Fail-Closed (true)
    Database closedDb = new Database(dbPath.toString());
    closedDb.close();
    check(
        L074_IdentityLifecycleGuard.isBlockedBetweenAccountsIgnoreSoftDelete(closedDb, 100L, 200L),
        "fail-closed: closed Database SQLException must return blocked=true");
    check(
        L074_IdentityLifecycleGuard.isAccountSilencedWithAnchors(closedDb, 200L, NOW_SEC),
        "fail-closed: closed Database SQLException must return silenced=true");
  }

  private static void seedBaseSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS account (id INTEGER PRIMARY KEY, login TEXT UNIQUE)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, "
              + "account_id INTEGER NOT NULL, "
              + "name TEXT NOT NULL, "
              + "delete_at TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_friend_relation ("
              + "character_id INTEGER NOT NULL, "
              + "target_name TEXT NOT NULL, "
              + "relation_type TEXT NOT NULL, "
              + "memo TEXT NOT NULL DEFAULT '', "
              + "updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, target_name))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_character_mutes ("
              + "character_id INTEGER PRIMARY KEY, "
              + "mute_until INTEGER NOT NULL, "
              + "updated_at INTEGER NOT NULL, "
              + "updated_by TEXT NOT NULL)");
    }
  }

  private static String queryRelationType(Connection conn, int characterId, String targetName)
      throws Exception {
    String sql =
        "SELECT relation_type FROM p12_friend_relation WHERE character_id = ? AND target_name = ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, targetName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L074_ChatWhisperChannelFuzzTest failed: " + label);
    }
  }

  private static void cleanupDir(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // Best-effort temp cleanup
        }
      });
    }
  }
}
