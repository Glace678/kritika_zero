// 【模块职责】对抗回归验证师徒登记等级、拜师等级、零里程碑出师拦截、已出师禁再拜、24h 领奖限流、定向解除与解绑冷却。
// 【上游入口与下游输出】在独立临时 SQLite 库中同时调用服务直连与 P12WaveRouter 协议入口，断言持久化与回执一致。
// 【线程模型与不变量】单线程顺序执行并使用可控时钟，结束后恢复系统时钟并清理临时库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 P12FriendMentorService 或 MentorGraduation 后运行本回归类。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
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
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class MentorSecurityRegression {
  private static int assertions;

  private static final class MutableClock extends Clock {
    long epochSec = 1_760_000_000L;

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

  private MentorSecurityRegression() {}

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
    Session s = new Session("mentor-sec-" + characterId, null, null);
    s.characterId(characterId);
    s.playerSerial(50000 + characterId);
    s.accountId(accountId);
    s.account(login);
    return s;
  }

  private static Map<String, Object> dispatch(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(sink.size() == 1, "expected 1 reply for opcode 0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static boolean accepted(Map<String, Object> decoded) {
    Object res = decoded.get("Result");
    return res instanceof Boolean b ? b : ((Number) res).intValue() == 0;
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

  private static String scalarString(Database db, String sql, Object... args) throws Exception {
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
      MentorGraduation.ensureClaimSchema(conn);
    }
    exec(
        db,
        "INSERT INTO account(id,login,password_hash,banned) VALUES "
            + "(1,'lvl1_acc','',0),(2,'lvl59_acc','',0),(3,'mentor60_acc','',0),"
            + "(4,'mentor70_acc','',0),(5,'max60_acc','',0),(6,'pupilA_acc','',0),"
            + "(7,'pupilB_acc','',0),(8,'pupilC_acc','',0),(9,'pupilD_acc','',0),"
            + "(10,'pupilE_acc','',0),(11,'pupilF_acc','',0),(12,'banned60_acc','',1)");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) VALUES "
            + "(1,1,0,'Lv1Char',1,1,1000,NULL),"
            + "(2,2,0,'Lv59Char',1,59,1000,NULL),"
            + "(3,3,0,'Mentor60',1,60,10000,NULL),"
            + "(4,4,0,'Mentor70',1,70,10000,NULL),"
            + "(5,5,0,'Max60App',2,60,5000,NULL),"
            + "(6,6,0,'PupilA',2,59,5000,NULL),"
            + "(7,7,0,'PupilB',2,20,5000,NULL),"
            + "(8,8,0,'PupilC',2,25,5000,NULL),"
            + "(9,9,0,'PupilD',2,30,5000,NULL),"
            + "(10,10,0,'PupilE',2,35,5000,NULL),"
            + "(11,11,0,'PupilF',2,40,5000,NULL),"
            + "(12,12,0,'Banned60',1,60,5000,NULL),"
            + "(13,3,1,'Deleted60',1,60,5000,'2026-01-01')");
  }

  private static void testRegistrationAndApplyLevelGuards(Database db, P12WaveStateDao dao)
      throws Exception {
    Session lv1 = makeSession(1, 1L, "lvl1_acc");
    Session lv59 = makeSession(2, 2L, "lvl59_acc");
    Session mentor60 = makeSession(3, 3L, "mentor60_acc");
    Session max60 = makeSession(5, 5L, "max60_acc");
    Session pupilA = makeSession(6, 6L, "pupilA_acc");

    // 1. Level 1, 59, banned, deleted cannot register as mentor
    expectRejectCode(
        () -> P12FriendMentorService.registerMentor(dao, 1L, "Lv1Char", 0, "M", "Hi"),
        "mentor_level_too_low",
        "lv1 direct registerMentor rejected");
    expectRejectCode(
        () -> P12FriendMentorService.registerMentor(dao, 2L, "Lv59Char", 0, "M", "Hi"),
        "mentor_level_too_low",
        "lv59 direct registerMentor rejected");
    expectRejectCode(
        () -> P12FriendMentorService.registerMentor(dao, 12L, "Banned60", 0, "M", "Hi"),
        "mentor_character_unavailable",
        "banned lv60 registerMentor rejected");
    expectRejectCode(
        () -> P12FriendMentorService.registerMentor(dao, 13L, "Deleted60", 0, "M", "Hi"),
        "mentor_character_unavailable",
        "soft-deleted lv60 registerMentor rejected");
    byte[] registBody =
        new PacketWriter()
            .u16(0)
            .bytes(RoleListBuilder.wstr("M"))
            .bytes(RoleListBuilder.wstr("Hi"))
            .toByteArray();
    check(
        !accepted(dispatch(db, lv1, P12FriendMentorService.OP_REGIST_MENTOR, registBody)),
        "lv1 OP_REGIST_MENTOR rejected");
    check(
        !accepted(dispatch(db, lv59, P12FriendMentorService.OP_REGIST_MENTOR, registBody)),
        "lv59 OP_REGIST_MENTOR rejected");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_registration WHERE character_id IN (1,2,12,13)")
            == 0L,
        "rejected mentor registrations persisted 0 rows");

    Map<String, Object> reg60 =
        dispatch(db, mentor60, P12FriendMentorService.OP_REGIST_MENTOR, registBody);
    check(accepted(reg60), "lv60 OP_REGIST_MENTOR accepted");
    long reg60Id = ((Number) reg60.get("OidRegist")).longValue();
    check(reg60Id > 0, "lv60 registration id positive");

    // 2. Level 60 character cannot apply as apprentice; level 59 character can apply and be accepted
    byte[] applyToM60 = new PacketWriter().u64(reg60Id).u64(3L).toByteArray();
    expectRejectCode(
        () -> P12FriendMentorService.applyMentor(dao, reg60Id, 3L, 5L),
        "apprentice_level_too_high",
        "lv60 direct applyMentor rejected");
    check(
        !accepted(dispatch(db, max60, P12FriendMentorService.OP_APPLY_MENTOR, applyToM60)),
        "lv60 OP_APPLY_MENTOR rejected");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE apprentice_id=5") == 0L,
        "lv60 apply persisted 0 bindings");

    Map<String, Object> appA =
        dispatch(db, pupilA, P12FriendMentorService.OP_APPLY_MENTOR, applyToM60);
    check(accepted(appA), "lv59 OP_APPLY_MENTOR accepted");
    long bindA = ((Number) appA.get("OidApply")).longValue();
    check(
        accepted(
            dispatch(
                db,
                mentor60,
                P12FriendMentorService.OP_REPLY_MENTOR,
                new PacketWriter().u64(bindA).u8(1).toByteArray())),
        "mentor60 accepts lv59 pupilA");

    // 3. Zero-milestone level-60 binding cannot graduate; after milestones it graduates bilaterally
    exec(db, "UPDATE game_character SET level=60 WHERE id=6");
    long mGold0 = scalar(db, "SELECT gold FROM game_character WHERE id=3");
    long pGold0 = scalar(db, "SELECT gold FROM game_character WHERE id=6");
    check(!P12FriendMentorService.claimGraduation(dao, bindA), "0-milestone claimGraduation false");
    check(!MentorGraduation.autoGraduateOnLevelUp(dao, 6L, 60), "0-milestone autoGraduateOnLevelUp false");
    check(!MentorGraduation.checkAutoGraduation(dao, 6L), "0-milestone checkAutoGraduation false");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=3") == mGold0
            && scalar(db, "SELECT gold FROM game_character WHERE id=6") == pGold0,
        "0-milestone graduation granted 0 gold");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE'", bindA)
            == 1L,
        "0-milestone binding remains ACTIVE");

    P12FriendMentorService.recordMilestone(dao, bindA, P12FriendMentorService.GRADUATION_POINTS);
    check(P12FriendMentorService.claimGraduation(dao, bindA), "graduation succeeds with milestones");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=3")
                == mGold0 + P12FriendMentorService.GRADUATION_GOLD
            && scalar(db, "SELECT gold FROM game_character WHERE id=6")
                == pGold0 + P12FriendMentorService.GRADUATION_GOLD,
        "bilateral graduation gold granted");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=3 AND item='P9_Essence'")
                == P12FriendMentorService.GRADUATION_ESSENCE
            && scalar(db, "SELECT n FROM p9_goods WHERE owner=6 AND item='P9_Essence'")
                == P12FriendMentorService.GRADUATION_ESSENCE,
        "bilateral graduation essence granted");

    // 4. Graduated apprentice permanently blocked from re-applying to another mentor
    long reg70Id = P12FriendMentorService.registerMentor(dao, 4L, "Mentor70", 0, "M70", "Hi");
    exec(db, "UPDATE game_character SET level=30 WHERE id=6");
    expectRejectCode(
        () -> P12FriendMentorService.applyMentor(dao, reg70Id, 4L, 6L),
        "apprentice_already_graduated",
        "graduated apprentice blocked from applying to Mentor70");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE mentor_id=4 AND apprentice_id=6")
            == 0L,
        "graduated apprentice re-apply wrote 0 rows");

    // 4b. Legacy PENDING row for already-graduated apprentice rejected at replyMentor
    exec(
        db,
        "INSERT INTO p12_mentor_binding(regist_id,mentor_id,apprentice_id,status,milestone_points,graduation_claimed,updated_at) "
            + "VALUES(" + reg70Id + ",4,6,'PENDING',0,0,1760000000)");
    long legacyGradPendingId =
        scalar(
            db,
            "SELECT id FROM p12_mentor_binding WHERE mentor_id=4 AND apprentice_id=6 AND status='PENDING'");
    expectRejectCode(
        () -> P12FriendMentorService.replyMentor(dao, 4L, legacyGradPendingId, true),
        "apprentice_already_graduated",
        "replyMentor rejects legacy PENDING binding for graduated apprentice");
    check(
        P12FriendMentorService.replyMentor(dao, 4L, legacyGradPendingId, false),
        "declining legacy PENDING binding succeeds");

    // 4c. Pending apprentice leveling to 60 before replyMentor is rejected at approval
    long bLevelUpPending = P12FriendMentorService.applyMentor(dao, reg70Id, 4L, 11L);
    exec(db, "UPDATE game_character SET level=60 WHERE id=11");
    expectRejectCode(
        () -> P12FriendMentorService.replyMentor(dao, 4L, bLevelUpPending, true),
        "apprentice_level_too_high",
        "replyMentor rejects pending apprentice who reached level 60");
    check(
        P12FriendMentorService.replyMentor(dao, 4L, bLevelUpPending, false),
        "declining leveled-up pending apprentice succeeds");
  }

  private static void testTargetedBreakDeleteAndCooldown(
      Database db, P12WaveStateDao dao, MutableClock clock) throws Exception {
    Session mentor70 = makeSession(4, 4L, "mentor70_acc");
    Session pupilB = makeSession(7, 7L, "pupilB_acc");
    Session pupilC = makeSession(8, 8L, "pupilC_acc");
    Session pupilD = makeSession(9, 9L, "pupilD_acc");

    long reg70Id = P12FriendMentorService.registerMentor(dao, 4L, "Mentor70", 0, "M70", "Open");
    long bActive1 = P12FriendMentorService.applyMentor(dao, reg70Id, 4L, 7L);
    long bActive2 = P12FriendMentorService.applyMentor(dao, reg70Id, 4L, 8L);
    long bPending = P12FriendMentorService.applyMentor(dao, reg70Id, 4L, 9L);
    check(P12FriendMentorService.replyMentor(dao, 4L, bActive1, true), "accept PupilB");
    check(P12FriendMentorService.replyMentor(dao, 4L, bActive2, true), "accept PupilC");

    // 5a. OP_DELETE_MENTOR only deactivates registration, preserving ACTIVE & PENDING bindings
    check(
        accepted(
            dispatch(
                db,
                mentor70,
                P12FriendMentorService.OP_DELETE_MENTOR,
                new PacketWriter().u64(reg70Id).u64(0L).toByteArray())),
        "OP_DELETE_MENTOR accepted");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_registration WHERE id=? AND active=0", reg70Id)
            == 1L,
        "registration deactivated");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE'", bActive1)
                == 1L
            && scalar(
                    db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE'", bActive2)
                == 1L
            && scalar(
                    db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='PENDING'", bPending)
                == 1L,
        "OP_DELETE_MENTOR preserves all ACTIVE and PENDING bindings");

    // 5b. Empty body or foreign bindingId rejected by OP_BREAK_MENTOR / OP_BREAK_MENTOR_AGREE
    check(
        !accepted(dispatch(db, mentor70, P12FriendMentorService.OP_BREAK_MENTOR, new byte[0])),
        "OP_BREAK_MENTOR empty body rejected");
    check(
        !accepted(
            dispatch(
                db,
                pupilD,
                P12FriendMentorService.OP_BREAK_MENTOR,
                new PacketWriter()
                    .u32(P12FriendMentorService.BREAK_REQUEST_FORCE)
                    .u64(bActive1)
                    .toByteArray())),
        "OP_BREAK_MENTOR foreign bindingId rejected");
    check(
        !accepted(
            dispatch(
                db,
                pupilC,
                P12FriendMentorService.OP_BREAK_MENTOR_AGREE,
                new PacketWriter().u64(bActive1).u8(1).toByteArray())),
        "OP_BREAK_MENTOR_AGREE foreign bindingId rejected");

    // 5c. Canceling PENDING binding does NOT trigger cooldown and preserves ACTIVE bindings
    check(
        accepted(
            dispatch(
                db,
                pupilD,
                P12FriendMentorService.OP_DELETE_MENTOR,
                new PacketWriter().u64(0L).u64(bPending).toByteArray())),
        "targeted cancel of PENDING binding accepted");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='BROKEN'", bPending)
            == 1L,
        "target PENDING binding broken");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE'", bActive1)
                == 1L
            && scalar(
                    db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE'", bActive2)
                == 1L,
        "other ACTIVE bindings untouched after breaking PENDING");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_cooldown WHERE character_id IN (4,9)") == 0L,
        "breaking PENDING binding writes no cooldown");

    // 5d. Targeted OP_BREAK_MENTOR on ACTIVE bActive1 breaks ONLY bActive1 and sets 24h cooldown
    check(
        accepted(
            dispatch(
                db,
                pupilB,
                P12FriendMentorService.OP_BREAK_MENTOR,
                new PacketWriter()
                    .u32(P12FriendMentorService.BREAK_REQUEST_FORCE)
                    .u64(bActive1)
                    .toByteArray())),
        "targeted break of ACTIVE bActive1 accepted");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='BROKEN'", bActive1)
            == 1L,
        "bActive1 transitioned to BROKEN");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE'", bActive2)
            == 1L,
        "bActive2 remains ACTIVE after targeted break of bActive1");

    // 5e. Re-register mentor70 -> immediate re-apply during cooldown rejected; after 24h allowed
    long reg70Id2 = P12FriendMentorService.registerMentor(dao, 4L, "Mentor70", 0, "M70", "Reopen");
    expectRejectCode(
        () -> P12FriendMentorService.applyMentor(dao, reg70Id2, 4L, 7L),
        "mentor_unbind_cooldown_active",
        "immediate re-apply blocked by unbind cooldown");
    clock.epochSec += P12FriendMentorService.UNBIND_COOLDOWN_SECONDS - 1;
    expectRejectCode(
        () -> P12FriendMentorService.applyMentor(dao, reg70Id2, 4L, 7L),
        "mentor_unbind_cooldown_active",
        "re-apply still blocked 1s before cooldown expiry");
    clock.epochSec += 1;
    long bReapply = P12FriendMentorService.applyMentor(dao, reg70Id2, 4L, 7L);
    check(P12FriendMentorService.replyMentor(dao, 4L, bReapply, true), "re-bind succeeds after cooldown");
  }

  private static void testMentorGraduationRollingWindowCap(
      Database db, P12WaveStateDao dao, MutableClock clock) throws Exception {
    // Mentor 4 already has active bindings with PupilB (7) and PupilC (8); add PupilD (9) and PupilE (10)
    long reg70Id = P12FriendMentorService.registerMentor(dao, 4L, "Mentor70", 0, "M70", "CapTest");
    long bB =
        scalar(
            db,
            "SELECT id FROM p12_mentor_binding WHERE mentor_id=4 AND apprentice_id=7 AND status='ACTIVE'");
    long bC =
        scalar(
            db,
            "SELECT id FROM p12_mentor_binding WHERE mentor_id=4 AND apprentice_id=8 AND status='ACTIVE'");
    long bD = P12FriendMentorService.applyMentor(dao, reg70Id, 4L, 9L);
    check(P12FriendMentorService.replyMentor(dao, 4L, bD, true), "accept PupilD");

    // Graduate 3 apprentices within 24h window -> first verify apprentice <60 cannot graduate via claim
    exec(db, "UPDATE game_character SET level=59 WHERE id=7");
    P12FriendMentorService.recordMilestone(dao, bB, P12FriendMentorService.GRADUATION_POINTS);
    long mGoldLow = scalar(db, "SELECT gold FROM game_character WHERE id=4");
    long pGoldLow = scalar(db, "SELECT gold FROM game_character WHERE id=7");
    check(
        !MentorGraduation.claim(dao, bB),
        "apprentice level 59 with >=100 milestones rejected by MentorGraduation.claim");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE' AND graduation_claimed=0", bB)
            == 1L,
        "apprentice <60 binding remains ACTIVE after rejected claim");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=4") == mGoldLow
            && scalar(db, "SELECT gold FROM game_character WHERE id=7") == pGoldLow,
        "apprentice <60 rejected claim grants no gold");

    // Level apprentices to 60 -> all 3 graduations within 24h cap succeed
    exec(db, "UPDATE game_character SET level=60 WHERE id IN (7,8,9)");
    check(MentorGraduation.claim(dao, bB), "apprentice level 60 succeeds via MentorGraduation.claim");
    for (long bid : new long[] {bC, bD}) {
      P12FriendMentorService.recordMilestone(dao, bid, P12FriendMentorService.GRADUATION_POINTS);
      check(P12FriendMentorService.claimGraduation(dao, bid), "graduation within 24h cap succeeds: " + bid);
    }

    // 4th apprentice within same 24h window -> rejected and binding/rewards rolled back
    long bE = P12FriendMentorService.applyMentor(dao, reg70Id, 4L, 10L);
    check(P12FriendMentorService.replyMentor(dao, 4L, bE, true), "accept PupilE");
    exec(db, "UPDATE game_character SET level=60 WHERE id=10");
    P12FriendMentorService.recordMilestone(dao, bE, P12FriendMentorService.GRADUATION_POINTS);
    long mentorGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=4");
    long pupilEGoldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=10");
    expectRejectCode(
        () -> P12FriendMentorService.claimGraduation(dao, bE),
        "mentor_graduation_rate_limit_reached",
        "4th graduation in 24h window rejected");
    check(
        scalar(
                db,
                "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE' AND graduation_claimed=0",
                bE)
            == 1L,
        "4th graduation rolled back binding status to ACTIVE");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=4") == mentorGoldBefore
            && scalar(db, "SELECT gold FROM game_character WHERE id=10") == pupilEGoldBefore,
        "4th graduation rolled back gold rewards");

    // Advance clock past 24h rolling window -> 4th graduation succeeds
    clock.epochSec += MentorGraduation.MENTOR_GRADUATION_WINDOW_SECONDS;
    check(P12FriendMentorService.claimGraduation(dao, bE), "4th graduation succeeds after 24h window");
  }

  private static String readWireWstring(PacketReader reader) {
    int units = reader.u16();
    check(units >= 1 && units * 2 <= reader.remaining(), "valid wstring units=" + units);
    byte[] raw = reader.bytes(units * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "null-terminated wstring");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static byte[] dispatchRaw(Database db, Session session, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(sink.size() == 1, "expected 1 raw reply for opcode 0x" + Integer.toHexString(opcode));
    return sink.get(0).body();
  }

  private static void testApplyListPendingOnlyAndBoardReplies(
      Database db, P12WaveStateDao dao, MutableClock clock) throws Exception {
    exec(
        db,
        "INSERT INTO account(id,login,password_hash,banned) VALUES "
            + "(20,'list_mentor_acc','',0),(21,'list_p1_acc','',0),(22,'list_p2_acc','',0),"
            + "(23,'list_p3_acc','',0),(24,'list_p4_acc','',0)");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) VALUES "
            + "(20,20,0,'ListMentor',1,70,10000,NULL),"
            + "(21,21,0,'PendingPupil',2,25,5000,NULL),"
            + "(22,22,0,'ActivePupil',2,30,5000,NULL),"
            + "(23,23,0,'BrokenPupil',2,35,5000,NULL),"
            + "(24,24,0,'GradPupil',2,59,5000,NULL)");
    Session mentor = makeSession(20, 20L, "list_mentor_acc");
    Session pendingPupil = makeSession(21, 21L, "list_p1_acc");
    Session activePupil = makeSession(22, 22L, "list_p2_acc");

    byte[] registBody =
        new PacketWriter()
            .u16(1)
            .bytes(RoleListBuilder.wstr("MentorRecruitTitle"))
            .bytes(RoleListBuilder.wstr("MentorRecruitMsg"))
            .toByteArray();
    Map<String, Object> regResp =
        dispatch(db, mentor, P12FriendMentorService.OP_REGIST_MENTOR, registBody);
    check(accepted(regResp), "ListMentor regist accepted");
    long regId = ((Number) regResp.get("OidRegist")).longValue();

    // Seed ACTIVE, BROKEN, GRADUATED, and PENDING bindings under the same mentor
    long activeId = P12FriendMentorService.applyMentor(dao, regId, 20L, 22L);
    check(P12FriendMentorService.replyMentor(dao, 20L, activeId, true), "seed ACTIVE");

    long brokenId = P12FriendMentorService.applyMentor(dao, regId, 20L, 23L);
    check(P12FriendMentorService.replyMentor(dao, 20L, brokenId, false), "seed BROKEN");

    long gradId = P12FriendMentorService.applyMentor(dao, regId, 20L, 24L);
    check(P12FriendMentorService.replyMentor(dao, 20L, gradId, true), "seed GRADUATED active");
    exec(db, "UPDATE game_character SET level=60 WHERE id=24");
    P12FriendMentorService.recordMilestone(dao, gradId, P12FriendMentorService.GRADUATION_POINTS);
    check(MentorGraduation.claim(dao, gradId), "seed GRADUATED claimed");

    byte[] applyBody =
        new PacketWriter()
            .u64(regId)
            .u64(20L)
            .u16(4)
            .bytes(RoleListBuilder.wstr("ApplicantOwnTitle"))
            .bytes(RoleListBuilder.wstr("ApplicantOwnMessage"))
            .toByteArray();
    Map<String, Object> applyResp =
        dispatch(db, pendingPupil, P12FriendMentorService.OP_APPLY_MENTOR, applyBody);
    check(accepted(applyResp), "PendingPupil apply accepted");
    long pendingApplyId = ((Number) applyResp.get("OidApply")).longValue();
    long pendingUpdatedAt =
        scalar(db, "SELECT updated_at FROM p12_mentor_binding WHERE id=?", pendingApplyId);
    long expectedApplyExpire =
        P12FriendMentorService.toAppleMicros(
            pendingUpdatedAt + P12FriendMentorService.MENTOR_APPLY_EXPIRE_SECONDS);

    // 0xB2C2: returns ONLY the PENDING row, preserves applicant fields, carries b.id as OidApply, Apple micros ExpiredTime
    byte[] page1Req = new PacketWriter().u16(1).u16(10).toByteArray();
    byte[] applyListRaw =
        dispatchRaw(db, mentor, P12FriendMentorService.OP_MENTOR_APPLY_LIST, page1Req);
    PacketReader ar = new PacketReader(applyListRaw);
    check(ar.u32() == 0L, "0xB2C2 Result == 0");
    check(ar.u16() == 16407 && ar.u16() == 14652, "0xB2C2 ApplyInfos array header");
    check(ar.u32() == 1L, "0xB2C2 returns only 1 PENDING row out of 4 statuses");
    check(
        ar.u16() == P12BinaryWireCodec.itemTag16(0) && ar.u16() == MentorReadModel.ENROLLMENT_INFO_TYPE16,
        "0xB2C2 item 0 header");
    long decodedOidApply = ar.u64();
    long decodedOidPlayer = ar.u64();
    readWireWstring(ar); // classType
    String decodedName = readWireWstring(ar);
    String decodedTitle = readWireWstring(ar);
    String decodedMsg = readWireWstring(ar);
    long decodedLevel = ar.u32();
    int decodedTimeType = ar.u16();
    ar.u64(); // villageDps
    ar.u8(); // isOverCome
    check(
        ar.u16() == MentorReadModel.EXPIRED_TIME_TAG16 && ar.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "0xB2C2 ExpiredTime header");
    long decodedExpiredTime = ar.u64();
    check(ar.u16() == 1 && ar.u16() == 10 && ar.u32() == 1L && ar.remaining() == 0, "0xB2C2 paging tail");
    check(decodedOidApply == pendingApplyId, "0xB2C2 decoded OidApply == b.id");
    check(decodedOidPlayer == 21L && "PendingPupil".equals(decodedName), "0xB2C2 applicant identity");
    check("ApplicantOwnTitle".equals(decodedTitle), "0xB2C2 preserves applicant title");
    check("ApplicantOwnMessage".equals(decodedMsg), "0xB2C2 preserves applicant message");
    check(decodedLevel == 25L && decodedTimeType == 4, "0xB2C2 preserves applicant level and timeType");
    check(
        decodedExpiredTime == expectedApplyExpire && decodedExpiredTime > 10_000_000_000_000_000L,
        "0xB2C2 ExpiredTime is Apple microseconds with 7-day expiry");

    // Decoded OidApply directly drives 0xBF03 approval
    check(
        accepted(
            dispatch(
                db,
                mentor,
                P12FriendMentorService.OP_REPLY_MENTOR,
                new PacketWriter().u64(decodedOidApply).u8(1).toByteArray())),
        "0xBF03 accepts using OidApply decoded from 0xB2C2");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='ACTIVE'", decodedOidApply)
            == 1L,
        "0xBF03 transitioned binding to ACTIVE");
    // After approval, 0xB2C2 returns 0 rows
    PacketReader emptyApplies =
        new PacketReader(dispatchRaw(db, mentor, P12FriendMentorService.OP_MENTOR_APPLY_LIST, page1Req));
    check(emptyApplies.u32() == 0L && emptyApplies.u16() == 16407 && emptyApplies.u16() == 14652,
        "0xB2C2 empty header");
    check(emptyApplies.u32() == 0L, "0xB2C2 returns 0 after PENDING approved");

    // Apprentice can also decode OidApply from 0xB2C2 and directly cancel via 0x1190 DeleteMentorInfo
    Session brokenPupil = makeSession(23, 23L, "list_p3_acc");
    byte[] cancelApplyBody =
        new PacketWriter()
            .u64(regId)
            .u64(20L)
            .u16(2)
            .bytes(RoleListBuilder.wstr("CancelableTitle"))
            .bytes(RoleListBuilder.wstr("CancelableMsg"))
            .toByteArray();
    Map<String, Object> cancelApplyResp =
        dispatch(db, brokenPupil, P12FriendMentorService.OP_APPLY_MENTOR, cancelApplyBody);
    check(accepted(cancelApplyResp), "BrokenPupil re-apply accepted");
    long cancelTargetId = ((Number) cancelApplyResp.get("OidApply")).longValue();
    PacketReader cancelReader =
        new PacketReader(dispatchRaw(db, brokenPupil, P12FriendMentorService.OP_MENTOR_APPLY_LIST, page1Req));
    check(cancelReader.u32() == 0L && cancelReader.u16() == 16407 && cancelReader.u16() == 14652
            && cancelReader.u32() == 1L,
        "0xB2C2 apprentice view returns only 1 PENDING apply");
    check(
        cancelReader.u16() == P12BinaryWireCodec.itemTag16(0)
            && cancelReader.u16() == MentorReadModel.ENROLLMENT_INFO_TYPE16,
        "0xB2C2 apprentice item 0 header");
    long decodedCancelOidApply = cancelReader.u64();
    check(decodedCancelOidApply == cancelTargetId, "0xB2C2 apprentice OidApply == b.id");
    check(
        accepted(
            dispatch(
                db,
                brokenPupil,
                P12FriendMentorService.OP_DELETE_MENTOR,
                new PacketWriter().u64(0L).u64(decodedCancelOidApply).toByteArray())),
        "0x1190 cancels PENDING apply using OidApply decoded from 0xB2C2");
    check(
        scalar(db, "SELECT COUNT(*) FROM p12_mentor_binding WHERE id=? AND status='BROKEN'", decodedCancelOidApply)
            == 1L,
        "0x1190 transitioned PENDING apply to BROKEN");

    // 0xA2BE RegistList ExpiredTime is Apple microseconds
    long regUpdatedAt = scalar(db, "SELECT updated_at FROM p12_mentor_registration WHERE id=?", regId);
    long expectedRegExpire =
        P12FriendMentorService.toAppleMicros(
            regUpdatedAt + P12FriendMentorService.MENTOR_REGIST_EXPIRE_SECONDS);
    PacketReader rr =
        new PacketReader(dispatchRaw(db, mentor, P12FriendMentorService.OP_MENTOR_REGIST_LIST, page1Req));
    check(rr.u32() == 0L && rr.u16() == 61792 && rr.u16() == 14652 && rr.u32() >= 1L, "0xA2BE header");
    check(
        rr.u16() == P12BinaryWireCodec.itemTag16(0) && rr.u16() == MentorReadModel.ENROLLMENT_INFO_TYPE16,
        "0xA2BE item 0 header");
    check(rr.u64() == regId && rr.u64() == 20L, "0xA2BE top registration is ListMentor");
    readWireWstring(rr);
    readWireWstring(rr);
    readWireWstring(rr);
    readWireWstring(rr);
    rr.u32();
    rr.u16();
    rr.u64();
    rr.u8();
    check(
        rr.u16() == MentorReadModel.EXPIRED_TIME_TAG16 && rr.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "0xA2BE ExpiredTime header");
    long regExpiredTime = rr.u64();
    check(
        regExpiredTime == expectedRegExpire && regExpiredTime > 10_000_000_000_000_000L,
        "0xA2BE ExpiredTime is Apple microseconds with 7-day expiry");

    // 0x2D4D post + 0x97BE reply -> 0xBF3E returns both main post and reply with Apple microseconds
    byte[] postBody =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr("MainBoardTitle"))
            .bytes(RoleListBuilder.wstr("MainBoardContent"))
            .toByteArray();
    check(accepted(dispatch(db, mentor, P12FriendMentorService.OP_MENTOR_BOARD_POST, postBody)),
        "0x2D4D board post accepted");
    long mainPostId =
        scalar(db, "SELECT id FROM p12_mentor_board WHERE author_id=20 AND parent_id=0 ORDER BY id DESC LIMIT 1");
    clock.epochSec += 60;
    byte[] replyBody =
        new PacketWriter()
            .u64(mainPostId)
            .bytes(RoleListBuilder.wstr("ReplyBoardContent"))
            .toByteArray();
    check(accepted(dispatch(db, activePupil, P12FriendMentorService.OP_MENTOR_BOARD_REPLY, replyBody)),
        "0x97BE board reply accepted");
    long replyPostId =
        scalar(db, "SELECT id FROM p12_mentor_board WHERE parent_id=? ORDER BY id DESC LIMIT 1", mainPostId);
    long mainCreatedAt = scalar(db, "SELECT created_at FROM p12_mentor_board WHERE id=?", mainPostId);
    long replyCreatedAt = scalar(db, "SELECT created_at FROM p12_mentor_board WHERE id=?", replyPostId);

    PacketReader br =
        new PacketReader(dispatchRaw(db, mentor, P12FriendMentorService.OP_MENTOR_BOARD_LIST, page1Req));
    check(br.u32() == 0L && br.u16() == 34631 && br.u16() == 14652, "0xBF3E header");
    check(br.u32() == 2L, "0xBF3E returns both main post and reply");

    // Entry 0: main post
    check(
        br.u16() == P12BinaryWireCodec.itemTag16(0) && br.u16() == MentorReadModel.MENTOR_BOARD_ENTRY_TYPE16,
        "0xBF3E entry 0 header");
    check(br.u64() == mainPostId && br.u64() == 20L, "0xBF3E main post ids");
    check("ListMentor".equals(readWireWstring(br)), "0xBF3E main post author");
    check("MainBoardTitle".equals(readWireWstring(br)), "0xBF3E main post title");
    check("MainBoardContent".equals(readWireWstring(br)), "0xBF3E main post content");
    check(
        br.u16() == MentorReadModel.BOARD_CREATED_TIME_TAG16 && br.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "0xBF3E main post datetime header");
    long mainWireTime = br.u64();
    check(
        mainWireTime == P12FriendMentorService.toAppleMicros(mainCreatedAt)
            && mainWireTime > 10_000_000_000_000_000L,
        "0xBF3E main post createdAt is Apple microseconds");

    // Entry 1: reply post
    check(
        br.u16() == P12BinaryWireCodec.itemTag16(1) && br.u16() == MentorReadModel.MENTOR_BOARD_ENTRY_TYPE16,
        "0xBF3E entry 1 header");
    check(br.u64() == replyPostId && br.u64() == 22L, "0xBF3E reply post ids");
    check("ActivePupil".equals(readWireWstring(br)), "0xBF3E reply author");
    check(readWireWstring(br).isEmpty(), "0xBF3E reply title empty");
    check("ReplyBoardContent".equals(readWireWstring(br)), "0xBF3E reply content visible");
    check(
        br.u16() == MentorReadModel.BOARD_CREATED_TIME_TAG16 && br.u16() == P12BinaryWireCodec.DATETIME_TYPE_TAG,
        "0xBF3E reply datetime header");
    long replyWireTime = br.u64();
    check(
        replyWireTime == P12FriendMentorService.toAppleMicros(replyCreatedAt)
            && replyWireTime > mainWireTime,
        "0xBF3E reply createdAt is Apple microseconds");
    check(br.u16() == 1 && br.u16() == 10 && br.u32() == 1L && br.remaining() == 0, "0xBF3E paging tail");
  }

  private static String[] readFirstEnrollmentTexts(byte[] raw) {
    PacketReader r = new PacketReader(raw);
    check(r.u32() == 0L, "enrollment list Result == 0");
    r.u16();
    r.u16();
    check(r.u32() >= 1L, "enrollment list non-empty");
    r.u16();
    r.u16();
    r.u64();
    r.u64();
    readWireWstring(r);
    readWireWstring(r);
    return new String[] {readWireWstring(r), readWireWstring(r)};
  }

  private static List<String[]> readBoardTexts(byte[] raw, int expectedCount) {
    PacketReader r = new PacketReader(raw);
    check(r.u32() == 0L, "board list Result == 0");
    r.u16();
    r.u16();
    long count = r.u32();
    check(count >= expectedCount, "board list has at least " + expectedCount + " entries");
    List<String[]> out = new ArrayList<>();
    for (int i = 0; i < expectedCount; i++) {
      r.u16();
      r.u16();
      r.u64();
      r.u64();
      readWireWstring(r);
      out.add(new String[] {readWireWstring(r), readWireWstring(r)});
      r.u16();
      r.u16();
      r.u64();
    }
    return out;
  }

  private static void testMentorTextSanitization(Database db) throws Exception {
    exec(
        db,
        "INSERT INTO account(id,login,password_hash,banned) VALUES "
            + "(30,'san_mentor_acc','',0),(31,'san_pupil_acc','',0)");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) VALUES "
            + "(30,30,0,'SanMentor',1,70,10000,NULL),(31,31,0,'SanPupil',2,30,5000,NULL)");
    Session mentor = makeSession(30, 30L, "san_mentor_acc");
    Session pupil = makeSession(31, 31L, "san_pupil_acc");
    String rawTag = "<font color=\"#ff0000\">X</font>";
    String escTag = "&lt;font color=\"#ff0000\"&gt;X&lt;/font&gt;";
    String rawAmp = "A&B \uD83C\uDF19";
    String escAmp = "A&amp;B \uD83C\uDF19";

    // 1. 4 条入口转义 <、>、& 且列表下发不二次转义
    byte[] regBody =
        new PacketWriter()
            .u16(1)
            .bytes(RoleListBuilder.wstr(rawTag))
            .bytes(RoleListBuilder.wstr(rawAmp))
            .toByteArray();
    Map<String, Object> regResp = dispatch(db, mentor, P12FriendMentorService.OP_REGIST_MENTOR, regBody);
    check(accepted(regResp), "markup OP_REGIST_MENTOR accepted");
    check(escTag.equals(regResp.get("Title")) && escAmp.equals(regResp.get("Message")),
        "OP_REGIST_MENTOR reply escaped markup and preserved emoji");
    long regId = ((Number) regResp.get("OidRegist")).longValue();
    check(
        escTag.equals(scalarString(db, "SELECT title FROM p12_mentor_registration WHERE id=?", regId))
            && escAmp.equals(scalarString(db, "SELECT message FROM p12_mentor_registration WHERE id=?", regId)),
        "p12_mentor_registration persisted escaped text");
    byte[] page1 = new PacketWriter().u16(1).u16(10).toByteArray();
    String[] regListTexts = readFirstEnrollmentTexts(
        dispatchRaw(db, mentor, P12FriendMentorService.OP_MENTOR_REGIST_LIST, page1));
    check(escTag.equals(regListTexts[0]) && escAmp.equals(regListTexts[1]),
        "OP_MENTOR_REGIST_LIST does not double-escape");

    byte[] applyBody =
        new PacketWriter()
            .u64(regId)
            .u64(30L)
            .u16(2)
            .bytes(RoleListBuilder.wstr(rawTag))
            .bytes(RoleListBuilder.wstr("A&B"))
            .toByteArray();
    Map<String, Object> applyResp = dispatch(db, pupil, P12FriendMentorService.OP_APPLY_MENTOR, applyBody);
    check(accepted(applyResp), "markup OP_APPLY_MENTOR accepted");
    check(escTag.equals(applyResp.get("Title")) && "A&amp;B".equals(applyResp.get("Message")),
        "OP_APPLY_MENTOR reply escaped markup");
    long applyId = ((Number) applyResp.get("OidApply")).longValue();
    check(
        escTag.equals(scalarString(db, "SELECT title FROM p12_mentor_binding WHERE id=?", applyId))
            && "A&amp;B".equals(scalarString(db, "SELECT message FROM p12_mentor_binding WHERE id=?", applyId)),
        "p12_mentor_binding persisted escaped text");
    String[] applyListTexts = readFirstEnrollmentTexts(
        dispatchRaw(db, mentor, P12FriendMentorService.OP_MENTOR_APPLY_LIST, page1));
    check(escTag.equals(applyListTexts[0]) && "A&amp;B".equals(applyListTexts[1]),
        "OP_MENTOR_APPLY_LIST does not double-escape");

    testMentorBoardAndDisallowedText(db, mentor, pupil, regId, rawTag, escTag, page1);
    testLegacyUnescapedMentorRows(db, mentor, pupil, regId, page1);
  }

  private static void testMentorBoardAndDisallowedText(
      Database db, Session mentor, Session pupil, long regId, String rawTag, String escTag, byte[] page1)
      throws Exception {
    byte[] postBody =
        new PacketWriter()
            .bytes(RoleListBuilder.wstr(rawTag))
            .bytes(RoleListBuilder.wstr("A&B"))
            .toByteArray();
    check(accepted(dispatch(db, mentor, P12FriendMentorService.OP_MENTOR_BOARD_POST, postBody)),
        "markup OP_MENTOR_BOARD_POST accepted");
    long postId = scalar(db, "SELECT id FROM p12_mentor_board WHERE author_id=30 AND parent_id=0 ORDER BY id DESC LIMIT 1");
    byte[] replyBody =
        new PacketWriter().u64(postId).bytes(RoleListBuilder.wstr(rawTag + " A&B")).toByteArray();
    check(accepted(dispatch(db, pupil, P12FriendMentorService.OP_MENTOR_BOARD_REPLY, replyBody)),
        "markup OP_MENTOR_BOARD_REPLY accepted");
    long replyId = scalar(db, "SELECT id FROM p12_mentor_board WHERE parent_id=? ORDER BY id DESC LIMIT 1", postId);
    check(
        escTag.equals(scalarString(db, "SELECT title FROM p12_mentor_board WHERE id=?", postId))
            && "A&amp;B".equals(scalarString(db, "SELECT content FROM p12_mentor_board WHERE id=?", postId))
            && (escTag + " A&amp;B").equals(scalarString(db, "SELECT content FROM p12_mentor_board WHERE id=?", replyId)),
        "p12_mentor_board persisted escaped text");
    List<String[]> boardTexts = readBoardTexts(
        dispatchRaw(db, mentor, P12FriendMentorService.OP_MENTOR_BOARD_LIST, page1), 2);
    check(escTag.equals(boardTexts.get(0)[0]) && "A&amp;B".equals(boardTexts.get(0)[1]),
        "OP_MENTOR_BOARD_LIST post does not double-escape");
    check(boardTexts.get(1)[0].isEmpty() && (escTag + " A&amp;B").equals(boardTexts.get(1)[1]),
        "OP_MENTOR_BOARD_LIST reply does not double-escape");

    // 2. 双向格式符 U+202E、零宽符 U+200B、行分隔符 U+2028 与 ISO 控制字符均被拒绝
    String[] badInputs = {"Bad\u202EText", "Bad\u200BText", "Bad\u2028Text", "Bad\u0007Text"};
    for (String bad : badInputs) {
      check(!accepted(dispatch(db, mentor, P12FriendMentorService.OP_REGIST_MENTOR,
          new PacketWriter().u16(1).bytes(RoleListBuilder.wstr(bad)).bytes(RoleListBuilder.wstr("ok")).toByteArray())),
          "OP_REGIST_MENTOR rejects bad title");
      check(!accepted(dispatch(db, pupil, P12FriendMentorService.OP_APPLY_MENTOR,
          new PacketWriter().u64(regId).u64(30L).u16(1).bytes(RoleListBuilder.wstr("ok"))
              .bytes(RoleListBuilder.wstr(bad)).toByteArray())),
          "OP_APPLY_MENTOR rejects bad message");
      check(!accepted(dispatch(db, mentor, P12FriendMentorService.OP_MENTOR_BOARD_POST,
          new PacketWriter().bytes(RoleListBuilder.wstr(bad)).bytes(RoleListBuilder.wstr("ok")).toByteArray())),
          "OP_MENTOR_BOARD_POST rejects bad title");
      check(!accepted(dispatch(db, pupil, P12FriendMentorService.OP_MENTOR_BOARD_REPLY,
          new PacketWriter().u64(postId).bytes(RoleListBuilder.wstr(bad)).toByteArray())),
          "OP_MENTOR_BOARD_REPLY rejects bad content");
    }
    expectRejectCode(
        () -> SocialBody.sanitizeText("Lone\uD800Surrogate", 64, false, "invalid_mentor_title"),
        "invalid_mentor_title",
        "sanitizeText rejects lone surrogate with caller reason");
    check("\uD83C\uDF19".equals(SocialBody.sanitizeText("\uD83C\uDF19", 1, true, "invalid_mentor_title")),
        "sanitizeText counts emoji surrogate pair as 1 code point");
  }

  private static void testLegacyUnescapedMentorRows(
      Database db, Session mentor, Session pupil, long regId, byte[] page1) throws Exception {
    exec(
        db,
        "INSERT INTO p12_mentor_registration(character_id,actor_name,time_type,title,message,active,updated_at) "
            + "VALUES(30,'SanMentor',1,'<font color=\"#00ff00\">LegacyReg</font>','<b>R1&R2</b>',1,1760000100)");
    exec(
        db,
        "UPDATE p12_mentor_binding SET title='<font>LegacyApply</font>',message='<b>A1&A2</b>' "
            + "WHERE mentor_id=30 AND apprentice_id=31 AND status='PENDING'");
    exec(
        db,
        "INSERT INTO p12_mentor_board(author_id,parent_id,title,content,created_at) "
            + "VALUES(30,0,'<font>LegacyBoard</font>','<b>B1&B2</b>',1760000100)");

    String[] regTexts = readFirstEnrollmentTexts(
        dispatchRaw(db, mentor, P12FriendMentorService.OP_MENTOR_REGIST_LIST, page1));
    check(
        "&lt;font color=\"#00ff00\"&gt;LegacyReg&lt;/font&gt;".equals(regTexts[0])
            && "&lt;b&gt;R1&amp;R2&lt;/b&gt;".equals(regTexts[1]),
        "OP_MENTOR_REGIST_LIST escapes legacy unescaped row");

    String[] applyTexts = readFirstEnrollmentTexts(
        dispatchRaw(db, pupil, P12FriendMentorService.OP_MENTOR_APPLY_LIST, page1));
    check(
        "&lt;font&gt;LegacyApply&lt;/font&gt;".equals(applyTexts[0])
            && "&lt;b&gt;A1&amp;A2&lt;/b&gt;".equals(applyTexts[1]),
        "OP_MENTOR_APPLY_LIST escapes legacy unescaped row");

    List<String[]> boardTexts = readBoardTexts(
        dispatchRaw(db, mentor, P12FriendMentorService.OP_MENTOR_BOARD_LIST, page1), 1);
    check(
        "&lt;font&gt;LegacyBoard&lt;/font&gt;".equals(boardTexts.get(0)[0])
            && "&lt;b&gt;B1&amp;B2&lt;/b&gt;".equals(boardTexts.get(0)[1]),
        "OP_MENTOR_BOARD_LIST escapes legacy unescaped row");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("mentor-sec-reg-");
    Path dbPath = dir.resolve("mentor-sec.db");
    Clock originalClock = P12FriendMentorService.clock;
    MutableClock clock = new MutableClock();
    P12FriendMentorService.clock = clock;
    try (Database db = new Database(dbPath.toString())) {
      try {
        seed(db);
        P12WaveStateDao dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        testRegistrationAndApplyLevelGuards(db, dao);
        testTargetedBreakDeleteAndCooldown(db, dao, clock);
        testMentorGraduationRollingWindowCap(db, dao, clock);
        testApplyListPendingOnlyAndBoardReplies(db, dao, clock);
        testMentorTextSanitization(db);
        System.out.println("PASS: MentorSecurityRegression assertions=" + assertions);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      P12FriendMentorService.clock = originalClock;
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
