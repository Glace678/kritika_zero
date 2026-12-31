/* 【模块职责】独立回归验证 L009PrivacyPresenceFilter 的全账号小号好友清理、5类可见性过滤、短TTL缓存失效、防枚举限流与脱敏逻辑。
 * 【上游入口与下游输出】创建临时 SQLite 库，调用 L009PrivacyPresenceFilter 全部公开方法并逐项断言。
 * 【线程模型与不变量】单测独立临时库并在 finally 中清理状态与临时文件；不修改任何仓库数据库或共享源码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L009PrivacyPresenceFilter 后编译并运行本类 main。
 */

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.expansion.l009.L009PrivacyPresenceFilter;
import org.jfzr.expansion.l009.L009PrivacyPresenceFilter.GuardDecision;
import org.jfzr.feature.P12FriendMentorService;

public final class L009PrivacyPresenceFilterTest {
  private static final long ACCT_A = 9001L;
  private static final long ACCT_B = 9002L;
  private static final long ACCT_C = 9003L;

  private static final int CHAR_A1 = 301;
  private static final int CHAR_A2 = 302;
  private static final int CHAR_B1 = 303;
  private static final int CHAR_B2 = 304;
  private static final int CHAR_C1 = 305;

  private final AtomicInteger checks = new AtomicInteger();

  public static void main(String[] args) throws Exception {
    new L009PrivacyPresenceFilterTest().runAll();
  }

