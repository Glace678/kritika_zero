/* 【模块职责】独立回归验证 L009BlacklistSilentGate 在 5 条社交链路的双向静默隔离与不变量。
 * 【上游入口与下游输出】使用临时 SQLite 库直测 L009BlacklistSilentGate，无 JUnit 依赖。
 * 【线程模型与不变量】单进程独立临时库，测试后自动清理；断言 0 写入、0 占锁、无状态差分。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增社交链路或修改闸门契约后同步补齐对应断言。
 */

package org.jfzr.expansion;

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
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.ChatSync;
import org.jfzr.expansion.l009.L009BlacklistSilentGate;
import org.jfzr.expansion.l009.L009BlacklistSilentGate.Action;
import org.jfzr.expansion.l009.L009BlacklistSilentGate.Channel;
import org.jfzr.expansion.l009.L009BlacklistSilentGate.GateDecision;
import org.jfzr.expansion.l009.L009ExtensionRegistrar;
import org.jfzr.expansion.l009.L009PrivacyPresenceFilter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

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
      verifyPartyNoSideEffects(db, gate);
      verifyTradeNoSlotLock(db, gate);
      verifySocialApplySilentSwallowAndZeroRows(db, gate);
      verifyAuditTableBootstrappedAndNonBlocking(db, gate);
      verifyFailClosedOnBrokenConnection(db, gate);
      verifyDisableSwitchForRollback(db);
      verifyMasterAndSubSwitchHierarchy(db);
      verifySharedCacheInvalidationWithPrivacyFilter(db);
      verifyBaselineAdaptersAndAllChannelIndistinguishability(db);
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

  private static void verifyMasterAndSubSwitchHierarchy(Database db) throws Exception {
    try (Connection conn = db.open()) {
      // 1. 主开关关闭 + 子开关开启 => 强制关闭（含静默闸门、统一门面与隐私过滤层）
      System.setProperty(L009BlacklistSilentGate.MASTER_ENABLED_PROPERTY, "false");
      System.setProperty(L009BlacklistSilentGate.ENABLED_PROPERTY, "true");
      check(!L009BlacklistSilentGate.fromSystemProperties().isEnabled(),
          "master=false must force silent gate disabled even if sub=true");
      check(!L009BlacklistSilentGate.DEFAULT.isEnabled(),
          "DEFAULT instance must obey master=false");
      check(!L009ExtensionRegistrar.isSilentGateEnabled(),
          "L009ExtensionRegistrar must report disabled when master=false");
      check(!L009PrivacyPresenceFilter.isEnabled(),
          "L009PrivacyPresenceFilter must back off when master=false");
      assertAllowed(L009BlacklistSilentGate.gateWhisper(db, BOB_ALT, "AliceAlt", true), Channel.WHISPER);
      assertAllowed(L009BlacklistSilentGate.gateTradeBegin(conn, BOB_ALT, "AliceMain"), Channel.TRADE_REQUEST);
      assertAllowed(L009BlacklistSilentGate.gateSocialApply(conn, ACC_B, ACC_A), Channel.SOCIAL_APPLY);

      // 2. 主开关关闭 + 子开关关闭 => 强制关闭
      System.setProperty(L009BlacklistSilentGate.ENABLED_PROPERTY, "false");
      check(!L009BlacklistSilentGate.fromSystemProperties().isEnabled(),
          "master=false & sub=false must stay disabled");

      // 3. 主开关开启 + 子开关关闭 => 仅静默闸门精细关闭，隐私过滤层保持开启
      System.setProperty(L009BlacklistSilentGate.MASTER_ENABLED_PROPERTY, "true");
      System.setProperty(L009BlacklistSilentGate.ENABLED_PROPERTY, "false");
      check(!L009BlacklistSilentGate.fromSystemProperties().isEnabled(),
          "master=true & sub=false must disable silent gate");
      check(!L009ExtensionRegistrar.isSilentGateEnabled(),
          "facade must reflect sub-switch false");
      check(L009PrivacyPresenceFilter.isEnabled(),
          "privacy filter must remain enabled when master=true");
      assertAllowed(L009BlacklistSilentGate.gatePartyJoin(db, BOB_ALT, List.of(ALICE_MAIN)), Channel.PARTY_JOIN);

      // 4. 主开关开启 + 子开关开启 => 恢复拦截
      System.setProperty(L009BlacklistSilentGate.ENABLED_PROPERTY, "true");
      check(L009BlacklistSilentGate.fromSystemProperties().isEnabled(),
          "master=true & sub=true must enable silent gate");
      check(L009ExtensionRegistrar.isSilentGateEnabled(),
          "facade must report enabled when both switches are true");
      assertSilentDrop(L009BlacklistSilentGate.gateWhisper(db, BOB_ALT, "AliceAlt", true), Channel.WHISPER);
      assertSilentSwallowOk(L009BlacklistSilentGate.gateSocialApply(conn, ACC_B, ACC_A));
    } finally {
      System.clearProperty(L009BlacklistSilentGate.MASTER_ENABLED_PROPERTY);
      System.clearProperty(L009BlacklistSilentGate.ENABLED_PROPERTY);
    }
  }

  private static void verifySharedCacheInvalidationWithPrivacyFilter(Database db) throws Exception {
    L009PrivacyPresenceFilter.shared().clearAllState();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      check(!L009PrivacyPresenceFilter.isTownAoiVisible(conn, ACC_A, ACC_B),
          "blocked pair must populate shared privacy cache as hidden");
      st.execute("DELETE FROM p12_friend_relation WHERE relation_type='BLOCKED'");
      check(!L009PrivacyPresenceFilter.isTownAoiVisible(conn, ACC_A, ACC_B),
          "stale cache entry should remain before invalidation");
      L009ExtensionRegistrar.invalidateBlacklistCache(ACC_A, ACC_B);
      check(L009PrivacyPresenceFilter.isTownAoiVisible(conn, ACC_A, ACC_B),
          "facade invalidateBlacklistCache must immediately clear shared cache");
      assertAllowed(L009BlacklistSilentGate.gateSocialApply(conn, ACC_A, ACC_B), Channel.SOCIAL_APPLY);
    } finally {
      insertBlock(db, ALICE_MAIN, "BobMain");
      L009BlacklistSilentGate.clearSharedBlacklistCache();
    }
  }

  private static void verifyBaselineAdaptersAndAllChannelIndistinguishability(Database db)
      throws Exception {
    Session bobAltSession = new Session("s-bob-alt", null, Stage.GAME);
    bobAltSession.characterId(BOB_ALT);
    Session aliceAltSession = new Session("s-alice-alt", null, Stage.GAME);
    aliceAltSession.characterId(ALICE_ALT);
    P12WaveStateDao dao = new P12WaveStateDao(db);

    try (Connection conn = db.open()) {
      // 1. 私聊：跨账号小号双向拉黑与离线/未知目标完全不可区分
      GateDecision whisperBlocked = L009BlacklistSilentGate.gateWhisper(db, BOB_ALT, "AliceAlt", true);
      GateDecision whisperOffline = L009BlacklistSilentGate.gateWhisper(db, BOB_ALT, "Charlie", false);
      check(whisperBlocked.equals(whisperOffline), "adapter whisper blocked must equal offline");
      check(whisperBlocked.whisperStatus() == ChatSync.Status.TARGET_OFFLINE, "whisper must return TARGET_OFFLINE");

      // 2. 组队邀请与入队审批：双向拉黑静默丢弃且 wireResultCode=0（与正常受理不可区分）
      GateDecision inviteBlocked =
          L009BlacklistSilentGate.gatePartyInvite(db, bobAltSession, List.of(BOB_ALT), "AliceMain");
      GateDecision joinBySession =
          L009BlacklistSilentGate.gatePartyJoin(db, aliceAltSession, List.of(CHARLIE_MAIN, BOB_MAIN));
      GateDecision joinById =
          L009BlacklistSilentGate.gatePartyJoin(db, BOB_ALT, List.of(ALICE_ALT));
      assertSilentDrop(inviteBlocked, Channel.PARTY_INVITE);
      assertSilentDrop(joinBySession, Channel.PARTY_JOIN);
      assertSilentDrop(joinById, Channel.PARTY_JOIN);
      check(inviteBlocked.wireResultCode() == 0 && joinBySession.wireResultCode() == 0,
          "party silent drop must keep wireResultCode=0");

      // 3. 面对面交易（Live + 回退入口）：双向拉黑静默丢弃且 wireResultCode=0
      GateDecision tradeLive = L009BlacklistSilentGate.gateTradeBegin(conn, BOB_ALT, "AliceAlt");
      GateDecision tradeFallback = L009BlacklistSilentGate.gateTradeBegin(dao, ALICE_ALT, "BobMain");
      GateDecision tradeByIds = L009BlacklistSilentGate.gateTradeByIds(conn, BOB_ALT, ALICE_MAIN);
      assertSilentDrop(tradeLive, Channel.TRADE_REQUEST);
      assertSilentDrop(tradeFallback, Channel.TRADE_REQUEST);
      assertSilentDrop(tradeByIds, Channel.TRADE_REQUEST);
      check(tradeLive.wireResultCode() == 0 && tradeFallback.wireResultCode() == 0,
          "trade silent drop must keep wireResultCode=0");

      // 4. 好友/挚友/师徒申请：双向拉黑静默吞掉并返回 Result=0（与正常受理 wireResultCode 一致）
      GateDecision socialBlocked = L009BlacklistSilentGate.gateSocialApply(conn, ACC_B, ACC_A);
      GateDecision socialAllowed = L009BlacklistSilentGate.gateSocialApply(conn, ACC_C, ACC_A);
      assertSilentSwallowOk(socialBlocked);
      assertAllowed(socialAllowed, Channel.SOCIAL_APPLY);
      check(socialBlocked.wireResultCode() == socialAllowed.wireResultCode(),
          "social apply silent swallow wireResultCode must equal normal allow");

      // 5. null 依赖 / null 会话 fail-closed 静默丢弃
      assertSilentDrop(L009BlacklistSilentGate.gateWhisper(null, CHARLIE_MAIN, "AliceMain", true), Channel.WHISPER);
      assertSilentDrop(L009BlacklistSilentGate.gatePartyInvite(db, null, List.of(), "AliceMain"), Channel.PARTY_INVITE);
      assertSilentDrop(L009BlacklistSilentGate.gatePartyJoin(db, (Session) null, List.of(ALICE_MAIN)), Channel.PARTY_JOIN);
      assertSilentDrop(L009BlacklistSilentGate.gateTradeBegin((P12WaveStateDao) null, CHARLIE_MAIN, "AliceMain"), Channel.TRADE_REQUEST);
      assertSilentSwallowOk(L009BlacklistSilentGate.gateSocialApply(null, ACC_C, ACC_A));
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
