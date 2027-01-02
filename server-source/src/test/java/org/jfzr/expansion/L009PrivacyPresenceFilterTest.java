/* 【模块职责】独立回归验证 L009PrivacyPresenceFilter 的全账号小号好友清理、5类可见性过滤、短TTL缓存失效、防枚举限流与脱敏逻辑。
 * 【上游入口与下游输出】创建临时 SQLite 库，调用 L009PrivacyPresenceFilter 全部公开方法并逐项断言。
 * 【线程模型与不变量】单测独立临时库并在 finally 中清理状态与临时文件；不修改任何仓库数据库或共享源码。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L009PrivacyPresenceFilter 后编译并运行本类 main。
 */

package org.jfzr.expansion;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
      testFailClosedAndFeatureToggle(db);
      testConcurrentEpochPreventsToctouBackfill(db);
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
      st.execute("""
          CREATE TABLE IF NOT EXISTS p12_mentor_binding (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            regist_id INTEGER NOT NULL DEFAULT 0,
            mentor_id INTEGER NOT NULL,
            apprentice_id INTEGER NOT NULL,
            status TEXT NOT NULL DEFAULT 'PENDING',
            milestone_points INTEGER NOT NULL DEFAULT 0,
            graduation_claimed INTEGER NOT NULL DEFAULT 0,
            break_requester_id INTEGER NOT NULL DEFAULT 0,
            break_requested_at INTEGER NOT NULL DEFAULT 0,
            break_expires_at INTEGER NOT NULL DEFAULT 0,
            title TEXT NOT NULL DEFAULT '',
            message TEXT NOT NULL DEFAULT '',
            time_type INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS l009_mentor_break_deny_cooldown (
            binding_id INTEGER NOT NULL,
            requester_id INTEGER NOT NULL,
            deny_count INTEGER NOT NULL DEFAULT 0,
            cooldown_until INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (binding_id, requester_id)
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
      // Active mentor binding with pending break request between A1 and B2, pending apply B1->A2,
      // and unrelated active mentor binding A1->C1.
      long nowSec = now / 1_000L;
      st.execute("INSERT INTO p12_mentor_binding("
          + "id, mentor_id, apprentice_id, status, break_requester_id, break_requested_at, break_expires_at, updated_at) VALUES "
          + "(11, 301, 304, 'ACTIVE', 301, " + nowSec + ", " + (nowSec + 3600) + ", " + nowSec + "),"
          + "(12, 303, 302, 'PENDING', 0, 0, 0, " + nowSec + "),"
          + "(13, 301, 305, 'ACTIVE', 0, 0, 0, " + nowSec + ")");
      st.execute("INSERT INTO l009_mentor_break_deny_cooldown("
          + "binding_id, requester_id, deny_count, cooldown_until, updated_at) VALUES "
          + "(11, 301, 1, " + (nowSec + 600) + ", " + nowSec + "),"
          + "(13, 301, 1, " + (nowSec + 600) + ", " + nowSec + ")");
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

      int remainingAbMentorActiveOrPending = countRows(conn,
          "SELECT COUNT(*) FROM p12_mentor_binding WHERE id IN (11, 12) "
              + "AND (status IN ('ACTIVE', 'PENDING') OR break_requester_id <> 0 OR break_expires_at <> 0)");
      check(remainingAbMentorActiveOrPending == 0,
          "active/pending mentor bindings and pending break requests between A and B must be cleared");

      int remainingAbDenyCooldown = countRows(conn,
          "SELECT COUNT(*) FROM l009_mentor_break_deny_cooldown WHERE binding_id = 11");
      check(remainingAbDenyCooldown == 0, "mentor break deny cooldown for A<->B binding must be purged");

      int unrelatedAcMentor = countRows(conn,
          "SELECT COUNT(*) FROM p12_mentor_binding WHERE id = 13 AND status = 'ACTIVE'");
      check(unrelatedAcMentor == 1, "unrelated A<->C mentor binding must remain ACTIVE");
      int unrelatedAcCooldown = countRows(conn,
          "SELECT COUNT(*) FROM l009_mentor_break_deny_cooldown WHERE binding_id = 13");
      check(unrelatedAcCooldown == 1, "unrelated A<->C mentor cooldown must remain intact");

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

      // Red-team: OP_ADD_BEST_FRIEND and social reply opcodes must also be blocked uniformly.
      int[] guardedSocialOpcodes = {
        P12FriendMentorService.OP_ADD_BEST_FRIEND,
        P12FriendMentorService.OP_RESPONSE_ADD_FRIEND,
        P12FriendMentorService.OP_RESP_ADD_BEST_FRIEND,
        P12FriendMentorService.OP_APPLY_MENTOR,
        P12FriendMentorService.OP_REPLY_MENTOR
      };
      for (int op : guardedSocialOpcodes) {
        GuardDecision blockedOp = filter.evaluateSocialActionGuard(conn, ACCT_B, ACCT_A, op);
        check(!blockedOp.allowed()
                && blockedOp.rejectResultCode() == blockedSearch.rejectResultCode()
                && blockedOp.reason().equals(blockedSearch.reason()),
            "blocked opcode " + op + " must be uniformly rejected");
        check(filter.evaluateSocialActionGuard(conn, ACCT_B, ACCT_C, op).allowed(),
            "non-blocked opcode " + op + " must remain allowed");
      }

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

  private void testFailClosedAndFeatureToggle(Database db) throws Exception {
    // Red-team Fail-Closed: null db, null connection, and closed connection must hide target.
    Connection closedConn = db.open();
    closedConn.close();
    L009PrivacyPresenceFilter fresh = new L009PrivacyPresenceFilter(
        System::currentTimeMillis, 3_000L, 60_000L, 5, 5, 5);
    check(!fresh.checkTownAoiVisible((Database) null, ACCT_A, ACCT_C),
        "null Database must fail-closed to hidden in town AOI");
    check(!fresh.checkTownAoiVisible((Connection) null, ACCT_A, ACCT_C),
        "null Connection must fail-closed to hidden in town AOI");
    check(!fresh.checkTownAoiVisible(closedConn, ACCT_A, ACCT_C),
        "closed connection must fail-closed to hidden without throwing");
    check(fresh.isBlockedInDb(null, ACCT_A, ACCT_C),
        "isBlockedInDb with null connection must fail-closed to true");
    check(fresh.isBlockedInDb(closedConn, ACCT_A, ACCT_C),
        "isBlockedInDb with closed connection must fail-closed to true");

    // Transient DB error must NOT poison cache for healthy non-blocked pair (A, C).
    try (Connection healthyConn = db.open()) {
      check(fresh.checkTownAoiVisible(healthyConn, ACCT_A, ACCT_C),
          "healthy connection must immediately recover visibility for non-blocked pair A<->C");
      check(!fresh.isBlockedInDb(healthyConn, ACCT_A, ACCT_C),
          "isBlockedInDb on healthy connection must return false for non-blocked pair A<->C");
    }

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

  private void testConcurrentEpochPreventsToctouBackfill(Database db) throws Exception {
    AtomicLong fakeNow = new AtomicLong(500_000L);
    L009PrivacyPresenceFilter filter = new L009PrivacyPresenceFilter(
        fakeNow::get, 3_000L, 60_000L, 10, 10, 10);

    // Ensure A and C start unblocked.
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_friend_relation WHERE character_id = 301 AND target_name = 'CaseyMain' "
          + "AND relation_type = 'BLOCKED'");
    }

    CountDownLatch readerEnteredDb = new CountDownLatch(1);
    CountDownLatch writerPurged = new CountDownLatch(1);
    ExecutorService pool = Executors.newSingleThreadExecutor();
    try (Connection readerRawConn = db.open(); Connection writerConn = db.open()) {
      Connection delayedReaderConn = (Connection) Proxy.newProxyInstance(
          Connection.class.getClassLoader(),
          new Class<?>[] {Connection.class},
          (proxy, method, args) -> {
            if ("prepareStatement".equals(method.getName())) {
              readerEnteredDb.countDown();
              if (!writerPurged.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting for writer purge");
              }
            }
            return method.invoke(readerRawConn, args);
          });

      long epochBefore = filter.currentPairEpoch(ACCT_A, ACCT_C);
      Future<Boolean> staleReadFuture = pool.submit(
          () -> filter.isMutuallyBlockedCached(delayedReaderConn, ACCT_A, ACCT_C));

      check(readerEnteredDb.await(5, TimeUnit.SECONDS), "reader thread must enter DB lookup");
      // Writer executes purgeFriendlyRelations inside uncommitted block flow -> bumps epoch.
      filter.purgeFriendlyRelations(writerConn, ACCT_A, ACCT_C);
      long epochAfterPurge = filter.currentPairEpoch(ACCT_A, ACCT_C);
      check(epochAfterPurge > epochBefore, "purgeFriendlyRelations must advance pair epoch");

      // Release reader before DB block row is committed -> reader observes stale false.
      writerPurged.countDown();
      boolean staleResult = staleReadFuture.get(5, TimeUnit.SECONDS);
      check(!staleResult, "in-flight stale read before commit observes old unblocked state");

      // Now commit the block row in DB and call invalidatePairAfterCommit.
      try (Statement st = writerConn.createStatement()) {
        st.execute("INSERT OR REPLACE INTO p12_friend_relation("
            + "character_id, target_name, relation_type, memo, updated_at) "
            + "VALUES (301, 'CaseyMain', 'BLOCKED', '', 500000)");
      }
      // Even BEFORE invalidatePairAfterCommit, stale false must NOT have been cached because epoch changed!
      check(!filter.checkTownAoiVisible(writerConn, ACCT_C, ACCT_A),
          "stale pre-purge read must NOT poison cache; fresh read must see newly committed block");

      // Verify invalidatePairAfterCommit advances epoch and invalidates cache after unblock commit.
      long epochBeforeCommitHook = filter.currentPairEpoch(ACCT_A, ACCT_C);
      try (Statement st = writerConn.createStatement()) {
        st.execute("DELETE FROM p12_friend_relation WHERE character_id = 301 AND target_name = 'CaseyMain' "
            + "AND relation_type = 'BLOCKED'");
      }
      filter.invalidatePairAfterCommit(ACCT_A, ACCT_C);
      check(filter.currentPairEpoch(ACCT_A, ACCT_C) > epochBeforeCommitHook,
          "invalidatePairAfterCommit must advance pair epoch");
      check(filter.checkTownAoiVisible(writerConn, ACCT_C, ACCT_A),
          "invalidatePairAfterCommit must immediately reflect committed unblock");
    } finally {
      pool.shutdownNow();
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
