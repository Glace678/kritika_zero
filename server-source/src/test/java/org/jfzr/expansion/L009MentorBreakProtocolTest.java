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
import java.util.Optional;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l009.L009ExtensionRegistrar;
import org.jfzr.expansion.l009.L009MentorBreakEngine;
import org.jfzr.expansion.l009.L009MentorBreakGuardStore;
import org.jfzr.expansion.l009.L009MentorBreakRouter;
import org.jfzr.expansion.l009.L009MentorLoginHydrator;
import org.jfzr.expansion.l009.L009MentorPushBootstrap;
import org.jfzr.expansion.l009.L009MentorSnapshotEncoder;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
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
 * L009 统一师徒解约引擎回归测试：验证 0x394F/0xA7D6/0x1A76 统一状态机、600s 拒绝冷却与单日 5 次封顶、
 * 和平同意零惩罚+24h 重绑冷却、师徒对级里程碑去重、0xDEE7/0xBCA0/0xEBEA 三推送与 SocialRuntimeBridge 兼容、
 * 权限/超时回滚零推送、重登离线水合完整字段以及 0x3DD6 碰撞保护。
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
    System.clearProperty(L009MentorBreakEngine.PROP_DENY_DAILY_LIMIT);

    try (Database db = new Database(dbPath, SoloBalance.from(new Properties()))) {
      seedAccountsAndCharacters(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      SessionManager sessions = new SessionManager();
      Session mentor = createSession(sessions, "s-mentor", "acc_mentor", 201);
      Session apprentice = createSession(sessions, "s-apprentice", "acc_pupil", 202);
      Session outsider = createSession(sessions, "s-outsider", "acc_outsider", 203);

      List<CapturedPush> pushes = new ArrayList<>();
      L009MentorPushBootstrap.install(
          sessions,
          (targetSession, pkt) -> pushes.add(new CapturedPush(targetSession.characterId(), pkt)));

      long bindingId = seedActiveBinding(db, 201L, 202L, 40);

      verifyRouteRegistration();
      verifyNegotiateAndDenyVia0x394F(db, dao, mentor, apprentice, outsider, bindingId, pushes);
      long postCooldownEpoch = BASE_EPOCH + L009MentorBreakEngine.DEFAULT_PEACEFUL_DENY_COOLDOWN_SECONDS + 1L;
      verifyOfflineHydrationWithPendingBreak(
          db, dao, mentor, apprentice, bindingId, postCooldownEpoch);
      verifyExpiredBreakRejectedZeroPush(db, dao, mentor, bindingId, pushes, postCooldownEpoch);
      verifyAgreeVia0x394FAndLegacy0xA7D6(
          db, dao, mentor, apprentice, bindingId, pushes, postCooldownEpoch);
      verifyDailyDenyCapFiveAndNextDayReset(db, dao, mentor, apprentice, pushes);
      verifyPairMilestoneDedupe(db);
      verifyForceBreakAndPenaltyHydration(db, dao, mentor, apprentice, sessions, pushes);
      verifyCollisionSwitchTo0x3DD6(db, dao, mentor, apprentice, pushes);
      verifySocialRuntimeBridgeFallback(db, dao, mentor, apprentice);
      verifyZeroHydrationWhenIdle(dao, outsider);

      System.out.println("ALL L009 MENTOR BREAK PROTOCOL TESTS PASSED");
    } finally {
      L009ExtensionRegistrar.resetForTest();
      P12SocialService.setSocialPacketPusher(null);
      P12SocialService.setSocialPresenceLookup(null);
      System.clearProperty(L009MentorBreakRouter.PROP_BREAK_AGREE_REPLY_OPCODE);
      System.clearProperty(L009MentorBreakRouter.PROP_ENABLED);
      System.clearProperty(L009MentorBreakEngine.PROP_DENY_DAILY_LIMIT);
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
    Packet negotiatePkt = buildBreakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId);
    check(
        L009MentorBreakRouter.handlePacket(dao, apprentice, negotiatePkt, breakReplies::add),
        "0x1A76 和平解约请求路由受理");
    check(breakReplies.size() == 1, "0x1A76 返回 1 个应答包");
    check(decodeBreakReplyResult(breakReplies.get(0)) == 0, "0x1A76 和平解约成功");
    check(
        hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE),
        "发起和平解约后双方均收到 0xBCA0 与 0xEBEA");

    // 2. 事务失败校验：发起人自同意 -> 拒绝且零推送，数据库状态不变
    pushes.clear();
    List<Packet> selfReplies = new ArrayList<>();
    Packet selfAgree =
        buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingId, true);
    L009MentorBreakRouter.handlePacket(dao, apprentice, selfAgree, selfReplies::add);
    check(decodeBreakAgreeResult(selfReplies.get(0)) == 1, "发起人自同意被拒绝");
    check(pushes.isEmpty(), "发起人自同意拒绝时零推送");
    check(
        scalarLong(db, "SELECT break_requester_id FROM p12_mentor_binding WHERE id=?", bindingId)
            == 202L,
        "自同意失败后 break_requester_id 保持不变");

    // 3. 事务失败校验：第三方越权 -> 0x394F 与 0x1A76 均拒绝且零推送
    pushes.clear();
    List<Packet> outsiderReplies = new ArrayList<>();
    L009MentorBreakRouter.handlePacket(dao, outsider, selfAgree, outsiderReplies::add);
    check(decodeBreakAgreeResult(outsiderReplies.get(0)) == 1, "第三方越权 0x394F 被拒绝");
    check(pushes.isEmpty(), "第三方越权拒绝时零推送");
    List<Packet> outsiderBreakReplies = new ArrayList<>();
    L009MentorBreakRouter.handlePacket(dao, outsider, negotiatePkt, outsiderBreakReplies::add);
    check(decodeBreakReplyResult(outsiderBreakReplies.get(0)) == 1, "第三方越权 0x1A76 被拒绝");
    check(pushes.isEmpty(), "第三方越权 0x1A76 拒绝时零推送");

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

    // 5. 师父通过 0x394F 拒绝和平解约 -> 清空待审字段，写 600s 拒绝冷却，推送 0xDEE7 + 0xBCA0
    pushes.clear();
    List<Packet> denyReplies = new ArrayList<>();
    Packet denyPkt =
        buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingId, false);
    L009MentorBreakRouter.handlePacket(dao, mentor, denyPkt, denyReplies::add);
    check(
        denyReplies.get(0).opcode() == L009MentorBreakRouter.OP_S2C_BREAK_AGREE_DEFAULT,
        "默认回包号为 0xF2DE");
    check(decodeBreakAgreeResult(denyReplies.get(0)) == 0, "0x394F 拒绝和平解约成功");
    check(
        "ACTIVE".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", bindingId))
            && scalarLong(db, "SELECT break_requester_id FROM p12_mentor_binding WHERE id=?", bindingId)
                == 0L,
        "拒绝后绑定保持 ACTIVE 且待审字段已清空");
    check(
        hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE),
        "拒绝路径向发起人推送 0xDEE7 并向双方推送 0xBCA0");
    Packet deniedPkt =
        findPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED);
    check(deniedPkt.body().length == 0, "0xDEE7 包体为空 (EMPTY)");

    // 6. 拒绝后 600 秒冷却期拦截重发，零推送
    pushes.clear();
    List<Packet> cooldownReplies = new ArrayList<>();
    L009MentorBreakRouter.handlePacket(dao, apprentice, negotiatePkt, cooldownReplies::add);
    check(decodeBreakReplyResult(cooldownReplies.get(0)) == 1, "拒绝后立即重发被 600s 冷却拦截");
    check(pushes.isEmpty(), "冷却拦截时零推送");
    L009MentorBreakRouter.setClockForTest(
        Clock.fixed(
            Instant.ofEpochSecond(
                BASE_EPOCH + L009MentorBreakEngine.DEFAULT_PEACEFUL_DENY_COOLDOWN_SECONDS - 1L),
            ZoneOffset.UTC));
    cooldownReplies.clear();
    L009MentorBreakRouter.handlePacket(dao, apprentice, negotiatePkt, cooldownReplies::add);
    check(decodeBreakReplyResult(cooldownReplies.get(0)) == 1, "599 秒时仍被拒绝冷却拦截");
    check(pushes.isEmpty(), "599 秒冷却拦截时零推送");
  }

  private static void verifyOfflineHydrationWithPendingBreak(
      Database db,
      P12WaveStateDao dao,
      Session mentor,
      Session apprentice,
      long bindingId,
      long postCooldownEpoch)
      throws Exception {
    Clock postCooldownClock = Clock.fixed(Instant.ofEpochSecond(postCooldownEpoch), ZoneOffset.UTC);
    L009MentorBreakRouter.setClockForTest(postCooldownClock);
    L009MentorLoginHydrator.setClockForTest(postCooldownClock);

    // 超过 600s 冷却后徒弟再次发起和平解约，模拟师父同时持有待审解约与惩罚倒计时重登
    List<Packet> replies = new ArrayList<>();
    Packet negotiatePkt = buildBreakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId);
    L009MentorBreakRouter.handlePacket(dao, apprentice, negotiatePkt, replies::add);
    check(decodeBreakReplyResult(replies.get(0)) == 0, "601 秒后重发和平解约成功");

    long penaltyExpireAt = postCooldownEpoch + 3600L;
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT OR REPLACE INTO p12_mentor_penalty(character_id, penalty_expire_at, reason, updated_at) "
                    + "VALUES(?, ?, 'FORCE_BREAK', ?)")) {
      ps.setLong(1, 201L);
      ps.setLong(2, penaltyExpireAt);
      ps.setLong(3, postCooldownEpoch);
      ps.executeUpdate();
    }

    List<Packet> hydrated = new ArrayList<>();
    boolean sent = L009MentorLoginHydrator.onCharacterOnline(dao, mentor, hydrated::add);
    check(sent && hydrated.size() == 1, "重登存在待审解约与惩罚时下发 1 条 0xBCA0");
    Packet pkt = hydrated.get(0);
    check(
        pkt.opcode() == L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE,
        "水合包协议号为 0xBCA0");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(
            L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE, pkt.body());
    check("MENTOR".equals(decoded.get("Type")), "水合角色类型为 MENTOR");
    check(Boolean.TRUE.equals(decoded.get("OnLine")), "在线徒弟在水合快照中 OnLine=true");
    check(((Number) decoded.get("OidRequest")).longValue() == bindingId, "BreakRequest.OidRequest 等于绑定 ID");
    check(((Number) decoded.get("OidPlayer_35")).longValue() == 202L, "BreakRequest.OidPlayer 等于发起人 ID");
    long expectedExpireMicros =
        L009MentorSnapshotEncoder.toAppleMicros(
            postCooldownEpoch + P12FriendMentorService.BREAK_NEGOTIATE_WINDOW_SECONDS);
    check(
        ((Number) decoded.get("ExpireDate")).longValue() == expectedExpireMicros,
        "BreakRequest.ExpireDate 为准确的 Apple 微秒");
    check(
        ((Number) decoded.get("PenaltyExpireDateTime")).longValue()
            == L009MentorSnapshotEncoder.toAppleMicros(penaltyExpireAt),
        "0xBCA0 同时输出待审 BreakRequest 与 PenaltyExpireDateTime");

    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("DELETE FROM p12_mentor_penalty WHERE character_id=201");
    }
  }

  private static void verifyExpiredBreakRejectedZeroPush(
      Database db,
      P12WaveStateDao dao,
      Session mentor,
      long bindingId,
      List<CapturedPush> pushes,
      long requestEpoch)
      throws Exception {
    Clock expiredClock =
        Clock.fixed(
            Instant.ofEpochSecond(
                requestEpoch + P12FriendMentorService.BREAK_NEGOTIATE_WINDOW_SECONDS + 10L),
            ZoneOffset.UTC);
    Clock restoreClock = Clock.fixed(Instant.ofEpochSecond(requestEpoch), ZoneOffset.UTC);
    L009MentorBreakRouter.setClockForTest(expiredClock);
    try {
      pushes.clear();
      List<Packet> replies = new ArrayList<>();
      Packet agreePkt =
          buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingId, true);
      L009MentorBreakRouter.handlePacket(dao, mentor, agreePkt, replies::add);
      check(decodeBreakAgreeResult(replies.get(0)) == 1, "已过期的和平解约确认被拒绝");
      check(pushes.isEmpty(), "过期拒绝时零推送");
      check(
          "ACTIVE".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", bindingId)),
          "过期拒绝后数据库状态仍为 ACTIVE");
    } finally {
      L009MentorBreakRouter.setClockForTest(restoreClock);
    }
  }

  private static void verifyAgreeVia0x394FAndLegacy0xA7D6(
      Database db,
      P12WaveStateDao dao,
      Session mentor,
      Session apprentice,
      long bindingId,
      List<CapturedPush> pushes,
      long agreeEpoch)
      throws Exception {
    // 1. 师父通过 0x394F 同意和平解约 -> BROKEN、零惩罚、双方写 24h 重绑冷却、推送 0xBCA0 + 0xEBEA
    pushes.clear();
    List<Packet> agreeReplies = new ArrayList<>();
    Packet agree394F =
        buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingId, true);
    L009MentorBreakRouter.handlePacket(dao, mentor, agree394F, agreeReplies::add);
    check(decodeBreakAgreeResult(agreeReplies.get(0)) == 0, "0x394F 同意和平解约成功");
    check(
        "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", bindingId)),
        "0x394F 同意后 p12_mentor_binding 状态置为 BROKEN");
    check(
        scalarLong(db, "SELECT COUNT(*) FROM p12_mentor_penalty WHERE character_id IN (201, 202)")
            == 0L,
        "和平同意免违约惩罚，p12_mentor_penalty 零写入");
    long expectedCooldownUntil =
        agreeEpoch + L009MentorBreakEngine.DEFAULT_PEACEFUL_UNBIND_COOLDOWN_SECONDS;
    check(
        scalarLong(db, "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=201")
                == expectedCooldownUntil
            && scalarLong(db, "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=202")
                == expectedCooldownUntil,
        "和平同意为师徒双方写入 24 小时 p12_mentor_cooldown");
    try (Connection conn = db.open()) {
      check(
          L009MentorBreakGuardStore.isOnUnbindCooldown(conn, 201L, 202L, expectedCooldownUntil - 1L),
          "24 小时重绑冷却期内不可重绑");
    }
    check(
        hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE),
        "同意路径向双方推送 0xBCA0 与 0xEBEA");

    // 2. 兼容存量 0xA7D6 路径回归
    long binding2 = seedActiveBinding(db, 201L, 202L, 10);
    Packet neg2 = buildBreakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, binding2);
    L009MentorBreakRouter.handlePacket(dao, apprentice, neg2, pkt -> {});
    pushes.clear();
    List<Packet> legacyReplies = new ArrayList<>();
    Packet agreeA7D6 =
        buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_LEGACY, binding2, true);
    L009MentorBreakRouter.handlePacket(dao, mentor, agreeA7D6, legacyReplies::add);
    check(decodeBreakAgreeResult(legacyReplies.get(0)) == 0, "存量 0xA7D6 同意路径保持兼容");
    check(
        "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", binding2)),
        "存量 0xA7D6 同意后置为 BROKEN");
  }

  private static void verifyDailyDenyCapFiveAndNextDayReset(
      Database db,
      P12WaveStateDao dao,
      Session mentor,
      Session apprentice,
      List<CapturedPush> pushes)
      throws Exception {
    long bindingDaily = seedActiveBinding(db, 201L, 202L, 15);
    long dayStart = (BASE_EPOCH / 86_400L) * 86_400L + 1_000L;
    long now = dayStart;
    Packet negPkt = buildBreakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingDaily);
    Packet denyPkt =
        buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingDaily, false);
    for (int i = 0; i < L009MentorBreakEngine.DEFAULT_DENY_DAILY_LIMIT; i++) {
      L009MentorBreakRouter.setClockForTest(Clock.fixed(Instant.ofEpochSecond(now), ZoneOffset.UTC));
      List<Packet> reqReplies = new ArrayList<>();
      L009MentorBreakRouter.handlePacket(dao, apprentice, negPkt, reqReplies::add);
      check(decodeBreakReplyResult(reqReplies.get(0)) == 0, "单日第 " + (i + 1) + " 次发起和平解约成功");
      List<Packet> denyReplies = new ArrayList<>();
      L009MentorBreakRouter.handlePacket(dao, mentor, denyPkt, denyReplies::add);
      check(decodeBreakAgreeResult(denyReplies.get(0)) == 0, "单日第 " + (i + 1) + " 次拒绝成功");
      now += L009MentorBreakEngine.DEFAULT_PEACEFUL_DENY_COOLDOWN_SECONDS + 1L;
    }

    // 第 6 次即使已过 600s 仍被单日 5 次上限拦截
    L009MentorBreakRouter.setClockForTest(Clock.fixed(Instant.ofEpochSecond(now), ZoneOffset.UTC));
    pushes.clear();
    List<Packet> cappedReplies = new ArrayList<>();
    L009MentorBreakRouter.handlePacket(dao, apprentice, negPkt, cappedReplies::add);
    check(decodeBreakReplyResult(cappedReplies.get(0)) == 1, "单日拒绝达 5 次后第 6 次发起被封顶拦截");
    check(pushes.isEmpty(), "单日封顶拦截时零推送");

    // 跨 UTC 日自动重置上限
    L009MentorBreakRouter.setClockForTest(
        Clock.fixed(Instant.ofEpochSecond(dayStart + 86_400L + 10L), ZoneOffset.UTC));
    List<Packet> nextDayReplies = new ArrayList<>();
    L009MentorBreakRouter.handlePacket(dao, apprentice, negPkt, nextDayReplies::add);
    check(decodeBreakReplyResult(nextDayReplies.get(0)) == 0, "跨 UTC 日后单日 5 次上限重置");

    // 恢复基线时钟并清理测试绑定
    Clock baseClock = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH), ZoneOffset.UTC);
    L009MentorBreakRouter.setClockForTest(baseClock);
    L009MentorLoginHydrator.setClockForTest(baseClock);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("UPDATE p12_mentor_binding SET status='BROKEN' WHERE id=" + bindingDaily);
    }
  }

  private static void verifyPairMilestoneDedupe(Database db) throws Exception {
    try (Connection conn = db.open()) {
      check(
          L009ExtensionRegistrar.tryClaimPairMilestone(conn, 201L, 202L, "stage-9001-clear", BASE_EPOCH),
          "师徒对首次里程碑领取成功");
      check(
          !L009ExtensionRegistrar.tryClaimPairMilestone(
              conn, 201L, 202L, "stage-9001-clear", BASE_EPOCH + 100_000L),
          "解绑重绑后同师徒对重复里程碑被去重拦截");
      check(
          L009ExtensionRegistrar.tryClaimPairMilestone(
              conn, 201L, 202L, "stage-9002-clear", BASE_EPOCH + 100_000L),
          "不同 clearKey 的里程碑仍可正常领取");
    }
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
    sessions.remove(mentor);
    try {
      pushes.clear();
      List<Packet> forceReplies = new ArrayList<>();
      Packet forcePkt = buildBreakPacket(P12FriendMentorService.BREAK_REQUEST_FORCE, binding3);
      L009MentorBreakRouter.handlePacket(dao, apprentice, forcePkt, forceReplies::add);
      check(
          "BROKEN".equals(scalarText(db, "SELECT status FROM p12_mentor_binding WHERE id=?", binding3)),
          "单方强解置为 BROKEN");
      check(
          hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
              && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE),
          "在线发起方收到强解 0xBCA0 + 0xEBEA");
      check(
          !hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE),
          "离线对方安全丢弃不抛异常");
    } finally {
      sessions.add(mentor);
    }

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
    Packet neg4 = buildBreakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, binding4);
    L009MentorBreakRouter.handlePacket(dao, apprentice, neg4, pkt -> {});

    System.setProperty(L009MentorBreakRouter.PROP_BREAK_AGREE_REPLY_OPCODE, "0x3DD6");
    try {
      pushes.clear();
      List<Packet> replies = new ArrayList<>();
      Packet agree =
          buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, binding4, true);
      L009MentorBreakRouter.handlePacket(dao, mentor, agree, replies::add);
      Packet reply = replies.get(0);
      check(reply.opcode() == 0x3DD6, "系统属性切换回包号至 0x3DD6 生效");
      check(reply.body().length == 4, "0x3DD6 显式按 Result|i32 编码 4 字节而非 NewLeader|wstring");
      check(new PacketReader(reply.body()).u32() == 0L, "0x3DD6 回包 Result=0");
    } finally {
      System.clearProperty(L009MentorBreakRouter.PROP_BREAK_AGREE_REPLY_OPCODE);
    }
  }

  private static void verifySocialRuntimeBridgeFallback(
      Database db, P12WaveStateDao dao, Session mentor, Session apprentice) throws Exception {
    long binding5 = seedActiveBinding(db, 201L, 202L, 20);
    L009MentorPushBootstrap.uninstall();
    List<CapturedPush> bridgePushes = new ArrayList<>();
    P12SocialService.setSocialPacketPusher(
        new P12SocialService.SocialPacketPusher() {
          @Override
          public void pushToCharacter(int characterId, int opcode, byte[] payload) {
            bridgePushes.add(new CapturedPush(characterId, new Packet(opcode, payload)));
          }

          @Override
          public void pushToAccount(long accountId, int opcode, byte[] payload) {}
        });
    P12SocialService.setSocialPresenceLookup(
        new P12SocialService.SocialPresenceLookup() {
          @Override
          public Optional<P12SocialService.OnlineCharacterPresence> findOnlineCharacter(
              int characterId) {
            if (characterId == 201 || characterId == 202) {
              return Optional.of(
                  new P12SocialService.OnlineCharacterPresence(
                      characterId, "CH-01", "Channel 1", "Town", 1, false, 0));
            }
            return Optional.empty();
          }

          @Override
          public boolean isAccountOnline(long accountId) {
            return accountId == 1L || accountId == 2L;
          }
        });

    try {
      check(L009MentorPushBootstrap.isInstalled(), "SocialRuntimeBridge 通道就绪时 isInstalled()=true");
      check(L009MentorPushBootstrap.isCharacterOnline(202L), "回退查询 SocialPresenceLookup 在线状态");
      Packet neg5 = buildBreakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, binding5);
      L009MentorBreakRouter.handlePacket(dao, apprentice, neg5, pkt -> {});
      check(
          hasPush(bridgePushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
              && hasPush(bridgePushes, 202, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE),
          "未安装 L009 专属钩子时自动兼容 SocialRuntimeBridge 推送通道");

      bridgePushes.clear();
      Packet deny5 =
          buildBreakAgreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, binding5, false);
      L009MentorBreakRouter.handlePacket(dao, mentor, deny5, pkt -> {});
      check(
          hasPush(bridgePushes, 202, L009MentorSnapshotEncoder.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED)
              && hasPush(bridgePushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
              && hasPush(bridgePushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE),
          "SocialRuntimeBridge 兼容通道正确下发拒绝 0xDEE7 + 0xBCA0");
    } finally {
      P12SocialService.setSocialPacketPusher(null);
      P12SocialService.setSocialPresenceLookup(null);
    }
  }

  private static void verifyZeroHydrationWhenIdle(P12WaveStateDao dao, Session outsider) {
    List<Packet> hydrated = new ArrayList<>();
    boolean sent = L009MentorLoginHydrator.onCharacterOnline(dao, outsider, hydrated::add);
    check(!sent && hydrated.isEmpty(), "无有效师徒状态与惩罚的角色重登跳过 0xBCA0 下发");
  }

  private static Packet buildBreakPacket(int requestType, long targetId) {
    return new Packet(
        L009MentorBreakRouter.OP_C2S_BREAK_MENTOR,
        new PacketWriter().u32(requestType).u64(targetId).toByteArray());
  }

  private static Packet buildBreakAgreePacket(int opcode, long bindingId, boolean agree) {
    byte[] body = new PacketWriter().u64(bindingId).u8(agree ? 1 : 0).toByteArray();
    return new Packet(opcode, body);
  }

  private static int decodeBreakReplyResult(Packet reply) {
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR), reply.body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static int decodeBreakAgreeResult(Packet reply) {
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(
            L009MentorBreakRouter.OP_S2C_BREAK_AGREE_DEFAULT, reply.body());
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
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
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

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }
}
