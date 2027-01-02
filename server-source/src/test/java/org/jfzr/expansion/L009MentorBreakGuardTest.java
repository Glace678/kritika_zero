// 【模块职责】确定性回归验证 L009 和平解约拒绝冷却、免惩罚重绑冷却、师徒对级里程碑去重及 24h 过期/越权边界。
// 【上游入口与下游输出】在临时 SQLite 库中注入可控时钟，调用 L009MentorPeacefulBreakGuard 与 L009MentorBreakGuardStore。
// 【线程模型与不变量】单线程顺序执行，结束后重置时钟、推送钩子、系统属性并清理临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 expansion/l009 师徒防护逻辑后直接编译并运行本回归类。

package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l009.L009MentorBreakGuardStore;
import org.jfzr.expansion.l009.L009MentorPeacefulBreakGuard;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class L009MentorBreakGuardTest {
  private static int assertions;

  private static final class MutableClock extends Clock {
    long epochSec;

    MutableClock(long initialEpochSec) {
      this.epochSec = initialEpochSec;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(epochSec);
    }
  }

  private L009MentorBreakGuardTest() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void expectRejectCode(Runnable op, String expectedCode, String msg) {
    try {
      op.run();
    } catch (BusinessRejectionException ex) {
      check(
          expectedCode.equals(ex.getMessage()),
          msg + " (expected=" + expectedCode + ", actual=" + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected BusinessRejectionException(" + expectedCode + "): " + msg);
  }

  private static Session makeSession(int characterId, long accountId, String login) {
    Session s = new Session("l009-guard-" + characterId, null, null);
    s.characterId(characterId);
    s.playerSerial(60000 + characterId);
    s.accountId(accountId);
    s.account(login);
    return s;
  }

  private static Packet breakPacket(int requestType, long targetId) {
    return new Packet(
        P12FriendMentorService.OP_BREAK_MENTOR,
        new PacketWriter().u32(requestType).u64(targetId).toByteArray());
  }

  private static Packet agreePacket(int opcode, long bindingId, boolean agree) {
    return new Packet(
        opcode, new PacketWriter().u64(bindingId).u8(agree ? 1 : 0).toByteArray());
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String scalarText(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void seed(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open()) {
      P12FriendMentorService.ensureMentorSchema(conn);
    }
    exec(
        db,
        "INSERT INTO account(id,login,password_hash,banned) VALUES "
            + "(101,'m1_acc','',0),(102,'p1_acc','',0),(103,'m2_acc','',0),"
            + "(104,'p2_acc','',0),(105,'outsider_acc','',0)");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
            + "VALUES "
            + "(201,101,0,'MentorOne',1,70,10000,NULL),"
            + "(202,102,0,'PupilOne',2,25,5000,NULL),"
            + "(203,103,0,'MentorTwo',1,70,10000,NULL),"
            + "(204,104,0,'PupilTwo',2,25,5000,NULL),"
            + "(205,105,0,'Outsider',1,70,5000,NULL)");
  }

  private static long createActiveBinding(P12WaveStateDao dao, long mentorId, long apprenticeId) {
    long regId =
        P12FriendMentorService.registerMentor(dao, mentorId, "Mentor" + mentorId, 0, "M", "Hi");
    long applyId = P12FriendMentorService.applyMentor(dao, regId, mentorId, apprenticeId);
    check(P12FriendMentorService.replyMentor(dao, mentorId, applyId, true), "accept binding");
    return applyId;
  }

  private static void testDenyCooldownAndPush(
      Database db,
      P12WaveStateDao dao,
      MutableClock clock,
      Session mentor,
      Session pupil,
      long bindingId)
      throws Exception {
    List<String> pushes = new ArrayList<>();
    L009MentorPeacefulBreakGuard.setPushHook(
        (targetId, opcode, fields) -> pushes.add(targetId + ":" + opcode));

    Map<String, Object> reqOut = new HashMap<>();
    check(
        L009MentorPeacefulBreakGuard.handleBreakOpcode(
            dao,
            pupil.characterId(),
            pupil,
            breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
            reqOut),
        "negotiate break handled");
    check(
        ((Number) reqOut.get("RequestType")).intValue()
                == P12FriendMentorService.BREAK_REQUEST_NEGOTIATE
            && ((Number) reqOut.get("PenaltyExpireTime")).longValue() == 0L,
        "negotiate break response fields");

    // Opponent denies peaceful break
    pushes.clear();
    check(
        L009MentorPeacefulBreakGuard.handleBreakOpcode(
            dao,
            mentor.characterId(),
            mentor,
            agreePacket(P12FriendMentorService.OP_BREAK_MENTOR_AGREE, bindingId, false),
            new HashMap<>()),
        "deny break handled");
    check(
        "ACTIVE".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", bindingId))
            && scalar(db, "SELECT break_requester_id FROM p12_mentor_binding WHERE id=?", bindingId)
                == 0L,
        "deny clears pending fields and preserves ACTIVE");
    check(
        scalar(
                db,
                "SELECT deny_count FROM l009_mentor_break_deny_cooldown WHERE binding_id=? AND requester_id=?",
                bindingId,
                202L)
            == 1L,
        "deny_count incremented to 1");
    check(
        pushes.contains("202:" + P12FriendMentorService.S2C_OPPONENT_MENTORING_BREAK_DENIED)
            && pushes.contains("201:" + P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE)
            && pushes.contains("202:" + P12FriendMentorService.S2C_TOTAL_MENTORING_INFO_CHANGE),
        "deny emits 0xDEE7 to requester and 0xBCA0 to both sides");

    // Immediate re-send rejected by deny cooldown
    expectRejectCode(
        () ->
            L009MentorPeacefulBreakGuard.handleBreakOpcode(
                dao,
                pupil.characterId(),
                pupil,
                breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
                new HashMap<>()),
        "break_request_deny_cooldown",
        "immediate re-negotiate blocked by deny cooldown");

    // Still blocked 1 second before cooldown expiry
    clock.epochSec += L009MentorPeacefulBreakGuard.DEFAULT_PEACEFUL_DENY_COOLDOWN_SECONDS - 1L;
    expectRejectCode(
        () ->
            L009MentorPeacefulBreakGuard.handleBreakOpcode(
                dao,
                pupil.characterId(),
                pupil,
                breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
                new HashMap<>()),
        "break_request_deny_cooldown",
        "re-negotiate still blocked 1s before deny cooldown expiry");

    // Advance past 600s cooldown -> re-send succeeds
    clock.epochSec += 2L;
    check(
        L009MentorPeacefulBreakGuard.handleBreakOpcode(
            dao,
            pupil.characterId(),
            pupil,
            breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
            new HashMap<>()),
        "re-negotiate succeeds after 600s deny cooldown");
    check(
        scalar(db, "SELECT break_requester_id FROM p12_mentor_binding WHERE id=?", bindingId)
            == 202L,
        "re-negotiate recorded requester after cooldown");
  }

  private static void testExpirySelfAgreeAndForeignBinding(
      Database db,
      P12WaveStateDao dao,
      MutableClock clock,
      Session mentor,
      Session pupil,
      Session outsider,
      long bindingId)
      throws Exception {
    // Self-agree rejected
    expectRejectCode(
        () ->
            L009MentorPeacefulBreakGuard.handleBreakOpcode(
                dao,
                pupil.characterId(),
                pupil,
                agreePacket(P12FriendMentorService.OP_BREAK_MENTOR_AGREE, bindingId, true),
                new HashMap<>()),
        "break_request_not_pending",
        "requester cannot self-agree");

    // Foreign bindingId rejected for both agree and break
    expectRejectCode(
        () ->
            L009MentorPeacefulBreakGuard.handleBreakOpcode(
                dao,
                outsider.characterId(),
                outsider,
                agreePacket(P12FriendMentorService.OP_BREAK_MENTOR_AGREE, bindingId, true),
                new HashMap<>()),
        "active_binding_not_found",
        "outsider cannot agree foreign bindingId");
    expectRejectCode(
        () ->
            L009MentorPeacefulBreakGuard.handleBreakOpcode(
                dao,
                outsider.characterId(),
                outsider,
                breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
                new HashMap<>()),
        "active_binding_not_found",
        "outsider cannot initiate break on foreign bindingId");

    // Advance past 24h negotiate window -> both agree and deny (0x394F) fail
    clock.epochSec += P12FriendMentorService.BREAK_NEGOTIATE_WINDOW_SECONDS;
    expectRejectCode(
        () ->
            L009MentorPeacefulBreakGuard.handleBreakOpcode(
                dao,
                mentor.characterId(),
                mentor,
                agreePacket(L009MentorPeacefulBreakGuard.OP_BREAK_MENTOR_AGREE_ALT, bindingId, true),
                new HashMap<>()),
        "break_request_not_pending",
        "expired pending break agree rejected");
    expectRejectCode(
        () ->
            L009MentorPeacefulBreakGuard.handleBreakOpcode(
                dao,
                mentor.characterId(),
                mentor,
                agreePacket(
                    L009MentorPeacefulBreakGuard.OP_BREAK_MENTOR_AGREE_ALT, bindingId, false),
                new HashMap<>()),
        "break_request_not_pending",
        "expired pending break deny rejected");
  }

  private static void testPeacefulAgreeNoPenaltyAndCooldown(
      Database db,
      P12WaveStateDao dao,
      MutableClock clock,
      Session mentor,
      Session pupil,
      long bindingId)
      throws Exception {
    // Re-initiate after previous pending request expired
    check(
        L009MentorPeacefulBreakGuard.handleBreakOpcode(
            dao,
            pupil.characterId(),
            pupil,
            breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
            new HashMap<>()),
        "re-initiate negotiate after 24h expiry");

    long agreeTime = clock.epochSec;
    check(
        L009MentorPeacefulBreakGuard.handleBreakOpcode(
            dao,
            mentor.characterId(),
            mentor,
            agreePacket(P12FriendMentorService.OP_BREAK_MENTOR_AGREE, bindingId, true),
            new HashMap<>()),
        "peaceful agree succeeds");

    check(
        "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", bindingId)),
        "binding transitioned to BROKEN");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_penalty WHERE character_id IN (201, 202)")
            == 0L,
        "peaceful agree writes zero p12_mentor_penalty rows");

    long expectedUntil =
        agreeTime + L009MentorPeacefulBreakGuard.DEFAULT_PEACEFUL_UNBIND_COOLDOWN_SECONDS;
    check(
        scalar(db, "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=201")
                == expectedUntil
            && scalar(db, "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=202")
                == expectedUntil,
        "both mentor and apprentice receive 24h p12_mentor_cooldown");

    long regId2 = P12FriendMentorService.registerMentor(dao, 201L, "MentorOne", 0, "M1", "Reopen");
    expectRejectCode(
        () -> P12FriendMentorService.applyMentor(dao, regId2, 201L, 202L),
        "mentor_unbind_cooldown_active",
        "re-apply blocked during peaceful unbind cooldown");

    try (Connection conn = db.open()) {
      check(
          L009MentorBreakGuardStore.isOnUnbindCooldown(conn, 201L, 202L, expectedUntil - 1L),
          "cooldown still active 1s before expiry");
      check(
          !L009MentorBreakGuardStore.isOnUnbindCooldown(conn, 201L, 202L, expectedUntil),
          "cooldown cleared at exact expiry");
    }
  }

  private static void testPairMilestoneDedupeAcrossRebind(
      Database db,
      P12WaveStateDao dao,
      MutableClock clock,
      Session mentor2,
      Session pupil2)
      throws Exception {
    long binding1 = createActiveBinding(dao, 203L, 204L);
    String clearKey = "stage-1001-daily-2026-12-30";
    try (Connection conn = db.open()) {
      check(
          L009MentorBreakGuardStore.tryClaimPairMilestone(
              conn, 203L, 204L, clearKey, clock.epochSec),
          "first milestone claim for pair succeeds");
    }

    // Break in the past (>24h ago relative to real system clock) so P12FriendMentorService re-bind
    // naturally sees expired cooldown and allocates a brand-new binding_id.
    long pastTime = Instant.now().getEpochSecond() - 90_000L;
    clock.epochSec = pastTime;
    check(
        L009MentorPeacefulBreakGuard.handleBreakOpcode(
            dao,
            pupil2.characterId(),
            pupil2,
            breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, binding1),
            new HashMap<>()),
        "pair2 negotiate break");
    check(
        L009MentorPeacefulBreakGuard.handleBreakOpcode(
            dao,
            mentor2.characterId(),
            mentor2,
            agreePacket(P12FriendMentorService.OP_BREAK_MENTOR_AGREE, binding1, true),
            new HashMap<>()),
        "pair2 peaceful agree");

    long binding2 = createActiveBinding(dao, 203L, 204L);
    check(binding2 > binding1, "re-bind after cooldown expiry generates new binding_id");

    try (Connection conn = db.open()) {
      check(
          !L009MentorBreakGuardStore.tryClaimPairMilestone(
              conn, 203L, 204L, clearKey, Instant.now().getEpochSecond()),
          "duplicate clear_key blocked across new binding_id");
      check(
          L009MentorBreakGuardStore.tryClaimPairMilestone(
              conn, 203L, 204L, "stage-1002-daily-2026-12-30", Instant.now().getEpochSecond()),
          "distinct clear_key allowed for same pair");
    }

    // Force break contract still writes p12_mentor_penalty + p12_mentor_cooldown
    clock.epochSec = Instant.now().getEpochSecond();
    Map<String, Object> forceOut = new HashMap<>();
    check(
        L009MentorPeacefulBreakGuard.handleBreakOpcode(
            dao,
            pupil2.characterId(),
            pupil2,
            breakPacket(P12FriendMentorService.BREAK_REQUEST_FORCE, binding2),
            forceOut),
        "force break handled");
    check(
        ((Number) forceOut.get("RequestType")).intValue()
                == P12FriendMentorService.BREAK_REQUEST_FORCE
            && ((Number) forceOut.get("PenaltyExpireTime")).longValue() > 0L,
        "force break returns non-zero PenaltyExpireTime");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_penalty WHERE character_id=204") == 1L,
        "force break still writes p12_mentor_penalty");
  }

  private static void testRollbackFlagAndDailyDenyLimit(
      P12WaveStateDao dao, MutableClock clock, Session mentor, Session pupil) {
    // Verify -Djfzr.l009.enabled=false cleanly disables guard interception
    System.setProperty(L009MentorPeacefulBreakGuard.PROP_ENABLED, "false");
    try {
      check(
          !L009MentorPeacefulBreakGuard.handleBreakOpcode(
              dao,
              pupil.characterId(),
              pupil,
              breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, 1L),
              new HashMap<>()),
          "disabled flag bypasses L009 guard");
    } finally {
      System.clearProperty(L009MentorPeacefulBreakGuard.PROP_ENABLED);
    }

    // Verify daily deny limit enforces cooldown even after 600s window passes on same UTC day
    long bindingId = createActiveBinding(dao, 203L, 204L);
    System.setProperty(L009MentorPeacefulBreakGuard.PROP_DENY_DAILY_LIMIT, "2");
    try {
      long dayStart = (clock.epochSec / 86_400L) * 86_400L + 100L;
      clock.epochSec = dayStart;
      for (int i = 0; i < 2; i++) {
        check(
            L009MentorPeacefulBreakGuard.handleBreakOpcode(
                dao,
                pupil.characterId(),
                pupil,
                breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
                new HashMap<>()),
            "daily limit negotiate #" + (i + 1));
        check(
            L009MentorPeacefulBreakGuard.handleBreakOpcode(
                dao,
                mentor.characterId(),
                mentor,
                agreePacket(P12FriendMentorService.OP_BREAK_MENTOR_AGREE, bindingId, false),
                new HashMap<>()),
            "daily limit deny #" + (i + 1));
        clock.epochSec += L009MentorPeacefulBreakGuard.DEFAULT_PEACEFUL_DENY_COOLDOWN_SECONDS + 1L;
      }
      expectRejectCode(
          () ->
              L009MentorPeacefulBreakGuard.handleBreakOpcode(
                  dao,
                  pupil.characterId(),
                  pupil,
                  breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
                  new HashMap<>()),
          "break_request_deny_cooldown",
          "same-day 3rd attempt blocked by daily deny limit");
      // Advancing to next UTC day resets daily cap
      clock.epochSec = dayStart + 86_400L + 10L;
      check(
          L009MentorPeacefulBreakGuard.handleBreakOpcode(
              dao,
              pupil.characterId(),
              pupil,
              breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
              new HashMap<>()),
          "next UTC day resets daily deny cap");
    } finally {
      System.clearProperty(L009MentorPeacefulBreakGuard.PROP_DENY_DAILY_LIMIT);
    }
  }

  private static void testUnauthenticatedZeroDdlAndMonotonicPenalty(
      Path tempDir, Database db, P12WaveStateDao dao, MutableClock clock, Session pupil2)
      throws Exception {
    // 1. Fresh DB: unauthenticated session must be rejected before any DDL or write txn
    Path freshDbPath = tempDir.resolve("guard-unauth-fresh.db");
    try (Database freshDb = new Database(freshDbPath.toString())) {
      exec(
          freshDb,
          "CREATE TABLE IF NOT EXISTS account(id INTEGER PRIMARY KEY, login TEXT NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
      exec(
          freshDb,
          "CREATE TABLE IF NOT EXISTS game_character(id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70, delete_at INTEGER)");
      P12WaveStateDao freshDao = new P12WaveStateDao(freshDb);
      Session unauth = new Session("unauth-guard", null, null);
      expectRejectCode(
          () ->
              L009MentorPeacefulBreakGuard.handleBreakOpcode(
                  freshDao,
                  0,
                  unauth,
                  breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, 1L),
                  new HashMap<>()),
          "missing selected actor",
          "unauthenticated 0x1A76 rejected before DDL");
      Session forged = makeSession(999, 999L, "forged_acc");
      expectRejectCode(
          () ->
              L009MentorPeacefulBreakGuard.handleBreakOpcode(
                  freshDao,
                  999,
                  forged,
                  agreePacket(L009MentorPeacefulBreakGuard.OP_BREAK_MENTOR_AGREE_ALT, 1L, true),
                  new HashMap<>()),
          "account not found",
          "forged 0x394F rejected before DDL");
      check(
          scalar(
                  freshDb,
                  "SELECT COUNT(*) FROM sqlite_schema WHERE type='table' AND name IN ('p12_mentor_binding','l009_mentor_break_deny_cooldown')")
              == 0L,
          "unauthenticated requests create zero mentor/guard tables");
    } finally {
      Files.deleteIfExists(freshDbPath);
      Files.deleteIfExists(Path.of(freshDbPath + "-wal"));
      Files.deleteIfExists(Path.of(freshDbPath + "-shm"));
    }

    // 2. Monotonic penalty: shorter force-break penalty never shortens existing longer penalty
    long longPenalty = clock.epochSec + 10L * 86_400L;
    exec(
        db,
        "INSERT OR REPLACE INTO p12_mentor_penalty(character_id, penalty_expire_at, reason, updated_at) "
            + "VALUES(204, " + longPenalty + ", 'LONG_PENALTY', " + clock.epochSec + ")");
    exec(
        db,
        "INSERT OR REPLACE INTO p12_mentor_cooldown(character_id, cooldown_until) "
            + "VALUES(203, " + longPenalty + "), (204, " + longPenalty + ")");
    long activeBinding =
        scalar(
            db,
            "SELECT id FROM p12_mentor_binding WHERE mentor_id=203 AND apprentice_id=204 AND status='ACTIVE' ORDER BY id DESC LIMIT 1");
    check(activeBinding > 0L, "active binding exists for monotonic force-break check");
    check(
        L009MentorPeacefulBreakGuard.handleBreakOpcode(
            dao,
            pupil2.characterId(),
            pupil2,
            breakPacket(P12FriendMentorService.BREAK_REQUEST_FORCE, activeBinding),
            new HashMap<>()),
        "force break succeeds with existing longer penalty");
    check(
        scalar(db, "SELECT penalty_expire_at FROM p12_mentor_penalty WHERE character_id=204")
            == longPenalty,
        "monotonic penalty preserves existing longer penalty_expire_at");
    check(
        scalar(db, "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=203")
                == longPenalty
            && scalar(db, "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=204")
                == longPenalty,
        "monotonic cooldown preserves existing longer cooldown_until");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l009-mentor-break-guard-");
    Path dbPath = tempDir.resolve("jfzr.db");
    Database db = new Database(dbPath.toString());
    P12WaveStateDao dao = new P12WaveStateDao(db);
    MutableClock clock = new MutableClock(Instant.now().getEpochSecond());
    L009MentorPeacefulBreakGuard.setClock(clock);
    try {
      seed(db);
      Session mentor1 = makeSession(201, 101L, "m1_acc");
      Session pupil1 = makeSession(202, 102L, "p1_acc");
      Session mentor2 = makeSession(203, 103L, "m2_acc");
      Session pupil2 = makeSession(204, 104L, "p2_acc");
      Session outsider = makeSession(205, 105L, "outsider_acc");

      long binding1 = createActiveBinding(dao, 201L, 202L);
      testDenyCooldownAndPush(db, dao, clock, mentor1, pupil1, binding1);
      testExpirySelfAgreeAndForeignBinding(db, dao, clock, mentor1, pupil1, outsider, binding1);
      testPeacefulAgreeNoPenaltyAndCooldown(db, dao, clock, mentor1, pupil1, binding1);
      testPairMilestoneDedupeAcrossRebind(db, dao, clock, mentor2, pupil2);
      // Clear pair2 cooldown/penalty so daily-limit test can create a fresh active binding
      exec(db, "DELETE FROM p12_mentor_cooldown WHERE character_id IN (203, 204)");
      exec(db, "DELETE FROM p12_mentor_penalty WHERE character_id IN (203, 204)");
      testRollbackFlagAndDailyDenyLimit(dao, clock, mentor2, pupil2);
      testUnauthenticatedZeroDdlAndMonotonicPenalty(tempDir, db, dao, clock, pupil2);

      System.out.println(
          "L009MentorBreakGuardTest PASSED (" + assertions + " assertions)");
    } finally {
      L009MentorPeacefulBreakGuard.resetClock();
      L009MentorPeacefulBreakGuard.setPushHook(null);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }
}