  private void runAll() throws Exception {
    Path tempDir = Files.createTempDirectory("l009-privacy-test-");
    Path dbPath = tempDir.resolve("l009_test.db");
    Database db = new Database(dbPath.toString());
    try {
      seedDatabase(db);
      testAccountWideFriendlyPurgeOnBlock(db);
      testVisibilityFiltersAndCacheInvalidation(db);
      testAntiEnumerationRateLimitAndSanitization(db);
      testSafeDegradationAndFeatureToggle(db);
      testMasterSwitchDegradation(db);
      testCacheInvalidationBoundaries(db);
      System.out.println("L009PrivacyPresenceFilterTest PASS (" + checks.get() + " checks)");
    } finally {
      L009PrivacyPresenceFilter.setEnabled(true);
      L009PrivacyPresenceFilter.shared().clearAllState();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("""
          CREATE TABLE IF NOT EXISTS p12_friend_relation (
            character_id INTEGER NOT NULL,
            target_name TEXT NOT NULL,
            relation_type TEXT NOT NULL,
            memo TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, target_name)
          )
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS p12_best_friend_relation (
            character_id INTEGER NOT NULL,
            target_login TEXT NOT NULL,
            memo TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, target_login)
          )
          """);
      st.execute("INSERT INTO account(id, login, banned) VALUES "
          + "(9001, 'AcctA', 0), (9002, 'AcctB', 0), (9003, 'AcctC', 0)");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level) VALUES "
          + "(301, 9001, 0, 'AliceMain', 10, 60),"
          + "(302, 9001, 1, 'AliceAlt', 20, 45),"
          + "(303, 9002, 0, 'BobMain', 10, 58),"
          + "(304, 9002, 1, 'BobAlt', 30, 40),"
          + "(305, 9003, 0, 'CaseyMain', 20, 55)");
    }
  }

  private void testAccountWideFriendlyPurgeOnBlock(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      long now = System.currentTimeMillis();
      // A1 <-> B1 mutual friends; A2 -> B1 pending apply; A1 <-> C1 unrelated mutual friends.
      st.execute("INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) VALUES "
          + "(301, 'BobMain', 'FRIEND', '', " + now + "),"
          + "(303, 'AliceMain', 'FRIEND', '', " + now + "),"
          + "(302, 'BobMain', 'FRIEND', '', " + now + "),"
          + "(301, 'CaseyMain', 'FRIEND', '', " + now + "),"
          + "(305, 'AliceMain', 'FRIEND', '', " + now + ")");
      // Account-wide best friend between AcctA and AcctB.
      st.execute("INSERT INTO p12_best_friend_relation(character_id, target_login, memo, updated_at) VALUES "
          + "(301, 'AcctB', '', " + now + "),"
          + "(303, 'AcctA', '', " + now + ")");
      // A2 blocks B2.
      st.execute("INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) VALUES "
          + "(302, 'BobAlt', 'BLOCKED', '', " + now + ")");

      List<Integer> affectedPeers =
          L009PrivacyPresenceFilter.purgeAccountWideFriendlyRelationsOnBlock(conn, ACCT_A, ACCT_B);
      check(affectedPeers.equals(List.of(CHAR_B1)),
          "expected affected peer [303], got " + affectedPeers);

      int remainingAbFriends = countRows(conn,
          "SELECT COUNT(*) FROM p12_friend_relation WHERE relation_type='FRIEND' "
              + "AND ((character_id IN (301, 302) AND target_name IN ('BobMain', 'BobAlt')) "
              + "  OR (character_id IN (303, 304) AND target_name IN ('AliceMain', 'AliceAlt')))");
      check(remainingAbFriends == 0, "expected 0 remaining FRIEND rows between A and B, got " + remainingAbFriends);

      int remainingAbBest = countRows(conn,
          "SELECT COUNT(*) FROM p12_best_friend_relation "
              + "WHERE (character_id IN (301, 302) AND target_login='AcctB') "
              + "   OR (character_id IN (303, 304) AND target_login='AcctA')");
      check(remainingAbBest == 0, "expected 0 remaining BEST_FRIEND rows between A and B, got " + remainingAbBest);

      int remainingAcFriends = countRows(conn,
          "SELECT COUNT(*) FROM p12_friend_relation WHERE relation_type='FRIEND' "
              + "AND ((character_id=301 AND target_name='CaseyMain') "
              + "  OR (character_id=305 AND target_name='AliceMain'))");
      check(remainingAcFriends == 2, "unrelated A<->C friendship must remain intact, got " + remainingAcFriends);
    }
  }

  private void testVisibilityFiltersAndCacheInvalidation(Database db) throws Exception {
    AtomicLong fakeNow = new AtomicLong(10_000L);
    L009PrivacyPresenceFilter filter = new L009PrivacyPresenceFilter(
        fakeNow::get, 3_000L, 60_000L, 3, 3, 3);

    try (Connection conn = db.open()) {
      // A2 blocked B2 in previous test -> ACCT_A and ACCT_B are mutually blocked.
      List<Long> visibleForA = filter.filterVisibleAccounts(conn, ACCT_A, List.of(ACCT_B, ACCT_C));
      check(visibleForA.equals(List.of(ACCT_C)), "expected only ACCT_C visible to ACCT_A, got " + visibleForA);

      List<Long> visibleForB = filter.filterVisibleAccounts(conn, ACCT_B, List.of(ACCT_A, ACCT_C));
      check(visibleForB.equals(List.of(ACCT_C)), "expected only ACCT_C visible to ACCT_B, got " + visibleForB);

      check(!filter.checkOtherPlayerDetailAllowed(conn, ACCT_B, ACCT_A),
          "blocked B must not view A detail");
      check(!filter.checkOtherPlayerDetailAllowed(conn, ACCT_A, ACCT_B),
          "blocker A must not view B detail");
      check(filter.checkOtherPlayerDetailAllowed(conn, ACCT_A, ACCT_C),
          "non-blocked C detail must be allowed");
      check(filter.checkOtherPlayerDetailAllowed(conn, ACCT_A, ACCT_A),
          "self detail must be allowed");

      check(!filter.checkPartyDirectoryVisible(conn, ACCT_B, List.of(ACCT_C, ACCT_A)),
          "party containing blocked member A must be hidden from B");
      check(filter.checkPartyDirectoryVisible(conn, ACCT_B, List.of(ACCT_C)),
          "party without blocked members must be visible");

      check(!filter.checkTownAoiVisible(conn, ACCT_B, ACCT_A),
          "blocked A must be hidden in town AOI (Connection)");
      check(!filter.checkTownAoiVisible(db, ACCT_B, ACCT_A),
          "blocked A must be hidden in town AOI (Database cached hot path)");
      check(filter.checkTownAoiVisible(db, ACCT_A, ACCT_C),
          "non-blocked C must be visible in town AOI");

      // Unblock in DB: cache should still return blocked until invalidatePair is called.
      try (Statement st = conn.createStatement()) {
        st.execute("DELETE FROM p12_friend_relation WHERE character_id=302 AND relation_type='BLOCKED'");
      }
      check(!filter.checkTownAoiVisible(conn, ACCT_B, ACCT_A),
          "cached block state should hold before invalidation or TTL expiry");

      // Explicit invalidation restores visibility immediately.
      filter.invalidatePair(ACCT_A, ACCT_B);
      check(filter.checkTownAoiVisible(conn, ACCT_B, ACCT_A),
          "invalidatePair must immediately restore town AOI visibility");
      check(filter.checkOtherPlayerDetailAllowed(conn, ACCT_B, ACCT_A),
          "invalidatePair must immediately restore detail visibility");
      check(filter.checkPartyDirectoryVisible(conn, ACCT_B, List.of(ACCT_A)),
          "invalidatePair must immediately restore party directory visibility");
    }
  }

  private void testAntiEnumerationRateLimitAndSanitization(Database db) throws Exception {
    AtomicLong fakeNow = new AtomicLong(100_000L);
    L009PrivacyPresenceFilter filter = new L009PrivacyPresenceFilter(
        fakeNow::get, 3_000L, 60_000L, 3, 3, 2);

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      // Re-add block A2 -> B2 to verify uniform rejection between block and rate-limit.
      st.execute("INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) "
          + "VALUES (302, 'BobAlt', 'BLOCKED', '', 100000)");
      filter.invalidatePair(ACCT_A, ACCT_B);

      GuardDecision blockedSearch = filter.evaluateSocialActionGuard(
          conn, ACCT_B, ACCT_A, P12FriendMentorService.OP_SEARCH_ACCOUNT);
      check(!blockedSearch.allowed() && blockedSearch.rejectResultCode() == 1,
          "blocked search must be rejected with Result=1");

      // Consume remaining OP_SEARCH_ACCOUNT quota for ACCT_B (1 used above, limit=3).
      check(filter.evaluateSocialActionGuard(
          conn, ACCT_B, ACCT_C, P12FriendMentorService.OP_SEARCH_ACCOUNT).allowed(),
          "2nd search within quota should pass");
      check(filter.evaluateSocialActionGuard(
          conn, ACCT_B, ACCT_C, P12FriendMentorService.OP_SEARCH_ACCOUNT).allowed(),
          "3rd search within quota should pass");
      GuardDecision rateLimitedSearch = filter.evaluateSocialActionGuard(
          conn, ACCT_B, ACCT_C, P12FriendMentorService.OP_SEARCH_ACCOUNT);
      check(!rateLimitedSearch.allowed()
              && rateLimitedSearch.rejectResultCode() == blockedSearch.rejectResultCode()
              && rateLimitedSearch.reason().equals(blockedSearch.reason()),
          "rate-limited rejection must be indistinguishable from blocked rejection");

      // OP_ADD_BLOCKING rate limit (limit=2).
      check(filter.evaluateSocialActionGuard(
          conn, ACCT_C, ACCT_B, P12FriendMentorService.OP_ADD_BLOCKING).allowed(),
          "1st add blocking within quota should pass");
      check(filter.evaluateSocialActionGuard(
          conn, ACCT_C, ACCT_A, P12FriendMentorService.OP_ADD_BLOCKING).allowed(),
          "2nd add blocking within quota should pass");
      GuardDecision rateLimitedBlock = filter.evaluateSocialActionGuard(
          conn, ACCT_C, ACCT_B, P12FriendMentorService.OP_ADD_BLOCKING);
      check(!rateLimitedBlock.allowed() && rateLimitedBlock.rejectResultCode() == 1,
          "3rd add blocking exceeding quota must be rejected");

      int auditRows = countRows(conn, "SELECT COUNT(*) FROM l009_enum_rate_audit");
      check(auditRows == 2, "expected 2 rate-limit audit rows, got " + auditRows);

      // Advance clock past window -> quota recovers.
      fakeNow.addAndGet(61_000L);
      check(filter.evaluateSocialActionGuard(
          conn, ACCT_B, ACCT_C, P12FriendMentorService.OP_SEARCH_ACCOUNT).allowed(),
          "search quota must recover after sliding window expires");

      // Verify sanitizeLookupReply strips internal TargetOidAccount in both allowed & rejected modes.
      Map<String, Object> allowedReply = new HashMap<>();
      allowedReply.put("TargetAccountId", "AcctC");
      allowedReply.put("TargetOidAccount", ACCT_C);
      allowedReply.put("OidAccount", ACCT_C);
      L009PrivacyPresenceFilter.sanitizeLookupReply(allowedReply, true);
      check(!allowedReply.containsKey("TargetOidAccount") && !allowedReply.containsKey("OidAccount"),
          "allowed lookup reply must not expose TargetOidAccount or OidAccount");
      check("AcctC".equals(allowedReply.get("TargetAccountId")),
          "allowed lookup reply should preserve public TargetAccountId");

      Map<String, Object> rejectedReply = new HashMap<>();
      rejectedReply.put("TargetAccountId", "AcctA");
      rejectedReply.put("TargetOidAccount", ACCT_A);
      rejectedReply.put("OidPlayer", CHAR_A1);
      rejectedReply.put("Level", 60);
      L009PrivacyPresenceFilter.sanitizeLookupReply(rejectedReply, false);
      check(Integer.valueOf(1).equals(rejectedReply.get("Result")),
          "rejected reply must carry Result=1");
      check(!rejectedReply.containsKey("TargetOidAccount") && !rejectedReply.containsKey("OidPlayer")
              && !rejectedReply.containsKey("Level"),
          "rejected reply must strip internal identity and profile fields");
    }
  }

  private void testSafeDegradationAndFeatureToggle(Database db) throws Exception {
    // Closed connection must degrade safely in AOI hot path without throwing.
    Connection closedConn = db.open();
    closedConn.close();
    L009PrivacyPresenceFilter fresh = new L009PrivacyPresenceFilter(
        System::currentTimeMillis, 3_000L, 60_000L, 5, 5, 5);
    check(fresh.checkTownAoiVisible(closedConn, ACCT_A, ACCT_B),
        "closed connection must degrade safely to visible without throwing");

    // Feature toggle rollback disables filtering.
    try (Connection conn = db.open()) {
      L009PrivacyPresenceFilter.setEnabled(false);
      check(L009PrivacyPresenceFilter.isTownAoiVisible(conn, ACCT_B, ACCT_A),
          "disabling feature toggle must bypass AOI filter");
      check(L009PrivacyPresenceFilter.isOtherPlayerDetailAllowed(conn, ACCT_B, ACCT_A),
          "disabling feature toggle must bypass detail filter");
    } finally {
      L009PrivacyPresenceFilter.setEnabled(true);
    }
  }

  private void testMasterSwitchDegradation(Database db) throws Exception {
    String previous = System.getProperty(L009PrivacyPresenceFilter.PROP_ENABLED);
    try (Connection conn = db.open()) {
      L009PrivacyPresenceFilter.shared().clearAllState();
      L009PrivacyPresenceFilter.setEnabled(true);
      System.clearProperty(L009PrivacyPresenceFilter.PROP_ENABLED);
      check(L009PrivacyPresenceFilter.isEnabled(),
          "default master switch with runtime enabled=true must be enabled");

      // Warm cache with active block (A2 -> B2 exists from previous test).
      check(!L009PrivacyPresenceFilter.isTownAoiVisible(db, ACCT_B, ACCT_A),
          "blocked pair must be hidden before master switch disables L009");

      // Master switch false overrides runtime enabled=true across all entry points.
      System.setProperty(L009PrivacyPresenceFilter.PROP_ENABLED, "false");
      L009PrivacyPresenceFilter.setEnabled(true);
      check(!L009PrivacyPresenceFilter.isEnabled(),
          "-Djfzr.l009.enabled=false must disable isEnabled() even when runtime flag is true");
      check(L009PrivacyPresenceFilter.isTownAoiVisible(conn, ACCT_B, ACCT_A),
          "master switch false must bypass Connection AOI filter");
      check(L009PrivacyPresenceFilter.isTownAoiVisible(db, ACCT_B, ACCT_A),
          "master switch false must bypass cached Database AOI hot path");
      check(L009PrivacyPresenceFilter.isOtherPlayerDetailAllowed(conn, ACCT_B, ACCT_A),
          "master switch false must bypass detail filter");
      check(L009PrivacyPresenceFilter.isPartyDirectoryEntryVisible(conn, ACCT_B, List.of(ACCT_A)),
          "master switch false must bypass party directory filter");
      check(L009PrivacyPresenceFilter.filterVisibleAccountIds(conn, ACCT_B, List.of(ACCT_A, ACCT_C))
              .equals(List.of(ACCT_A, ACCT_C)),
          "master switch false must bypass filterVisibleAccountIds");
      check(L009PrivacyPresenceFilter.filterVisibleItems(
              conn, ACCT_B, List.of(ACCT_A, ACCT_C), Long::longValue)
              .equals(List.of(ACCT_A, ACCT_C)),
          "master switch false must bypass filterVisibleItems");
      check(L009PrivacyPresenceFilter.checkSocialActionGuard(
              conn, ACCT_B, ACCT_A, P12FriendMentorService.OP_SEARCH_ACCOUNT).allowed(),
          "master switch false must bypass social action guard");
      check(L009PrivacyPresenceFilter.purgeAccountWideFriendlyRelationsOnBlock(conn, ACCT_A, ACCT_B)
              .isEmpty(),
          "master switch false must bypass purgeAccountWideFriendlyRelationsOnBlock");

      // Whitespace-padded master switch values and runtime flag interaction.
      System.setProperty(L009PrivacyPresenceFilter.PROP_ENABLED, " false ");
      check(!L009PrivacyPresenceFilter.isEnabled(),
          "trimmed false master switch must disable isEnabled()");
      System.setProperty(L009PrivacyPresenceFilter.PROP_ENABLED, " true ");
      check(L009PrivacyPresenceFilter.isEnabled(),
          "trimmed true master switch with runtime flag true must enable isEnabled()");
      L009PrivacyPresenceFilter.setEnabled(false);
      check(!L009PrivacyPresenceFilter.isEnabled(),
          "runtime setEnabled(false) must still disable when master switch is true");
      L009PrivacyPresenceFilter.setEnabled(true);
      check(!L009PrivacyPresenceFilter.isTownAoiVisible(conn, ACCT_B, ACCT_A),
          "re-enabling both switches must restore active block filtering");
    } finally {
      L009PrivacyPresenceFilter.setEnabled(true);
      if (previous == null) {
        System.clearProperty(L009PrivacyPresenceFilter.PROP_ENABLED);
      } else {
        System.setProperty(L009PrivacyPresenceFilter.PROP_ENABLED, previous);
      }
    }
  }

  private void testCacheInvalidationBoundaries(Database db) throws Exception {
    AtomicLong fakeNow = new AtomicLong(200_000L);
    L009PrivacyPresenceFilter ttlFilter = new L009PrivacyPresenceFilter(
        fakeNow::get, 3_000L, 60_000L, 5, 5, 5);
    L009PrivacyPresenceFilter zeroTtlFilter = new L009PrivacyPresenceFilter(
        fakeNow::get, 0L, 60_000L, 5, 5, 5);

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      // Populate cache at t=200_000 (expiresAt=203_000) via (ACCT_A, ACCT_B).
      check(!ttlFilter.checkTownAoiVisible(conn, ACCT_A, ACCT_B),
          "initial lookup should cache blocked=true");
      check(!zeroTtlFilter.checkTownAoiVisible(conn, ACCT_A, ACCT_B),
          "zero-TTL filter should see active block");

      // Remove block in DB without invalidating cache yet.
      st.execute("DELETE FROM p12_friend_relation WHERE character_id=302 AND relation_type='BLOCKED'");

      // Zero-TTL filter observes unblock immediately.
      check(zeroTtlFilter.checkTownAoiVisible(conn, ACCT_A, ACCT_B),
          "zero-TTL filter must reflect DB unblock immediately without invalidation");

      // Non-positive and self-pair invalidations must be safe no-ops and preserve (ACCT_A, ACCT_B).
      ttlFilter.invalidatePair(0L, ACCT_B);
      ttlFilter.invalidatePair(ACCT_A, -1L);
      ttlFilter.invalidatePair(ACCT_A, ACCT_A);
      fakeNow.set(202_999L);
      check(!ttlFilter.checkTownAoiVisible(conn, ACCT_B, ACCT_A),
          "cache must hold at expiresAtMs - 1 despite invalidation no-ops");

      // At exact expiresAtMs boundary, entry expires and re-queries DB.
      fakeNow.set(203_000L);
      check(ttlFilter.checkTownAoiVisible(conn, ACCT_B, ACCT_A),
          "cache entry must expire at exact expiresAtMs boundary");

      // Re-insert block and verify reverse-order invalidatePair(B, A) clears entry cached as (A, B).
      st.execute("INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) "
          + "VALUES (302, 'BobAlt', 'BLOCKED', '', 203000)");
      check(ttlFilter.checkTownAoiVisible(conn, ACCT_A, ACCT_B),
          "cached unblocked=false should hold before explicit invalidation");
      ttlFilter.invalidatePair(ACCT_B, ACCT_A);
      check(!ttlFilter.checkTownAoiVisible(conn, ACCT_A, ACCT_B),
          "reverse-order invalidatePair(B, A) must clear cache populated via (A, B)");
      check(!ttlFilter.checkTownAoiVisible(conn, ACCT_B, ACCT_A),
          "symmetric lookup (B, A) must also see refreshed block state");
    }
  }

  private static int countRows(Connection conn, String sql) throws Exception {
    try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    checks.incrementAndGet();
  }
}
