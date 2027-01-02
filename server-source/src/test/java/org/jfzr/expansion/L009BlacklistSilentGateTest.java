/* 【模块职责】独立回归验证 L009BlacklistSilentGate 在 5 条社交链路的双向静默隔离与不变量。
 * 【上游入口与下游输出】使用临时 SQLite 库直测 L009BlacklistSilentGate，无 JUnit 依赖。
 * 【线程模型与不变量】单进程独立临时库，测试后自动清理；断言 0 写入、0 占锁、无状态差分。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增社交链路或修改闸门契约后同步补齐对应断言。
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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;
import org.jfzr.economy.ChatSync;
import org.jfzr.expansion.l009.L009BlacklistSilentGate;
import org.jfzr.expansion.l009.L009BlacklistSilentGate.Action;
import org.jfzr.expansion.l009.L009BlacklistSilentGate.Channel;
import org.jfzr.expansion.l009.L009BlacklistSilentGate.DirectReplyMode;
import org.jfzr.expansion.l009.L009BlacklistSilentGate.GateDecision;

public final class L009BlacklistSilentGateTest {
  private static final long ACC_A = 101L;
  private static final long ACC_B = 202L;
  private static final long ACC_C = 303L;

  private static final int ALICE_MAIN = 1001;
  private static final int ALICE_ALT = 1002;
  private static final int BOB_MAIN = 2001;
  private static final int BOB_ALT = 2002;
  private static final int BOB_DELETED = 2003;
  private static final int CHARLIE_MAIN = 3001;

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l009-silent-gate-test-");
    Path dbPath = tempDir.resolve("l009.db");
    try (Database db = new Database(dbPath.toString())) {
      seedSchemaAndPlayers(db);
      L009BlacklistSilentGate gate = new L009BlacklistSilentGate(true, true);

      verifyUnblockedAllFivePathsAllow(db, gate);
      verifySoftDeletedCharacterIgnored(db, gate);

      insertBlock(db, ALICE_MAIN, "BobMain");

      verifyBidirectionalMainAndAltIntercept(db, gate);
      verifyWhisperSideChannelEquivalence(db, gate);
      verifyNonExistentTargetEquivalenceAndDirectReplyMode(db, gate);
      verifyPartyNoSideEffects(db, gate);
      verifyTradeNoSlotLock(db, gate);
      verifySocialApplySilentSwallowAndZeroRows(db, gate);
      verifyAuditTableBootstrappedAndNonBlocking(db, gate);
      verifyAuditLazyOncePerDatabaseZeroHotPathDdl(tempDir);
      verifyFailClosedOnBrokenConnection(db, gate);
      verifyDisableSwitchForRollback(db);
      System.out.println("L009BlacklistSilentGateTest OK");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void seedSchemaAndPlayers(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT NOT NULL UNIQUE, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "delete_at TEXT)");
      st.execute(
          "CREATE TABLE p12_friend_relation ("
              + "character_id INTEGER NOT NULL, target_name TEXT NOT NULL, "
              + "relation_type TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, target_name))");
      st.execute(
          "CREATE TABLE p12_best_friend_relation ("
              + "character_id INTEGER NOT NULL, target_login TEXT NOT NULL, "
              + "memo TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, "
              + "PRIMARY KEY (character_id, target_login))");
      st.execute(
          "CREATE TABLE p12_mentor_binding ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, mentor_id INTEGER NOT NULL, "
              + "apprentice_id INTEGER NOT NULL, status TEXT NOT NULL)");

      st.execute("INSERT INTO account(id, login) VALUES (101, 'acc_a'), (202, 'acc_b'), (303, 'acc_c')");
      st.execute(
          "INSERT INTO game_character(id, account_id, name, delete_at) VALUES "
              + "(1001, 101, 'AliceMain', NULL),"
              + "(1002, 101, 'AliceAlt', NULL),"
              + "(2001, 202, 'BobMain', NULL),"
              + "(2002, 202, 'BobAlt', NULL),"
              + "(2003, 202, 'BobDeleted', '2026-01-01T00:00:00Z'),"
              + "(3001, 303, 'Charlie', NULL)");
    }
  }

  private static void insertBlock(Database db, int blockerCharId, String blockedName)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO p12_friend_relation(character_id, target_name, relation_type, memo, updated_at) "
                + "VALUES (?, ?, 'BLOCKED', '', ?)")) {
      ps.setInt(1, blockerCharId);
      ps.setString(2, blockedName);
      ps.setLong(3, System.currentTimeMillis());
      ps.executeUpdate();
    }
  }

  private static void verifyUnblockedAllFivePathsAllow(Database db, L009BlacklistSilentGate gate)
      throws Exception {
    try (Connection conn = db.open()) {
      assertAllowed(gate.evaluateWhisper(conn, BOB_MAIN, "AliceMain", true), Channel.WHISPER);
      assertAllowed(gate.evaluatePartyInvite(conn, BOB_MAIN, List.of(BOB_MAIN), "AliceMain"), Channel.PARTY_INVITE);
      assertAllowed(gate.evaluatePartyJoin(conn, BOB_MAIN, List.of(ALICE_MAIN)), Channel.PARTY_JOIN);
      assertAllowed(gate.evaluateTradeRequest(conn, BOB_MAIN, "AliceMain"), Channel.TRADE_REQUEST);
      assertAllowed(gate.evaluateTradeRequestByIds(conn, BOB_MAIN, ALICE_MAIN), Channel.TRADE_REQUEST);
      assertAllowed(gate.evaluateSocialApply(conn, ACC_B, ACC_A), Channel.SOCIAL_APPLY);
    }
  }

  private static void verifySoftDeletedCharacterIgnored(Database db, L009BlacklistSilentGate gate)
      throws Exception {
    try (Connection conn = db.open()) {
      check(gate.resolveAccountIdByCharacterId(conn, BOB_DELETED).isEmpty(), "deleted char id must not resolve");
      check(gate.resolveAccountIdByCharacterName(conn, "BobDeleted").isEmpty(), "deleted char name must not resolve");
      check(gate.resolveAccountIdByCharacterId(conn, ALICE_MAIN).orElse(-1L) == ACC_A, "active char id must resolve");
      check(gate.resolveAccountIdByCharacterName(conn, "AliceAlt").orElse(-1L) == ACC_A, "active alt name must resolve");
    }
  }

  private static void verifyBidirectionalMainAndAltIntercept(
      Database db, L009BlacklistSilentGate gate) throws Exception {
    int[][] pairs = {
      {BOB_MAIN, ALICE_MAIN},
      {ALICE_MAIN, BOB_MAIN},
      {BOB_ALT, ALICE_ALT},
      {ALICE_ALT, BOB_ALT},
      {BOB_ALT, ALICE_MAIN},
      {ALICE_ALT, BOB_MAIN}
    };
    String[][] namePairs = {
      {"BobMain", "AliceMain"},
      {"AliceMain", "BobMain"},
      {"BobAlt", "AliceAlt"},
      {"AliceAlt", "BobAlt"},
      {"BobAlt", "AliceMain"},
      {"AliceAlt", "BobMain"}
    };
    try (Connection conn = db.open()) {
      for (int i = 0; i < pairs.length; i++) {
        int actor = pairs[i][0];
        int target = pairs[i][1];
        String targetName = namePairs[i][1];
        assertSilentDrop(gate.evaluateWhisper(conn, actor, targetName, true), Channel.WHISPER);
        assertSilentDrop(gate.evaluatePartyInvite(conn, actor, List.of(actor), targetName), Channel.PARTY_INVITE);
        assertSilentDrop(gate.evaluatePartyJoin(conn, actor, List.of(target)), Channel.PARTY_JOIN);
        assertSilentDrop(gate.evaluateTradeRequest(conn, actor, targetName), Channel.TRADE_REQUEST);
        assertSilentDrop(gate.evaluateTradeRequestByIds(conn, actor, target), Channel.TRADE_REQUEST);
        assertSilentSwallowOk(gate.evaluateSocialApplyByCharIds(conn, actor, target));
        assertSilentSwallowOk(gate.evaluateSocialApplyByCharName(conn, actor, targetName));
      }
      assertAllowed(gate.evaluateWhisper(conn, CHARLIE_MAIN, "AliceMain", true), Channel.WHISPER);
      assertAllowed(gate.evaluateTradeRequest(conn, CHARLIE_MAIN, "BobAlt"), Channel.TRADE_REQUEST);
    }
  }

  private static void verifyWhisperSideChannelEquivalence(
      Database db, L009BlacklistSilentGate gate) {
    GateDecision blockedOnline = gate.evaluateWhisper(db, BOB_MAIN, "AliceMain", true);
    GateDecision blockedAltOnline = gate.evaluateWhisper(db, BOB_ALT, "AliceAlt", true);
    GateDecision unblockedOffline = gate.evaluateWhisper(db, BOB_MAIN, "Charlie", false);
    GateDecision unknownTarget = gate.evaluateWhisper(db, BOB_MAIN, "NoSuchPlayer", false);

    check(blockedOnline.equals(unblockedOffline), "blocked online whisper must match offline whisper");
    check(blockedAltOnline.equals(unblockedOffline), "blocked alt whisper must match offline whisper");
    check(blockedOnline.equals(unknownTarget), "blocked whisper must match unknown target");
    check(blockedOnline.whisperStatus() == ChatSync.Status.TARGET_OFFLINE, "whisper status must not expose BLOCKED");
    check(!blockedOnline.deliverToTarget() && !blockedOnline.echoToSender(), "whisper must not deliver or echo");
    check(blockedOnline.directReplyMode() == DirectReplyMode.NONE && !blockedOnline.requiresDirectReply(),
        "whisper intercept must not request c2s_direct_reply pseudo-ok");
  }

  private static void verifyNonExistentTargetEquivalenceAndDirectReplyMode(
      Database db, L009BlacklistSilentGate gate) throws Exception {
    try (Connection conn = db.open()) {
      // Party invite: blocked vs nonexistent vs soft-deleted must be 100% indistinguishable.
      GateDecision partyBlocked = gate.evaluatePartyInvite(conn, BOB_MAIN, List.of(BOB_MAIN), "AliceMain");
      GateDecision partyNonExistent = gate.evaluatePartyInvite(conn, BOB_MAIN, List.of(BOB_MAIN), "GhostPlayer999");
      GateDecision partyDeleted = gate.evaluatePartyInvite(conn, BOB_MAIN, List.of(BOB_MAIN), "BobDeleted");
      check(partyBlocked.equals(partyNonExistent),
          "nonexistent party invitee must return identical decision to blocked target");
      check(partyBlocked.equals(partyDeleted),
          "soft-deleted party invitee must return identical decision to blocked target");
      check(partyBlocked.directReplyMode() == DirectReplyMode.PSEUDO_OK_NO_LEAK
              && partyBlocked.directReplyOpcode() == L009BlacklistSilentGate.OP_DIRECT_REPLY_PARTY_INVITE
              && partyBlocked.directReplyOpcode() == 57821
              && partyBlocked.requiresDirectReply(),
          "party invite intercept must carry c2s_direct_reply 57821 pseudo-ok mode");

      // Unknown inviter / party member character ID must Fail-Closed in isCharBlockedWithAccount.
      GateDecision unknownInviter = gate.evaluatePartyInvite(conn, 999_999, List.of(999_999), "Charlie");
      check(unknownInviter.equals(partyBlocked),
          "unknown inviter char ID must Fail-Closed identically to blocked party invite");
      GateDecision unknownPartyMember = gate.evaluatePartyJoin(conn, CHARLIE_MAIN, List.of(999_999));
      assertSilentDrop(unknownPartyMember, Channel.PARTY_JOIN);
      check(unknownPartyMember.directReplyMode() == DirectReplyMode.PSEUDO_OK_NO_LEAK
              && unknownPartyMember.directReplyOpcode() == 7209
              && unknownPartyMember.requiresDirectReply(),
          "party join intercept must carry c2s_direct_reply 7209 pseudo-ok mode");

      // Trade request: blocked vs nonexistent vs soft-deleted must be 100% indistinguishable.
      GateDecision tradeBlocked = gate.evaluateTradeRequest(conn, BOB_MAIN, "AliceMain");
      GateDecision tradeNonExistent = gate.evaluateTradeRequest(conn, BOB_MAIN, "GhostPlayer999");
      GateDecision tradeDeleted = gate.evaluateTradeRequest(conn, BOB_MAIN, "BobDeleted");
      check(tradeBlocked.equals(tradeNonExistent),
          "nonexistent trade target must return identical decision to blocked target");
      check(tradeBlocked.equals(tradeDeleted),
          "soft-deleted trade target must return identical decision to blocked target");
      check(tradeBlocked.directReplyMode() == DirectReplyMode.PSEUDO_OK_NO_LEAK
              && tradeBlocked.directReplyOpcode() == 26749
              && tradeBlocked.requiresDirectReply(),
          "trade request intercept must carry c2s_direct_reply 26749 pseudo-ok mode");

      // Social apply by name: blocked vs nonexistent must be 100% indistinguishable.
      GateDecision socialBlocked = gate.evaluateSocialApplyByCharName(conn, BOB_MAIN, "AliceMain");
      GateDecision socialNonExistent = gate.evaluateSocialApplyByCharName(conn, BOB_MAIN, "GhostPlayer999");
      check(socialBlocked.equals(socialNonExistent),
          "nonexistent social apply target must return identical decision to blocked target");
      check(socialBlocked.directReplyMode() == DirectReplyMode.PSEUDO_OK_NO_LEAK
              && socialBlocked.directReplyOpcode() == 31748
              && socialBlocked.requiresDirectReply(),
          "social apply intercept must carry c2s_direct_reply 31748 pseudo-ok mode");

      // Direct reply opcode registry helper sanity check.
      check(L009BlacklistSilentGate.isDirectReplyOpcode(57821)
              && L009BlacklistSilentGate.isDirectReplyOpcode(7209)
              && L009BlacklistSilentGate.isDirectReplyOpcode(26749)
              && L009BlacklistSilentGate.isDirectReplyOpcode(31748),
          "all four c2s_direct_reply opcodes must be recognized");
    }
  }

  private static void verifyAuditLazyOncePerDatabaseZeroHotPathDdl(Path tempDir) throws Exception {
    Path freshDbPath = tempDir.resolve("l009_ddl_count.db");
    try (Database freshDb = new Database(freshDbPath.toString())) {
      seedSchemaAndPlayers(freshDb);
      insertBlock(freshDb, ALICE_MAIN, "BobMain");
      L009BlacklistSilentGate gate = new L009BlacklistSilentGate(true, true);

      AtomicInteger createTableDdlCount = new AtomicInteger();
      AtomicInteger insertCount = new AtomicInteger();
      try (Connection rawConn = freshDb.open()) {
        Connection countingConn = wrapCountingConnection(rawConn, createTableDdlCount, insertCount);
        for (int i = 0; i < 5; i++) {
          GateDecision d = gate.evaluateTradeRequest(countingConn, BOB_MAIN, "AliceMain");
          assertSilentDrop(d, Channel.TRADE_REQUEST);
        }
      }
      check(createTableDdlCount.get() == 1,
          "expected exactly 1 lazy CREATE TABLE DDL across 5 audit writes, got " + createTableDdlCount.get());
      check(insertCount.get() == 5,
          "expected 5 hot-path audit INSERT statements, got " + insertCount.get());

      // Pre-initialized Database instance executes 0 DDL on subsequent hot-path calls.
      Path preInitDbPath = tempDir.resolve("l009_preinit_ddl.db");
      try (Database preInitDb = new Database(preInitDbPath.toString())) {
        seedSchemaAndPlayers(preInitDb);
        insertBlock(preInitDb, ALICE_MAIN, "BobMain");
        L009BlacklistSilentGate.ensureAuditTableInitialized(preInitDb);
        AtomicInteger hotPathDdlCount = new AtomicInteger();
        AtomicInteger hotPathInsertCount = new AtomicInteger();
        try (Connection rawConn = preInitDb.open()) {
          Connection countingConn = wrapCountingConnection(rawConn, hotPathDdlCount, hotPathInsertCount);
          for (int i = 0; i < 4; i++) {
            assertSilentDrop(gate.evaluateTradeRequest(countingConn, BOB_MAIN, "AliceMain"), Channel.TRADE_REQUEST);
          }
        }
        check(hotPathDdlCount.get() == 0,
            "expected 0 DDL in hot path after ensureAuditTableInitialized(db), got " + hotPathDdlCount.get());
        check(hotPathInsertCount.get() == 4,
            "expected 4 hot-path INSERTs after pre-init, got " + hotPathInsertCount.get());
      }
    }
  }

  private static Connection wrapCountingConnection(
      Connection delegate, AtomicInteger createTableDdlCount, AtomicInteger insertCount) {
    return (Connection) Proxy.newProxyInstance(
        Connection.class.getClassLoader(),
        new Class<?>[] {Connection.class},
        (proxy, method, args) -> {
          if ("createStatement".equals(method.getName()) && (args == null || args.length == 0)) {
            Statement rawSt = (Statement) method.invoke(delegate, args);
            return Proxy.newProxyInstance(
                Statement.class.getClassLoader(),
                new Class<?>[] {Statement.class},
                (stProxy, stMethod, stArgs) -> {
                  if ("execute".equals(stMethod.getName()) && stArgs != null && stArgs.length > 0
                      && stArgs[0] instanceof String sql
                      && sql.toUpperCase().contains("CREATE TABLE")) {
                    createTableDdlCount.incrementAndGet();
                  }
                  return stMethod.invoke(rawSt, stArgs);
                });
          }
          if ("prepareStatement".equals(method.getName()) && args != null && args.length > 0
              && args[0] instanceof String sql
              && sql.toUpperCase().contains("INSERT INTO " + L009BlacklistSilentGate.AUDIT_TABLE.toUpperCase())) {
            insertCount.incrementAndGet();
          }
          return method.invoke(delegate, args);
        });
  }

  private static void verifyPartyNoSideEffects(Database db, L009BlacklistSilentGate gate) {
    Set<Integer> partyMembers = new HashSet<>(List.of(CHARLIE_MAIN, ALICE_MAIN));
    Map<String, Integer> pendingInvites = new HashMap<>();
    Map<String, Integer> pendingJoins = new HashMap<>();

    GateDecision inviteDecision = gate.evaluatePartyInvite(db, CHARLIE_MAIN, partyMembers, "BobAlt");
    assertSilentDrop(inviteDecision, Channel.PARTY_INVITE);
    if (inviteDecision.mutateState()) {
      pendingInvites.put("BobAlt", CHARLIE_MAIN);
    }
    check(pendingInvites.isEmpty(), "blocked party invite must not write pendingInvites");

    boolean autoAccept = true;
    GateDecision joinDecision = gate.evaluatePartyJoin(db, BOB_ALT, partyMembers);
    assertSilentDrop(joinDecision, Channel.PARTY_JOIN);
    if (joinDecision.mutateState()) {
      if (autoAccept) {
        partyMembers.add(BOB_ALT);
      } else {
        pendingJoins.put("party#BobAlt", BOB_ALT);
      }
    }
    check(!partyMembers.contains(BOB_ALT), "blocked requester must not auto-join party");
    check(pendingJoins.isEmpty(), "blocked requester must not enter pendingJoins");
  }

  private static void verifyTradeNoSlotLock(Database db, L009BlacklistSilentGate gate) {
    Map<String, String> pendingByTarget = new HashMap<>();
    GateDecision tradeByName = gate.evaluateTradeRequest(db, BOB_ALT, "AliceMain");
    assertSilentDrop(tradeByName, Channel.TRADE_REQUEST);
    if (tradeByName.mutateState()) {
      pendingByTarget.put("AliceMain", "tr-bob-1");
    }
    GateDecision tradeById = gate.evaluateTradeRequestByIds(db, ALICE_ALT, BOB_MAIN);
    assertSilentDrop(tradeById, Channel.TRADE_REQUEST);
    if (tradeById.mutateState()) {
      pendingByTarget.put("BobMain", "tr-alice-1");
    }
    check(pendingByTarget.isEmpty(), "blocked trade must never lock pendingByTarget");
  }

  private static void verifySocialApplySilentSwallowAndZeroRows(
      Database db, L009BlacklistSilentGate gate) throws Exception {
    try (Connection conn = db.open()) {
      GateDecision friendApply = gate.evaluateSocialApply(conn, ACC_B, ACC_A);
      GateDecision reverseApply = gate.evaluateSocialApply(conn, ACC_A, ACC_B);
      assertSilentSwallowOk(friendApply);
      assertSilentSwallowOk(reverseApply);
      check(friendApply.wireResultCode() == 0, "friend/mentor silent swallow must return Result=0");
      check(countRows(conn, "SELECT COUNT(*) FROM p12_friend_relation WHERE relation_type='FRIEND'") == 0,
          "blocked friend apply must insert 0 pending friend rows");
      check(countRows(conn, "SELECT COUNT(*) FROM p12_best_friend_relation") == 0,
          "blocked best friend apply must insert 0 rows");
      check(countRows(conn, "SELECT COUNT(*) FROM p12_mentor_binding") == 0,
          "blocked mentor apply must insert 0 rows");
    }
  }

  private static void verifyAuditTableBootstrappedAndNonBlocking(
      Database db, L009BlacklistSilentGate gate) throws Exception {
    try (Connection conn = db.open()) {
      int auditCount = countRows(conn, "SELECT COUNT(*) FROM " + L009BlacklistSilentGate.AUDIT_TABLE);
      check(auditCount > 0, "lazy audit table must record intercepted events");
    }
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DROP TABLE IF EXISTS " + L009BlacklistSilentGate.AUDIT_TABLE);
      st.execute("CREATE VIEW " + L009BlacklistSilentGate.AUDIT_TABLE + " AS SELECT 1 AS id");
      GateDecision decision = gate.evaluateTradeRequest(conn, BOB_MAIN, "AliceMain");
      assertSilentDrop(decision, Channel.TRADE_REQUEST);
      st.execute("DROP VIEW IF EXISTS " + L009BlacklistSilentGate.AUDIT_TABLE);
    }
  }

  private static void verifyFailClosedOnBrokenConnection(
      Database db, L009BlacklistSilentGate gate) throws Exception {
    Connection closed = db.open();
    closed.close();
    assertSilentDrop(gate.evaluateWhisper(closed, CHARLIE_MAIN, "AliceMain", true), Channel.WHISPER);
    assertSilentDrop(gate.evaluatePartyInvite(closed, CHARLIE_MAIN, "AliceMain"), Channel.PARTY_INVITE);
    assertSilentDrop(gate.evaluatePartyJoin(closed, CHARLIE_MAIN, List.of(ALICE_MAIN)), Channel.PARTY_JOIN);
    assertSilentDrop(gate.evaluateTradeRequest(closed, CHARLIE_MAIN, "AliceMain"), Channel.TRADE_REQUEST);
    assertSilentSwallowOk(gate.evaluateSocialApply(closed, ACC_C, ACC_A));
  }

  private static void verifyDisableSwitchForRollback(Database db) throws Exception {
    L009BlacklistSilentGate disabled = new L009BlacklistSilentGate(false, false);
    try (Connection conn = db.open()) {
      assertAllowed(disabled.evaluateWhisper(conn, BOB_MAIN, "AliceMain", true), Channel.WHISPER);
      assertAllowed(disabled.evaluatePartyInvite(conn, BOB_MAIN, "AliceMain"), Channel.PARTY_INVITE);
      assertAllowed(disabled.evaluatePartyJoin(conn, BOB_MAIN, List.of(ALICE_MAIN)), Channel.PARTY_JOIN);
      assertAllowed(disabled.evaluateTradeRequest(conn, BOB_MAIN, "AliceMain"), Channel.TRADE_REQUEST);
      assertAllowed(disabled.evaluateSocialApply(conn, ACC_B, ACC_A), Channel.SOCIAL_APPLY);
    }
  }

  private static void assertAllowed(GateDecision d, Channel expected) {
    check(d.channel() == expected, "channel mismatch");
    check(d.isAllowed() && d.action() == Action.ALLOW, "expected ALLOW for " + expected);
    check(d.mutateState() && d.deliverToTarget(), "ALLOW must permit state mutation and delivery");
  }

  private static void assertSilentDrop(GateDecision d, Channel expected) {
    check(d.channel() == expected, "channel mismatch");
    check(d.isSilentIntercept() && d.action() == Action.SILENT_DROP, "expected SILENT_DROP for " + expected);
    check(!d.mutateState() && !d.deliverToTarget() && !d.echoToSender(), "SILENT_DROP must block side effects");
  }

  private static void assertSilentSwallowOk(GateDecision d) {
    check(d.channel() == Channel.SOCIAL_APPLY, "channel mismatch");
    check(d.isSilentIntercept() && d.action() == Action.SILENT_SWALLOW_OK, "expected SILENT_SWALLOW_OK");
    check(d.wireResultCode() == 0 && !d.mutateState() && !d.deliverToTarget(), "SILENT_SWALLOW_OK invariant");
  }

  private static int countRows(Connection conn, String sql) throws Exception {
    try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L009 test failed: " + message);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
        try {
          Files.deleteIfExists(p);
        } catch (Exception ignored) {
          // Best-effort temp cleanup.
        }
      });
    } catch (Exception ignored) {
      // Best-effort temp cleanup.
    }
  }

  private L009BlacklistSilentGateTest() {}
}
