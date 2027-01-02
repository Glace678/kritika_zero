// 【模块职责】验证 FairPlayBanStore 事务后缓存屏障、实时复查开关、双账号匹配、角色目标规范化与大厅防误踢。
// 【上游入口与下游输出】直接覆盖 FairPlayBanStore 公开接口与嵌入式会话/SQLite 隔离库。
// 【线程模型与不变量】所有测试在独立临时目录执行并在 finally 中清理通道、复查状态与系统属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 FairPlayBanStore 缓存、匹配、规范化或 enforceDecision 后必跑本回归。
package org.jfzr.fairplay;

import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.Comparator;
import java.util.Map;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class FairPlayBanStoreConsistencyRegression {
  private static int assertions;

  private FairPlayBanStoreConsistencyRegression() {}

  private static void check(boolean condition, String label) {
    if (!condition) {
      throw new AssertionError("FAILED: " + label);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("fp-banstore-consistency-");
    try {
      verifySteadyStateNegativeCachePreserved(dir);
      verifyUncommittedTxnBarrierAndKickEpochBump(dir);
      verifyZeroLiveBanRecheckIntervalForcesDbLookup(dir);
      verifyNumericAccountIdMatching(dir);
      verifyCharacterTargetNormalizationAndValidation(dir);
      verifyLobbySafeEnforceDecisionFallback(dir);
      System.out.println("FairPlayBanStoreConsistencyRegression PASS assertions=" + assertions);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifySteadyStateNegativeCachePreserved(Path dir) throws Exception {
    String prevRecheck = System.getProperty("jfzr.p9.liveBanRecheckMs");
    System.setProperty("jfzr.p9.liveBanRecheckMs", "30000");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("steady-cache", ch, Stage.GAME);
    session.account("innocent_steady");
    try (Database db = new Database(dir.resolve("steady-cache.sqlite").toString())) {
      try (Connection conn = db.open()) {
        FairPlayBanStore.ban(conn, "ACCOUNT", "other_cheater", 3600L, "autocommit", "gm");
      }
      long lookupsBefore = FairPlayBanStore.liveBanRecheckDbLookups();
      for (int i = 0; i < 50; i++) {
        check(FairPlayBanStore.checkLiveSessionBan(db, session) == null, "steady session unbanned");
      }
      long lookupsAfter = FairPlayBanStore.liveBanRecheckDbLookups();
      check(
          lookupsAfter - lookupsBefore == 1L,
          "steady-state 30s negative cache performs exactly 1 DB lookup for 50 checks (got "
              + (lookupsAfter - lookupsBefore)
              + ")");
    } finally {
      restoreRecheckProp(prevRecheck);
      FairPlayBanStore.clearSessionRecheck(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyUncommittedTxnBarrierAndKickEpochBump(Path dir) throws Exception {
    String prevRecheck = System.getProperty("jfzr.p9.liveBanRecheckMs");
    System.setProperty("jfzr.p9.liveBanRecheckMs", "30000");
    EmbeddedChannel ch1 = new EmbeddedChannel();
    EmbeddedChannel ch2 = new EmbeddedChannel();
    Session s1 = new Session("txn-jdbc", ch1, Stage.GAME);
    Session s2 = new Session("txn-writetxn", ch2, Stage.GAME);
    s1.account("jdbc_victim");
    s2.account("writetxn_victim");
    try (Database db = new Database(dir.resolve("txn-barrier.sqlite").toString())) {
      try (Connection init = db.open()) {
        FairPlayBanStore.ensureSchema(init);
      }

      // 1. JDBC setAutoCommit(false): uncommitted ban -> checkLiveSessionBan returns null -> commit -> immediate hit
      try (Connection conn = db.open()) {
        conn.setAutoCommit(false);
        long banId = FairPlayBanStore.ban(conn, "ACCOUNT", "jdbc_victim", 3600L, "uncommitted", "gm");
        check(banId > 0L, "uncommitted jdbc ban returned banId");
        check(
            FairPlayBanStore.checkLiveSessionBan(db, s1) == null,
            "uncommitted jdbc ban not visible before commit");
        conn.commit();
        conn.setAutoCommit(true);
      }
      Map<String, Object> hitAfterJdbcCommit = FairPlayBanStore.checkLiveSessionBan(db, s1);
      check(
          hitAfterJdbcCommit != null && "jdbc_victim".equals(hitAfterJdbcCommit.get("target_value")),
          "checkLiveSessionBan immediately hits after jdbc commit without 30s negative cache");

      // 2. WriteTxn (BEGIN IMMEDIATE): uncommitted ban -> checkLiveSessionBan returns null -> commit -> immediate hit
      try (Connection conn = db.open();
          WriteTxn txn = new WriteTxn(conn)) {
        long banId = FairPlayBanStore.ban(conn, "ACCOUNT", "writetxn_victim", 3600L, "writetxn", "gm");
        check(banId > 0L, "uncommitted WriteTxn ban returned banId");
        check(
            FairPlayBanStore.checkLiveSessionBan(db, s2) == null,
            "uncommitted WriteTxn ban not visible before commit");
        txn.commit();
      }
      Map<String, Object> hitAfterWriteTxn = FairPlayBanStore.checkLiveSessionBan(db, s2);
      check(
          hitAfterWriteTxn != null
              && "writetxn_victim".equals(hitAfterWriteTxn.get("target_value")),
          "checkLiveSessionBan immediately hits after WriteTxn commit");

      // 3. kickMatching bumps global banEpoch for post-commit LiveGmOperator broadcast
      long epochBeforeKick = FairPlayBanStore.banEpoch(db);
      FairPlayBanStore.kickMatching(new SessionManager(), "ACCOUNT", "nobody");
      check(
          FairPlayBanStore.banEpoch(db) > epochBeforeKick,
          "kickMatching increments banEpoch");
    } finally {
      restoreRecheckProp(prevRecheck);
      FairPlayBanStore.clearSessionRecheck(s1);
      FairPlayBanStore.clearSessionRecheck(s2);
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
    }
  }

  private static void verifyZeroLiveBanRecheckIntervalForcesDbLookup(Path dir) throws Exception {
    String prevRecheck = System.getProperty("jfzr.p9.liveBanRecheckMs");
    System.setProperty("jfzr.p9.liveBanRecheckMs", "0");
    EmbeddedChannel ch = new EmbeddedChannel();
    Session session = new Session("zero-recheck", ch, Stage.GAME);
    session.account("zero_recheck_user");
    try (Database db = new Database(dir.resolve("zero-recheck.sqlite").toString())) {
      try (Connection conn = db.open()) {
        FairPlayBanStore.ensureSchema(conn);
      }
      long beforeFirst = FairPlayBanStore.liveBanRecheckDbLookups();
      check(FairPlayBanStore.checkLiveSessionBan(db, session) == null, "first lookup unbanned");
      long afterFirst = FairPlayBanStore.liveBanRecheckDbLookups();
      check(afterFirst == beforeFirst + 1L, "first lookup incremented DB counter");

      check(FairPlayBanStore.checkLiveSessionBan(db, session) == null, "second lookup unbanned");
      long afterSecond = FairPlayBanStore.liveBanRecheckDbLookups();
      check(
          afterSecond == afterFirst + 1L,
          "liveBanRecheckMs=0 forces DB lookup on every call");

      // External raw SQL insert without bumping banEpoch must be seen immediately
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "INSERT INTO p9_fairplay_bans(created_at,expires_at,target_type,target_value,reason,actor,active) "
                      + "VALUES(?,0,'ACCOUNT','zero_recheck_user','raw_ext','ext',1)")) {
        ps.setLong(1, System.currentTimeMillis() / 1000L);
        ps.executeUpdate();
      }
      Map<String, Object> hit = FairPlayBanStore.checkLiveSessionBan(db, session);
      check(
          hit != null && "zero_recheck_user".equals(hit.get("target_value")),
          "liveBanRecheckMs=0 immediately observes external SQL ban insert");
    } finally {
      restoreRecheckProp(prevRecheck);
      FairPlayBanStore.clearSessionRecheck(session);
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyNumericAccountIdMatching(Path dir) throws Exception {
    EmbeddedChannel bobCh = new EmbeddedChannel();
    EmbeddedChannel anonCh = new EmbeddedChannel();
    Session bob = new Session("bob-s", bobCh, Stage.GAME);
    bob.account("bob");
    bob.accountId(202L);
    Session anon = new Session("anon-s", anonCh, Stage.GATEWAY);
    anon.account("alice");
    anon.accountId(0L);
    SessionManager sessions = new SessionManager();
    sessions.add(bob);
    sessions.add(anon);
    try (Database db = new Database(dir.resolve("numeric-account.sqlite").toString())) {
      long banId;
      try (Connection conn = db.open()) {
        banId = FairPlayBanStore.ban(conn, "ACCOUNT", "202", 3600L, "numeric_id_ban", "gm");
      }
      check(banId > 0L, "ACCOUNT:'202' ban created");

      Map<String, Object> liveHit = FairPlayBanStore.checkLiveSessionBan(db, bob);
      check(
          liveHit != null && ((Number) liveHit.get("id")).longValue() == banId,
          "checkLiveSessionBan matches numeric accountId=202 for account=bob");

      int kicked = FairPlayBanStore.kickMatching(sessions, "ACCOUNT", "202");
      check(kicked == 1, "kickMatching ACCOUNT:'202' kicks exactly 1 session (got " + kicked + ")");
      check(bob.isRevoked() && !bobCh.isOpen(), "bob session revoked and channel closed");
      check(!anon.isRevoked() && anonCh.isOpen(), "unmatched session remains open");

      int kickedZero = FairPlayBanStore.kickMatching(sessions, "ACCOUNT", "0");
      check(kickedZero == 0 && !anon.isRevoked(), "ACCOUNT:'0' does not match accountId=0 session");
    } finally {
      FairPlayBanStore.clearSessionRecheck(bob);
      FairPlayBanStore.clearSessionRecheck(anon);
      bobCh.finishAndReleaseAll();
      anonCh.finishAndReleaseAll();
    }
  }

  private static void verifyCharacterTargetNormalizationAndValidation(Path dir) throws Exception {
    EmbeddedChannel charCh = new EmbeddedChannel();
    EmbeddedChannel lobbyCh = new EmbeddedChannel();
    Session charSession = new Session("char-4201", charCh, Stage.GAME);
    charSession.account("char_owner");
    charSession.characterId(4201);
    Session lobbySession = new Session("lobby-neg1", lobbyCh, Stage.GATEWAY);
    SessionManager sessions = new SessionManager();
    sessions.add(charSession);
    sessions.add(lobbySession);
    try (Database db = new Database(dir.resolve("char-norm.sqlite").toString())) {
      long id1;
      long id2;
      try (Connection conn = db.open()) {
        id1 = FairPlayBanStore.ban(conn, "CHARACTER", "04201", 3600L, "leading_zero", "gm");
        id2 = FairPlayBanStore.ban(conn, "CHARACTER", "+4201", 7200L, "plus_prefix", "gm");
        check(id1 > 0L && id1 == id2, "CHARACTER:'04201' and '+4201' merge into same banId");

        var rows =
            AdminSupport.rows(
                conn, "SELECT target_value FROM p9_fairplay_bans WHERE active=1 AND target_type='CHARACTER'");
        check(rows.size() == 1, "exactly 1 canonical CHARACTER ban row");
        check("4201".equals(rows.getFirst().get("target_value")), "stored target_value is '4201'");

        checkInvalidCharacterBanThrows(conn, "0");
        checkInvalidCharacterBanThrows(conn, "-1");
        checkInvalidCharacterBanThrows(conn, "abc");
      }

      Map<String, Object> active = FairPlayBanStore.activeBan(db, "", 4201L, "");
      check(
          active != null && ((Number) active.get("id")).longValue() == id1,
          "activeBan hits canonical CHARACTER:'4201'");

      check(
          FairPlayBanStore.kickMatching(sessions, "CHARACTER", "-1") == 0,
          "kickMatching CHARACTER:'-1' kicks 0 sessions");
      check(!lobbySession.isRevoked(), "lobby session untouched by CHARACTER:'-1'");

      int kicked = FairPlayBanStore.kickMatching(sessions, "CHARACTER", "+4201");
      check(kicked == 1, "kickMatching CHARACTER:'+4201' kicks characterId=4201");
      check(charSession.isRevoked() && !charCh.isOpen(), "charSession revoked and closed");
      check(!lobbySession.isRevoked(), "lobby session still untouched");
    } finally {
      charCh.finishAndReleaseAll();
      lobbyCh.finishAndReleaseAll();
    }
  }

  private static void checkInvalidCharacterBanThrows(Connection conn, String invalidTarget) {
    boolean threw = false;
    try {
      FairPlayBanStore.ban(conn, "CHARACTER", invalidTarget, 3600L, "invalid", "gm");
    } catch (IllegalArgumentException expected) {
      threw = true;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for CHARACTER:" + invalidTarget, unexpected);
    }
    check(threw, "CHARACTER:'" + invalidTarget + "' throws IllegalArgumentException");
  }

  private static void verifyLobbySafeEnforceDecisionFallback(Path dir) throws Exception {
    EmbeddedChannel lobbyCh1 = new RemoteAddressChannel("198.51.100.10", 50001);
    EmbeddedChannel lobbyCh2 = new RemoteAddressChannel("198.51.100.20", 50002);
    Session lobby1 = new Session("lobby-1", lobbyCh1, Stage.GATEWAY);
    Session lobby2 = new Session("lobby-2", lobbyCh2, Stage.GATEWAY);
    check(lobby1.characterId() == -1 && lobby2.characterId() == -1, "lobby sessions have characterId=-1");
    SessionManager sessions = new SessionManager();
    sessions.add(lobby1);
    sessions.add(lobby2);

    FairPlayEnforcementEngine.Decision decision =
        new FairPlayEnforcementEngine.Decision(
            System.currentTimeMillis(),
            -1L,
            new Signal(Signal.Kind.DAMAGE, 100, 99999.0, 1000.0, true),
            100.0,
            FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
            false);

    try (Database db = new Database(dir.resolve("lobby-safe.sqlite").toString())) {
      // Case 1: blank account, empty ip, owner=-1 -> journal only, no ban row, zero lobby kicks
      long banIdNoIp = FairPlayBanStore.enforceDecision(db, sessions, decision, "", "", true);
      check(banIdNoIp == 0L, "blank account + empty ip + owner=-1 returns banId=0");
      check(!lobby1.isRevoked() && lobbyCh1.isOpen(), "lobby1 unrevoked when no target available");
      check(!lobby2.isRevoked() && lobbyCh2.isOpen(), "lobby2 unrevoked when no target available");
      try (Connection conn = db.open()) {
        long banCount = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_bans");
        long evidenceCount = AdminSupport.scalar(conn, "SELECT COUNT(*) FROM p9_fairplay_evidence");
        check(banCount == 0L, "no CHARACTER:-1 ban row written");
        check(evidenceCount == 1L, "evidence journal still written");
        check(FairPlayEnforcementEngine.verifyJournal(conn), "evidence journal integrity valid");
      }

      // Case 2: blank account, owner=-1, valid ip -> degrades to IP ban and kicks ONLY matching IP
      long banIdIp =
          FairPlayBanStore.enforceDecision(db, sessions, decision, "   ", "198.51.100.10", true);
      check(banIdIp > 0L, "blank account + owner=-1 + valid ip persists IP ban");
      check(lobby1.isRevoked() && !lobbyCh1.isOpen(), "matching IP lobby1 revoked and closed");
      check(!lobby2.isRevoked() && lobbyCh2.isOpen(), "other IP lobby2 remains unrevoked and open");
      try (Connection conn = db.open()) {
        var rows =
            AdminSupport.rows(conn, "SELECT target_type, target_value FROM p9_fairplay_bans WHERE id=?", banIdIp);
        check(rows.size() == 1, "IP ban row persisted");
        check("IP".equals(rows.getFirst().get("target_type")), "target_type is IP");
        check("198.51.100.10".equals(rows.getFirst().get("target_value")), "target_value is 198.51.100.10");
      }
    } finally {
      lobbyCh1.finishAndReleaseAll();
      lobbyCh2.finishAndReleaseAll();
    }
  }

  private static void restoreRecheckProp(String prev) {
    if (prev == null) {
      System.clearProperty("jfzr.p9.liveBanRecheckMs");
    } else {
      System.setProperty("jfzr.p9.liveBanRecheckMs", prev);
    }
  }

  private static final class RemoteAddressChannel extends EmbeddedChannel {
    private final SocketAddress remote;

    private RemoteAddressChannel(String host, int port) {
      this.remote = InetSocketAddress.createUnresolved(host, port);
    }

    @Override
    protected SocketAddress remoteAddress0() {
      return remote;
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (dir == null || !Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      stream.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }
}
