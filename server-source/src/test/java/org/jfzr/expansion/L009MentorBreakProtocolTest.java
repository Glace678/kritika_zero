package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l009.L009ExtensionRegistrar;
import org.jfzr.expansion.l009.L009MentorBreakRouter;
import org.jfzr.expansion.l009.L009MentorLoginHydrator;
import org.jfzr.expansion.l009.L009MentorPushBootstrap;
import org.jfzr.expansion.l009.L009MentorSnapshotEncoder;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/**
 * L009 独立扩展模块回归测试：验证 0x394F/0xA7D6/0x1A76 路由、0xDEE7/0xBCA0/0xEBEA 推送闭环、
 * 权限/超时回滚零推送、重登离线水合以及 0x3DD6 碰撞保护。
 */
public final class L009MentorBreakProtocolTest {
  private static final long BASE_EPOCH = 1_760_000_000L;

  private record CapturedPush(int characterId, Packet packet) {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l009-mentor-break-test-");
    String dbPath = tmpDir.resolve("l009-test.db").toString();
    Clock fixedClock = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH), ZoneOffset.UTC);
    L009MentorBreakRouter.setClockForTest(fixedClock);
    L009MentorLoginHydrator.setClockForTest(fixedClock);
    System.clearProperty(L009MentorBreakRouter.PROP_BREAK_AGREE_REPLY_OPCODE);
    System.clearProperty(L009MentorBreakRouter.PROP_ENABLED);

    try (Database db = new Database(dbPath, SoloBalance.from(new Properties()))) {
      seedAccountsAndCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      SessionManager sessions = new SessionManager();
      Session mentor = createSession(sessions, "s-mentor", "acc_mentor", 201);
      Session apprentice = createSession(sessions, "s-apprentice", "acc_pupil", 202);
      Session outsider = createSession(sessions, "s-outsider", "acc_outsider", 203);

      List<CapturedPush> pushes = new ArrayList<>();
      L009MentorPushBootstrap.install(
          sessions, (targetSession, pkt) -> pushes.add(new CapturedPush(targetSession.characterId(), pkt)));

      long bindingId = seedActiveBinding(db, 201L, 202L, 40);

      verifyRouteRegistration();
      verifyNegotiateAndDenyVia0x394F(db, dao, mentor, apprentice, outsider, bindingId, pushes);
      verifyOfflineHydrationWithPendingBreak(dao, mentor, apprentice, bindingId);
      verifyExpiredBreakRejectedZeroPush(db, dao, mentor, bindingId, pushes, fixedClock);
      verifyAgreeVia0x394FAndLegacy0xA7D6(db, dao, mentor, apprentice, bindingId, pushes);
      verifyForceBreakAndPenaltyHydration(db, dao, mentor, apprentice, sessions, pushes);
      verifyCollisionSwitchTo0x3DD6(db, dao, mentor, apprentice, pushes);
      verifyZeroHydrationWhenIdle(dao, outsider);
      verifyFullSnapshotEnrollmentApplyAndGraduation(db, dao, mentor, apprentice, outsider);
      verifyHydratorExceptionSafetyAndRegistrarHookBootstrap(tmpDir, dao, mentor);
      verifyUnauthenticatedZeroDdlOnFreshDb(tmpDir);
      verifyMonotonicPenaltyAndCooldown(db, dao, mentor, apprentice);

      System.out.println("ALL L009 MENTOR BREAK PROTOCOL TESTS PASSED");
    } finally {
      L009ExtensionRegistrar.resetForTest();
      L009MentorBreakRouter.setClockForTest(null);
      L009MentorLoginHydrator.setClockForTest(null);
      System.clearProperty(L009MentorBreakRouter.PROP_BREAK_AGREE_REPLY_OPCODE);
      System.clearProperty(L009MentorBreakRouter.PROP_ENABLED);
    }
  }

  private static void verifyRouteRegistration() {
    var builder = new UnifiedOpcodeDispatcher.Builder<GameHandler>(P12WaveRouter::isRedlineOpcode);
    L009ExtensionRegistrar.registerRoutes(builder);
    var dispatcher =
        builder.freeze(
            P12BinaryWireCodec::supportsC2s,
            new UnifiedOpcodeDispatcher.Target<>(
                "binary", UnifiedOpcodeDispatcher.Preparation.SESSION, (h, s, p) -> {}),
            new UnifiedOpcodeDispatcher.Target<>(
                "unregistered", UnifiedOpcodeDispatcher.Preparation.UNREGISTERED, (h, s, p) -> {}));
    check(
        "expansion.l009.mentorBreak".equals(dispatcher.resolve(0x394F, false, false).name()),
        "0x394F 已注册到 L009 扩展路由");
    check(
        "expansion.l009.mentorBreak".equals(dispatcher.resolve(0xA7D6, false, false).name()),
        "0xA7D6 兼容路由已注册到 L009 扩展路由");
    check(
        "expansion.l009.mentorBreak".equals(dispatcher.resolve(0x1A76, false, false).name()),
        "0x1A76 解约发起路由已注册到 L009 扩展路由");
  }

  private static void verifyNegotiateAndDenyVia0x394F(
      Database db,
      P12WaveStateDao dao,
      Session mentor,
      Session apprentice,
      Session outsider,
      long bindingId,
      List<CapturedPush> pushes)
      throws Exception {
    // 1. 徒弟通过 0x1A76 发起和平解约 -> 双方收到 0xBCA0 + 0xEBEA
    pushes.clear();
    List<Packet> breakReplies = new ArrayList<>();
    Packet negotiatePkt =
        new Packet(
            L009MentorBreakRouter.OP_C2S_BREAK_MENTOR,
            new PacketWriter()
                .u32(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE)
                .u64(bindingId)
                .toByteArray());
    check(
        L009MentorBreakRouter.handlePacket(dao, apprentice, negotiatePkt, breakReplies::add),
        "0x1A76 和平解约请求路由受理");
    check(breakReplies.size() == 1, "0x1A76 返回 1 个应答包");
    Map<String, Object> breakDecoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR),
            breakReplies.get(0).body());
    check(((Number) breakDecoded.get("Result")).intValue() == 0, "0x1A76 和平解约成功");
    check(
        hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE),
        "发起和平解约后双方均收到 0xBCA0 与 0xEBEA");

    // 2. 事务失败校验：发起人自同意 -> 拒绝且零推送，数据库状态不变
    pushes.clear();
    List<Packet> selfReplies = new ArrayList<>();
    Packet selfAgree = buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingId, true);
    L009MentorBreakRouter.handlePacket(dao, apprentice, selfAgree, selfReplies::add);
    check(decodeBreakAgreeResult(selfReplies.get(0)) == 1, "发起人自同意被拒绝");
    check(pushes.isEmpty(), "发起人自同意拒绝时零推送");
    check(
        scalarLong(db, "SELECT break_requester_id FROM p12_mentor_binding WHERE id=?", bindingId) == 202L,
        "自同意失败后 break_requester_id 保持不变");

    // 3. 事务失败校验：第三方越权 -> 拒绝且零推送
    pushes.clear();
    List<Packet> outsiderReplies = new ArrayList<>();
    L009MentorBreakRouter.handlePacket(dao, outsider, selfAgree, outsiderReplies::add);
    check(decodeBreakAgreeResult(outsiderReplies.get(0)) == 1, "第三方越权操作被拒绝");
    check(pushes.isEmpty(), "第三方越权拒绝时零推送");

    // 4. 事务失败校验：尾部多余字节 -> 拒绝且零推送
    pushes.clear();
    List<Packet> trailingReplies = new ArrayList<>();
    Packet badBody =
        new Packet(
            L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5,
            new PacketWriter().u64(bindingId).u8(1).u8(0x7F).toByteArray());
    L009MentorBreakRouter.handlePacket(dao, mentor, badBody, trailingReplies::add);
    check(decodeBreakAgreeResult(trailingReplies.get(0)) == 1, "尾部多余字节被拒绝");
    check(pushes.isEmpty(), "格式错误拒绝时零推送");

    // 5. 师父通过 0x394F 拒绝和平解约 -> 清空待审字段，向发起人推送 0xDEE7 + 0xBCA0
    pushes.clear();
    List<Packet> denyReplies = new ArrayList<>();
    Packet denyPkt = buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingId, false);
    L009MentorBreakRouter.handlePacket(dao, mentor, denyPkt, denyReplies::add);
    check(denyReplies.get(0).opcode() == L009MentorBreakRouter.OP_S2C_BREAK_AGREE_DEFAULT, "默认回包号为 0xF2DE");
    check(decodeBreakAgreeResult(denyReplies.get(0)) == 0, "0x394F 拒绝和平解约成功");
    check(
        "ACTIVE".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", bindingId))
            && scalarLong(db, "SELECT break_requester_id FROM p12_mentor_binding WHERE id=?", bindingId) == 0L,
        "拒绝后绑定保持 ACTIVE 且待审字段已清空");
    check(
        hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE),
        "拒绝路径向发起人推送 0xDEE7 与 0xBCA0，并向响应方推送最新 0xBCA0");
    Packet responderSnapPkt =
        findPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE);
    Map<String, Object> responderDecoded =
        P12BinaryWireCodec.decodeS2c(
            L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE, responderSnapPkt.body());
    check(
        ((Number) responderDecoded.get("OidRequest")).longValue() == 0L
            && ((Number) responderDecoded.get("OidPlayer_35")).longValue() == 0L,
        "响应方收到的 0xBCA0 已清空待审 BreakRequest 字段");
    Packet deniedPkt = findPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED);
    check(deniedPkt.body().length == 0, "0xDEE7 包体为空 (EMPTY)");
  }

  private static void verifyOfflineHydrationWithPendingBreak(
      P12WaveStateDao dao, Session mentor, Session apprentice, long bindingId) {
    // 徒弟再次发起和平解约，模拟师父离线后重登
    Packet negotiatePkt =
        new Packet(
            L009MentorBreakRouter.OP_C2S_BREAK_MENTOR,
            new PacketWriter()
                .u32(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE)
                .u64(bindingId)
                .toByteArray());
    L009MentorBreakRouter.handlePacket(dao, apprentice, negotiatePkt, pkt -> {});

    List<Packet> hydrated = new ArrayList<>();
    boolean sent = L009MentorLoginHydrator.onCharacterOnline(dao, mentor, hydrated::add);
    check(sent && hydrated.size() == 1, "重登存在待审解约时下发 1 条 0xBCA0");
    Packet pkt = hydrated.get(0);
    check(pkt.opcode() == L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE, "水合包协议号为 0xBCA0");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(
            L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE, pkt.body());
    check("MENTOR".equals(decoded.get("Type")), "水合角色类型为 MENTOR");
    check(((Number) decoded.get("OidRequest")).longValue() == bindingId, "BreakRequest.OidRequest 非 0 且等于绑定 ID");
    check(((Number) decoded.get("OidPlayer_35")).longValue() == 202L, "BreakRequest.OidPlayer 等于发起人 ID");
    long expectedExpireMicros =
        L009MentorSnapshotEncoder.toAppleMicros(
            BASE_EPOCH + P12FriendMentorService.BREAK_NEGOTIATE_WINDOW_SECONDS);
    check(
        ((Number) decoded.get("ExpireDate")).longValue() == expectedExpireMicros,
        "BreakRequest.ExpireDate 为准确的 Apple 微秒");
  }

  private static void verifyExpiredBreakRejectedZeroPush(
      Database db,
      P12WaveStateDao dao,
      Session mentor,
      long bindingId,
      List<CapturedPush> pushes,
      Clock baseClock)
      throws Exception {
    // 将时钟推进超过 24 小时窗口，确认超时请求被拒且零推送
    Clock expiredClock =
        Clock.fixed(
            Instant.ofEpochSecond(BASE_EPOCH + P12FriendMentorService.BREAK_NEGOTIATE_WINDOW_SECONDS + 10L),
            ZoneOffset.UTC);
    L009MentorBreakRouter.setClockForTest(expiredClock);
    try {
      pushes.clear();
      List<Packet> replies = new ArrayList<>();
      Packet agreePkt = buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingId, true);
      L009MentorBreakRouter.handlePacket(dao, mentor, agreePkt, replies::add);
      check(decodeBreakAgreeResult(replies.get(0)) == 1, "已过期的和平解约确认被拒绝");
      check(pushes.isEmpty(), "过期拒绝时零推送");
      check(
          "ACTIVE".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", bindingId)),
          "过期拒绝后数据库状态仍为 ACTIVE");
    } finally {
      L009MentorBreakRouter.setClockForTest(baseClock);
    }
  }

  private static void verifyAgreeVia0x394FAndLegacy0xA7D6(
      Database db,
      P12WaveStateDao dao,
      Session mentor,
      Session apprentice,
      long bindingId,
      List<CapturedPush> pushes)
      throws Exception {
    // 1. 师父通过 0x394F 同意和平解约 -> BROKEN，双方收到 0xBCA0 + 0xEBEA
    pushes.clear();
    List<Packet> agreeReplies = new ArrayList<>();
    Packet agree394F = buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingId, true);
    L009MentorBreakRouter.handlePacket(dao, mentor, agree394F, agreeReplies::add);
    check(decodeBreakAgreeResult(agreeReplies.get(0)) == 0, "0x394F 同意和平解约成功");
    check(
        "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", bindingId)),
        "0x394F 同意后 p12_mentor_binding 状态置为 BROKEN");
    check(
        hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE),
        "同意路径向双方推送 0xBCA0 与 0xEBEA");

    // 2. 兼容存量 0xA7D6 路径回归
    long binding2 = seedActiveBinding(db, 201L, 202L, 10);
    Packet neg2 =
        new Packet(
            L009MentorBreakRouter.OP_C2S_BREAK_MENTOR,
            new PacketWriter()
                .u32(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE)
                .u64(binding2)
                .toByteArray());
    L009MentorBreakRouter.handlePacket(dao, apprentice, neg2, pkt -> {});
    pushes.clear();
    List<Packet> legacyReplies = new ArrayList<>();
    Packet agreeA7D6 = buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_LEGACY, binding2, true);
    L009MentorBreakRouter.handlePacket(dao, mentor, agreeA7D6, legacyReplies::add);
    check(decodeBreakAgreeResult(legacyReplies.get(0)) == 0, "存量 0xA7D6 同意路径保持兼容");
    check(
        "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", binding2)),
        "存量 0xA7D6 同意后置为 BROKEN");
  }

  private static void verifyForceBreakAndPenaltyHydration(
      Database db,
      P12WaveStateDao dao,
      Session mentor,
      Session apprentice,
      SessionManager sessions,
      List<CapturedPush> pushes)
      throws Exception {
    long binding3 = seedActiveBinding(db, 201L, 202L, 25);
    // 模拟师父离线，验证离线安全丢弃不抛异常
    sessions.remove(mentor);
    try {
      pushes.clear();
      List<Packet> forceReplies = new ArrayList<>();
      Packet forcePkt =
          new Packet(
              L009MentorBreakRouter.OP_C2S_BREAK_MENTOR,
              new PacketWriter()
                  .u32(P12FriendMentorService.BREAK_REQUEST_FORCE)
                  .u64(binding3)
                  .toByteArray());
      L009MentorBreakRouter.handlePacket(dao, apprentice, forcePkt, forceReplies::add);
      check(
          "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", binding3)),
          "单方强解置为 BROKEN");
      check(
          hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
              && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE),
          "在线发起方收到强解 0xBCA0 + 0xEBEA");
      check(!hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE), "离线对方安全丢弃不抛异常");
    } finally {
      sessions.add(mentor);
    }

    // 强解方重登 -> 水合下发 0xBCA0，包含 Apple 微秒格式的 PenaltyExpireDateTime
    List<Packet> hydrated = new ArrayList<>();
    boolean sent = L009MentorLoginHydrator.onCharacterOnline(dao, apprentice, hydrated::add);
    check(sent && hydrated.size() == 1, "强解惩罚期重登下发 0xBCA0");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(
            L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE, hydrated.get(0).body());
    long expectedPenaltyMicros =
        L009MentorSnapshotEncoder.toAppleMicros(
            BASE_EPOCH + P12FriendMentorService.FORCE_BREAK_PENALTY_SECONDS);
    check(
        ((Number) decoded.get("PenaltyExpireDateTime")).longValue() == expectedPenaltyMicros,
        "重登 0xBCA0 包含准确的 Apple 微秒 PenaltyExpireDateTime");
  }

  private static void verifyCollisionSwitchTo0x3DD6(
      Database db,
      P12WaveStateDao dao,
      Session mentor,
      Session apprentice,
      List<CapturedPush> pushes)
      throws Exception {
    long binding4 = seedActiveBinding(db, 201L, 202L, 5);
    Packet neg4 =
        new Packet(
            L009MentorBreakRouter.OP_C2S_BREAK_MENTOR,
            new PacketWriter()
                .u32(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE)
                .u64(binding4)
                .toByteArray());
    L009MentorBreakRouter.handlePacket(dao, apprentice, neg4, pkt -> {});

    System.setProperty(L009MentorBreakRouter.PROP_BREAK_AGREE_REPLY_OPCODE, "0x3DD6");
    try {
      pushes.clear();
      List<Packet> replies = new ArrayList<>();
      Packet agree = buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, binding4, true);
      L009MentorBreakRouter.handlePacket(dao, mentor, agree, replies::add);
      Packet reply = replies.get(0);
      check(reply.opcode() == 0x3DD6, "系统属性切换回包号至 0x3DD6 生效");
      check(reply.body().length == 4, "0x3DD6 显式按 Result|i32 编码 4 字节而非 NewLeader|wstring");
      check(new PacketReader(reply.body()).u32() == 0L, "0x3DD6 回包 Result=0");
    } finally {
      System.clearProperty(L009MentorBreakRouter.PROP_BREAK_AGREE_REPLY_OPCODE);
    }
  }

  private static void verifyZeroHydrationWhenIdle(P12WaveStateDao dao, Session outsider) {
    List<Packet> hydrated = new ArrayList<>();
    boolean sent = L009MentorLoginHydrator.onCharacterOnline(dao, outsider, hydrated::add);
    check(!sent && hydrated.isEmpty(), "无有效师徒状态与惩罚的角色重登跳过 0xBCA0 下发");
  }

  private static void verifyFullSnapshotEnrollmentApplyAndGraduation(
      Database db, P12WaveStateDao dao, Session mentor, Session apprentice, Session outsider)
      throws Exception {
    // 1. 插入招募卡、待审申请与出师记录
    long registId;
    long applyId;
    long graduatedAt = BASE_EPOCH - 3600L;
    try (Connection conn = db.open()) {
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO p12_mentor_registration(character_id, actor_name, time_type, title, message, active, updated_at) "
                  + "VALUES(201, 'MasterZero', 2, 'RecruitTitle', 'WelcomePupil', 1, ?)",
              Statement.RETURN_GENERATED_KEYS)) {
        ps.setLong(1, BASE_EPOCH);
        ps.executeUpdate();
        try (ResultSet rs = ps.getGeneratedKeys()) {
          check(rs.next(), "插入招募卡返回 ID");
          registId = rs.getLong(1);
        }
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO p12_mentor_binding(regist_id, mentor_id, apprentice_id, status, "
                  + "milestone_points, graduation_claimed, title, message, time_type, updated_at) "
                  + "VALUES(?, 201, 203, 'PENDING', 0, 0, 'ApplyTitle', 'PleaseAccept', 3, ?)",
              Statement.RETURN_GENERATED_KEYS)) {
        ps.setLong(1, registId);
        ps.setLong(2, BASE_EPOCH);
        ps.executeUpdate();
        try (ResultSet rs = ps.getGeneratedKeys()) {
          check(rs.next(), "插入待审拜师申请返回 ID");
          applyId = rs.getLong(1);
        }
      }
      try (PreparedStatement ps =
          conn.prepareStatement(
              "INSERT INTO p12_mentor_binding(regist_id, mentor_id, apprentice_id, status, "
                  + "milestone_points, graduation_claimed, updated_at) "
                  + "VALUES(?, 201, 202, 'GRADUATED', 100, 1, ?)")) {
        ps.setLong(1, registId);
        ps.setLong(2, graduatedAt);
        ps.executeUpdate();
      }
    }

    // 2. 校验师傅快照包含 Enrollment (字段 20-31) 与非空 ApplyRequestInfos (字段 32)
    L009MentorSnapshotEncoder.MentorSnapshot mentorSnap;
    try (Connection conn = db.open()) {
      mentorSnap = L009MentorSnapshotEncoder.querySnapshot(conn, 201L, BASE_EPOCH, false);
    }
    check(mentorSnap.hasHydratableState(), "包含招募卡/待审申请/出师记录的角色 hasHydratableState 为 true");
    Packet mentorPkt = L009MentorSnapshotEncoder.encodeTotalMentoringPacket(mentorSnap);
    DecodedTotalMentoring decodedMentor = decodeTotalMentoringWire(mentorPkt.body());
    check(decodedMentor.graduateCount() == 1, "师傅 GraduateCount=1");
    check(decodedMentor.enrollmentOidRegist() == registId, "Enrollment.OidRegist 匹配");
    check(decodedMentor.enrollmentOidPlayer() == 201L, "Enrollment.OidPlayer 匹配");
    check("RecruitTitle".equals(decodedMentor.enrollmentTitle()), "Enrollment.Title 匹配");
    check("WelcomePupil".equals(decodedMentor.enrollmentMessage()), "Enrollment.Message 匹配");
    check(decodedMentor.enrollmentTimeType() == 2, "Enrollment.TimeType 匹配");
    check(decodedMentor.enrollmentExpiredTime() > 0L, "Enrollment.ExpiredTime 非 0");
    check(decodedMentor.applyCount() == 1, "ApplyRequestInfos 包含 1 条待审申请");
    check(decodedMentor.firstApplyKey() == applyId, "ApplyRequestInfos key 等于 applyId");
    check(decodedMentor.firstApplyRegistId() == registId, "ApplyRequestInfos value.OidRegist 匹配");
    check(decodedMentor.firstApplyPlayerId() == 203L, "ApplyRequestInfos value.OidPlayer 匹配");
    check("ApplyTitle".equals(decodedMentor.firstApplyTitle()), "ApplyRequestInfos value.Title 匹配");

    // 3. 校验已出师徒弟快照包含真实 GraduateMentorName 与 GraduateDateTime_37，且仅有出师记录时可水合
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_mentor_penalty WHERE character_id=202");
      st.execute("DELETE FROM p12_mentor_cooldown WHERE character_id=202");
    }
    L009MentorSnapshotEncoder.MentorSnapshot gradSnap;
    try (Connection conn = db.open()) {
      gradSnap = L009MentorSnapshotEncoder.querySnapshot(conn, 202L, BASE_EPOCH, false);
    }
    check(gradSnap.activeBinding() == null && !gradSnap.hasActivePenalty() && !gradSnap.hasActiveCooldown(),
        "徒弟无活跃绑定与惩罚冷却");
    check(gradSnap.hasHydratableState(), "仅有已出师记录时 hasHydratableState 返回 true");
    Packet gradPkt = L009MentorSnapshotEncoder.encodeTotalMentoringPacket(gradSnap);
    Map<String, Object> decodedGrad =
        P12BinaryWireCodec.decodeS2c(
            L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE, gradPkt.body());
    check(Boolean.TRUE.equals(decodedGrad.get("IsGraduated")), "已出师徒弟 IsGraduated=true");
    check("MasterZero".equals(decodedGrad.get("GraduateMentorName")), "GraduateMentorName 为真实师傅名");
    check(
        ((Number) decodedGrad.get("GraduateDateTime")).longValue()
            == L009MentorSnapshotEncoder.toAppleMicros(graduatedAt),
        "GraduateDateTime_37 为准确 Apple 微秒");

    // 4. 校验仅有有效冷却态的角色 hasHydratableState 返回 true
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_mentor_binding WHERE apprentice_id=203");
      st.execute(
          "INSERT OR REPLACE INTO p12_mentor_cooldown(character_id, cooldown_until) VALUES(203, "
              + (BASE_EPOCH + 3600L)
              + ")");
    }
    L009MentorSnapshotEncoder.MentorSnapshot cooldownSnap;
    try (Connection conn = db.open()) {
      cooldownSnap = L009MentorSnapshotEncoder.querySnapshot(conn, 203L, BASE_EPOCH, false);
    }
    check(cooldownSnap.hasActiveCooldown(), "冷却期内 hasActiveCooldown=true");
    check(cooldownSnap.hasHydratableState(), "仅有有效冷却态时 hasHydratableState 返回 true");
    List<Packet> hydratedCooldown = new ArrayList<>();
    check(
        L009MentorLoginHydrator.onCharacterOnline(dao, outsider, hydratedCooldown::add)
            && hydratedCooldown.size() == 1,
        "仅有有效冷却态的角色上线触发 0xBCA0 水合");
  }

  private static void verifyHydratorExceptionSafetyAndRegistrarHookBootstrap(
      Path tmpDir, P12WaveStateDao dao, Session mentor) throws Exception {
    // 1. 发送器抛异常时 onCharacterOnline 捕获并返回 false，不向外崩溃
    boolean result =
        L009MentorLoginHydrator.onCharacterOnline(
            dao,
            mentor,
            pkt -> {
              throw new IllegalStateException("simulated network send failure");
            });
    check(!result, "水合发送抛异常时不向外崩溃并返回 false");

    // 2. L009ExtensionRegistrar.onCharacterOnline 绑定 BOUND_CONTEXT 时自动装配推送钩子
    L009ExtensionRegistrar.resetForTest();
    check(!L009MentorPushBootstrap.isInstalled(), "resetForTest 后推送钩子未安装");
    try (Database ctxDb =
        new Database(
            tmpDir.resolve("ctx-hook-test.db").toString(), SoloBalance.from(new Properties()))) {
      ctxDb.applySchema();
      var cfg = org.jfzr.config.ServerConfig.load();
      var ctor =
          org.jfzr.game.GameContext.class.getDeclaredConstructor(
              org.jfzr.config.ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (var ctx = ctor.newInstance(cfg, ctxDb)) {
        L009ExtensionRegistrar.onCharacterOnline(ctx, mentor);
        check(
            L009MentorPushBootstrap.isInstalled(),
            "onCharacterOnline 绑定 BOUND_CONTEXT 时自动确保推送钩子就绪");
      }
    }
  }

  private static void verifyUnauthenticatedZeroDdlOnFreshDb(Path tmpDir) throws Exception {
    String freshPath = tmpDir.resolve("unauth-fresh.db").toString();
    try (Database freshDb = new Database(freshPath, SoloBalance.from(new Properties()))) {
      try (Connection conn = freshDb.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS account ("
                + "id INTEGER PRIMARY KEY, login TEXT NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "CREATE TABLE IF NOT EXISTS game_character ("
                + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
                + "class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70, "
                + "delete_at INTEGER)");
      }
      P12WaveStateDao freshDao = new P12WaveStateDao(freshDb);
      Session unauth = new Session("s-unauth", null, Stage.GAME);
      Session forged = new Session("s-forged", null, Stage.GAME);
      forged.account("no_such_user");
      forged.characterId(999);

      List<Packet> replies = new ArrayList<>();
      Packet agree394F = buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, 1L, true);
      Packet agreeA7D6 = buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_LEGACY, 1L, false);
      Packet break1A76 =
          new Packet(
              L009MentorBreakRouter.OP_C2S_BREAK_MENTOR,
              new PacketWriter().u32(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE).u64(1L).toByteArray());

      L009MentorBreakRouter.handlePacket(freshDao, unauth, agree394F, replies::add);
      L009MentorBreakRouter.handlePacket(freshDao, forged, agreeA7D6, replies::add);
      L009MentorBreakRouter.handlePacket(freshDao, forged, break1A76, replies::add);
      check(replies.size() == 3, "未鉴权会话收到 3 个拒绝回包");
      check(decodeBreakAgreeResult(replies.get(0)) == 1, "未登录 0x394F 返回 Result=1");
      check(decodeBreakAgreeResult(replies.get(1)) == 1, "伪造身份 0xA7D6 返回 Result=1");
      try (Connection conn = freshDb.open()) {
        check(!L009MentorSnapshotEncoder.tableExists(conn, "p12_mentor_binding"), "未鉴权请求零建表: p12_mentor_binding 不存在");
        check(!L009MentorSnapshotEncoder.tableExists(conn, "p12_mentor_penalty"), "未鉴权请求零建表: p12_mentor_penalty 不存在");
        check(!L009MentorSnapshotEncoder.tableExists(conn, "p12_mentor_cooldown"), "未鉴权请求零建表: p12_mentor_cooldown 不存在");
        check(!L009MentorSnapshotEncoder.tableExists(conn, "p12_wave_audit_log"), "未鉴权请求未触发 WaveStateSchema 写事务");
      }
    }
  }

  private static void verifyMonotonicPenaltyAndCooldown(
      Database db, P12WaveStateDao dao, Session mentor, Session apprentice) throws Exception {
    long longExpire = BASE_EPOCH + 10L * 86_400L;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_mentor_binding WHERE mentor_id=201 AND apprentice_id=202");
      st.execute(
          "INSERT OR REPLACE INTO p12_mentor_penalty(character_id, penalty_expire_at, reason, updated_at) "
              + "VALUES(202, " + longExpire + ", 'LONG_PENALTY', " + BASE_EPOCH + ")");
      st.execute(
          "INSERT OR REPLACE INTO p12_mentor_cooldown(character_id, cooldown_until) "
              + "VALUES(201, " + longExpire + "), (202, " + longExpire + ")");
    }
    long bindingId = seedActiveBinding(db, 201L, 202L, 0);
    List<Packet> replies = new ArrayList<>();
    Packet forcePkt =
        new Packet(
            L009MentorBreakRouter.OP_C2S_BREAK_MENTOR,
            new PacketWriter()
                .u32(P12FriendMentorService.BREAK_REQUEST_FORCE)
                .u64(bindingId)
                .toByteArray());
    L009MentorBreakRouter.handlePacket(dao, apprentice, forcePkt, replies::add);
    check(replies.size() == 1, "强解回包正常返回");
    check(
        scalarLong(db, "SELECT penalty_expire_at FROM p12_mentor_penalty WHERE character_id=202") == longExpire,
        "强解短惩罚不会缩短已有更长 penalty_expire_at");
    check(
        scalarLong(db, "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=201") == longExpire
            && scalarLong(db, "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=202") == longExpire,
        "强解短冷却不会缩短已有更长 cooldown_until");
  }

  private record DecodedTotalMentoring(
      int graduateCount,
      long enrollmentOidRegist,
      long enrollmentOidPlayer,
      String enrollmentTitle,
      String enrollmentMessage,
      int enrollmentTimeType,
      long enrollmentExpiredTime,
      int applyCount,
      long firstApplyKey,
      long firstApplyRegistId,
      long firstApplyPlayerId,
      String firstApplyTitle) {}

  private static DecodedTotalMentoring decodeTotalMentoringWire(byte[] body) {
    PacketReader r = new PacketReader(body);
    r.u16(); r.u16(); // MentoringInfo struct_hdr
    readWstr(r); // Type
    r.u32(); r.u32(); r.u32(); r.u32(); // MentorPoint, MenteePoint, TodayPoint, ReservedPoint
    int graduateCount = (int) r.u32();
    r.u8(); // IsGraduated
    readWstr(r); // GraduateMentorName
    r.u16(); r.u16(); r.u64(); // PenaltyExpireDateTime
    r.u16(); r.u16(); // OpponentInfo struct_hdr
    r.u64(); readWstr(r); readWstr(r); r.u64(); r.u32(); r.u32(); r.u32(); r.u8(); r.u8();
    r.u16(); r.u16(); // Enrollment struct_hdr
    long enrollRegist = r.u64();
    long enrollPlayer = r.u64();
    readWstr(r); readWstr(r); // ClassType, CharacterName
    String enrollTitle = readWstr(r);
    String enrollMsg = readWstr(r);
    r.u32(); // Level
    int enrollTimeType = r.u16();
    r.u64(); // VillageDps
    r.u8(); // IsOverCome
    r.u16(); r.u16();
    long enrollExpire = r.u64();
    r.u16(); r.u16(); // ApplyRequestInfos map header
    int applyCount = (int) r.u32();
    long firstKey = 0L;
    long firstRegist = 0L;
    long firstPlayer = 0L;
    String firstTitle = "";
    for (int i = 0; i < applyCount; i++) {
      long key = r.u64();
      r.u16();
      int valType = r.u16();
      check(valType == L009MentorSnapshotEncoder.ENROLLMENT_INFO_TYPE16, "ApplyRequestInfos value type16=9249");
      long aRegist = r.u64();
      long aPlayer = r.u64();
      readWstr(r); readWstr(r);
      String aTitle = readWstr(r);
      readWstr(r);
      r.u32(); r.u16(); r.u64(); r.u8();
      r.u16(); r.u16(); r.u64();
      if (i == 0) {
        firstKey = key;
        firstRegist = aRegist;
        firstPlayer = aPlayer;
        firstTitle = aTitle;
      }
    }
    r.u16(); r.u16(); r.u64(); r.u64(); r.u16(); r.u16(); r.u64(); // BreakRequest
    r.u16(); r.u16(); r.u64(); // GraduateDateTime
    check(r.remaining() == 0, "0xBCA0 完整解码无剩余字节");
    return new DecodedTotalMentoring(
        graduateCount,
        enrollRegist,
        enrollPlayer,
        enrollTitle,
        enrollMsg,
        enrollTimeType,
        enrollExpire,
        applyCount,
        firstKey,
        firstRegist,
        firstPlayer,
        firstTitle);
  }

  private static String readWstr(PacketReader r) {
    int units = r.u16();
    byte[] raw = r.bytes(units * 2);
    return new String(raw, 0, raw.length - 2, java.nio.charset.StandardCharsets.UTF_16LE);
  }

  private static Packet buildBreakAgreePacket(int opcode, long bindingId, boolean agree) {
    byte[] body = new PacketWriter().u64(bindingId).u8(agree ? 1 : 0).toByteArray();
    return new Packet(opcode, body);
  }

  private static int decodeBreakAgreeResult(Packet reply) {
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(L009MentorBreakRouter.OP_S2C_BREAK_AGREE_DEFAULT, reply.body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static boolean hasPush(List<CapturedPush> pushes, int characterId, int opcode) {
    return findPush(pushes, characterId, opcode) != null;
  }

  private static Packet findPush(List<CapturedPush> pushes, int characterId, int opcode) {
    for (CapturedPush push : pushes) {
      if (push.characterId() == characterId && push.packet().opcode() == opcode) {
        return push.packet();
      }
    }
    return null;
  }

  private static Session createSession(
      SessionManager manager, String id, String login, int characterId) {
    Session session = new Session(id, null, Stage.GAME);
    session.account(login);
    session.characterId(characterId);
    manager.add(session);
    return session;
  }

  private static void seedAccountsAndCharacters(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      P12FriendMentorService.ensureMentorSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS account ("
              + "id INTEGER PRIMARY KEY, login TEXT NOT NULL, banned INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL, "
              + "class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 70, "
              + "delete_at INTEGER)");
      st.execute("INSERT OR REPLACE INTO account(id, login, banned) VALUES(1, 'acc_mentor', 0)");
      st.execute("INSERT OR REPLACE INTO account(id, login, banned) VALUES(2, 'acc_pupil', 0)");
      st.execute("INSERT OR REPLACE INTO account(id, login, banned) VALUES(3, 'acc_outsider', 0)");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id, account_id, name, class_id, level, delete_at) "
              + "VALUES(201, 1, 'MasterZero', 1, 70, NULL)");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id, account_id, name, class_id, level, delete_at) "
              + "VALUES(202, 2, 'PupilOne', 3, 45, NULL)");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id, account_id, name, class_id, level, delete_at) "
              + "VALUES(203, 3, 'OutsiderTwo', 2, 60, NULL)");
    }
  }

  private static long seedActiveBinding(
      Database db, long mentorId, long apprenticeId, int milestonePoints) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO p12_mentor_binding(regist_id, mentor_id, apprentice_id, status, "
                    + "milestone_points, graduation_claimed, updated_at) "
                    + "VALUES(1, ?, ?, 'ACTIVE', ?, 0, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
      ps.setLong(1, mentorId);
      ps.setLong(2, apprenticeId);
      ps.setInt(3, milestonePoints);
      ps.setLong(4, BASE_EPOCH);
      ps.executeUpdate();
      try (ResultSet rs = ps.getGeneratedKeys()) {
        check(rs.next(), "插入 ACTIVE 师徒绑定返回自增 ID");
        return rs.getLong(1);
      }
    }
  }

  private static long scalarLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static String scalarText(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : "";
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }
}
