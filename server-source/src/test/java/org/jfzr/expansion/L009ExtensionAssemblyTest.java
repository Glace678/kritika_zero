/* 【模块职责】组合集成验证 L009 统一装配门面、GameHandler.buildRoutes 零重复注册冲突、师徒单一状态机三推送闭环与主开关全局退避。
 * 【上游入口与下游输出】直接反射模拟 GameHandler.buildRoutes 注册链，并驱动 L009ExtensionRegistrar 与全部 L009 子模块回归。
 * 【线程模型与不变量】独立临时 SQLite 库单线程执行，finally 重置全部系统属性、推送钩子、测试时钟并清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L009ExtensionRegistrar 或任意 L009 开关/师徒守卫逻辑后运行本类 main。
 */

package org.jfzr.expansion;

import java.lang.reflect.Method;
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
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l009.L009BlacklistSilentGate;
import org.jfzr.expansion.l009.L009BlockListPartialPusher;
import org.jfzr.expansion.l009.L009ExtensionRegistrar;
import org.jfzr.expansion.l009.L009FriendQueryHandler;
import org.jfzr.expansion.l009.L009FriendQuotaAndFrameGuard;
import org.jfzr.expansion.l009.L009MentorBreakGuardStore;
import org.jfzr.expansion.l009.L009MentorBreakRouter;
import org.jfzr.expansion.l009.L009MentorLoginHydrator;
import org.jfzr.expansion.l009.L009MentorPeacefulBreakGuard;
import org.jfzr.expansion.l009.L009MentorPushBootstrap;
import org.jfzr.expansion.l009.L009MentorSnapshotEncoder;
import org.jfzr.expansion.l009.L009PrivacyPresenceFilter;
import org.jfzr.expansion.l009.L009SocialPushBootstrap;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.gateway.UnifiedOpcodeDispatcher;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Preparation;
import org.jfzr.gateway.UnifiedOpcodeDispatcher.Target;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L009ExtensionAssemblyTest {
  private static int assertions;

  private record CapturedPush(int characterId, Packet packet) {}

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

  private L009ExtensionAssemblyTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l009-assembly-test-");
    Path dbPath = tempDir.resolve("l009-assembly.db");
    MutableClock clock = new MutableClock(1_760_000_000L);
    clearAllSwitches();
    L009ExtensionRegistrar.resetForTest();
    L009MentorPeacefulBreakGuard.setClock(clock);
    L009MentorLoginHydrator.setClockForTest(clock);

    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      seedDatabase(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);

      verifyGameHandlerBuildRoutesZeroConflict();
      verifyUnifiedMentorBreakStateMachineAndPushes(db, dao, clock);
      verifyMasterSwitchGlobalBackoffAndSubSwitches(db, dao);

      System.out.println("L009ExtensionAssemblyTest PASSED (" + assertions + " assertions)");
    } finally {
      clearAllSwitches();
      L009ExtensionRegistrar.resetForTest();
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath + "-wal"));
      Files.deleteIfExists(Path.of(dbPath + "-shm"));
      Files.deleteIfExists(tempDir);
    }
  }

  private static void verifyGameHandlerBuildRoutesZeroConflict() throws Exception {
    var index = new UnifiedOpcodeDispatcher.Builder<GameHandler>(P12WaveRouter::isRedlineOpcode);
    invokePackagePrivateBinder("org.jfzr.handler.FeatureCommandRouter", "bindFeatures", index);
    invokePackagePrivateBinder("org.jfzr.handler.SessionGatewayRouter", "bindSessions", index);
    invokePackagePrivateBinder("org.jfzr.handler.FeatureCommandRouter", "bindProgression", index);
    invokePackagePrivateBinder("org.jfzr.handler.StageLifecycleRouter", "register", index);
    invokePackagePrivateBinder("org.jfzr.handler.CombatActionRouter", "register", index);
    invokePackagePrivateBinder("org.jfzr.handler.TownServiceRouter", "bindInventory", index);
    invokePackagePrivateBinder("org.jfzr.handler.GameHandler", "bindPhaseCEAndCombatRoutes", index);

    // 紧接存量全量路由之后挂载 L009ExtensionRegistrar.registerRoutes(index)，必须零 IllegalStateException 冲突
    L009ExtensionRegistrar.registerRoutes(index);

    var dispatcher =
        index.freeze(
            P12BinaryWireCodec::supportsC2s,
            new Target<>("binary", Preparation.SESSION, (h, s, p) -> {}),
            new Target<>("unregistered", Preparation.UNREGISTERED, (h, s, p) -> {}));

    check(
        "expansion.l009.mentorBreak".equals(dispatcher.resolve(0x394F, false, false).name()),
        "模拟 GameHandler.buildRoutes 后 0x394F 命中 expansion.l009.mentorBreak");
    check(
        "binary".equals(dispatcher.resolve(0x1A76, false, false).name()),
        "0x1A76 保持 binary 委托路由不触发重复注册冲突");
    check(
        "binary".equals(dispatcher.resolve(0xA7D6, false, false).name()),
        "0xA7D6 保持 binary 委托路由不触发重复注册冲突");
  }

  private static void verifyUnifiedMentorBreakStateMachineAndPushes(
      Database db, P12WaveStateDao dao, MutableClock clock) throws Exception {
    SessionManager sessions = new SessionManager();
    Session mentor = createSession(sessions, "s-m1", 101L, "acc_m1", 201);
    Session pupil = createSession(sessions, "s-p1", 102L, "acc_p1", 202);
    List<CapturedPush> pushes = new ArrayList<>();
    L009MentorPushBootstrap.install(
        sessions, (target, pkt) -> pushes.add(new CapturedPush(target.characterId(), pkt)));

    long bindingId = seedActiveBinding(db, 201L, 202L, 30, clock.epochSec);

    // 1. 经 P12FriendMentorService 委托入口 (delegateMentorBreak / 0x1A76) 发起和平解约 -> 推送 0xBCA0 + 0xEBEA
    pushes.clear();
    Map<String, Object> reqOverrides = new HashMap<>();
    check(
        L009ExtensionRegistrar.delegateMentorBreak(
            dao,
            pupil.characterId(),
            pupil,
            breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
            reqOverrides),
        "delegateMentorBreak 受理 0x1A76 和平解约");
    check(
        hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE),
        "delegateMentorBreak 发起和平解约后向双方推送 0xBCA0 + 0xEBEA");

    // 2. 经 0x394F 独立路由拒绝和平解约 -> 同时写入 600s 拒绝冷却并推送 0xDEE7 + 双方 0xBCA0
    pushes.clear();
    List<Packet> denyReplies = new ArrayList<>();
    check(
        L009MentorBreakRouter.handlePacket(
            dao,
            mentor,
            agreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingId, false),
            denyReplies::add),
        "0x394F 拒绝和平解约受理");
    check(denyReplies.size() == 1 && decodeAgreeResult(denyReplies.get(0)) == 0, "0x394F 拒绝返回 Result=0");
    check(
        scalarLong(
                db,
                "SELECT deny_count FROM l009_mentor_break_deny_cooldown WHERE binding_id=? AND requester_id=?",
                bindingId,
                202L)
            == 1L,
        "0x394F 拒绝同步写入 l009_mentor_break_deny_cooldown");
    check(
        hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_OPPONENT_MENTORING_BREAK_DENIED)
            && hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE),
        "0x394F 拒绝同时触发 0xDEE7 与双方 0xBCA0 推送");

    // 3. 同一状态机验证：经 delegateMentorBreak 或 router 立即重发 0x1A76 均被 600s 拒绝冷却拦截
    expectRejectCode(
        () ->
            L009ExtensionRegistrar.delegateMentorBreak(
                dao,
                pupil.characterId(),
                pupil,
                breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
                new HashMap<>()),
        "break_request_deny_cooldown",
        "0x394F 拒绝后 delegateMentorBreak 立即重发必须被冷却拦截");
    List<Packet> routerBlocked = new ArrayList<>();
    L009MentorBreakRouter.handlePacket(
        dao,
        pupil,
        breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
        routerBlocked::add);
    Map<String, Object> blockedBody =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR),
            routerBlocked.get(0).body());
    check(((Number) blockedBody.get("Result")).intValue() == 1, "0x394F 拒绝后 router 立即重发被冷却拦截");

    // 4. 推进超过 600s 后重新发起并通过 0x394F 同意和平解约 -> 写入双方 24h 重绑冷却、零违约惩罚，推送 0xBCA0 + 0xEBEA
    clock.epochSec += L009MentorPeacefulBreakGuard.DEFAULT_PEACEFUL_DENY_COOLDOWN_SECONDS + 1L;
    check(
        L009ExtensionRegistrar.delegateMentorBreak(
            dao,
            pupil.characterId(),
            pupil,
            breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, bindingId),
            new HashMap<>()),
        "越过 600s 冷却后重新发起和平解约成功");

    pushes.clear();
    List<Packet> agreeReplies = new ArrayList<>();
    long agreeTime = clock.epochSec;
    L009MentorBreakRouter.handlePacket(
        dao,
        mentor,
        agreePacket(L009MentorBreakRouter.OP_C2S_BREAK_MENTOR_AGREE_IG5, bindingId, true),
        agreeReplies::add);
    check(agreeReplies.size() == 1 && decodeAgreeResult(agreeReplies.get(0)) == 0, "0x394F 同意返回 Result=0");
    check(
        scalarLong(db, "SELECT COUNT(*) FROM p12_mentor_penalty WHERE character_id IN (201, 202)") == 0L,
        "0x394F 和平解约不写违约惩罚");
    long expectedUntil =
        agreeTime + L009MentorPeacefulBreakGuard.DEFAULT_PEACEFUL_UNBIND_COOLDOWN_SECONDS;
    check(
        scalarLong(db, "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=201")
                == expectedUntil
            && scalarLong(db, "SELECT cooldown_until FROM p12_mentor_cooldown WHERE character_id=202")
                == expectedUntil,
        "0x394F 同意和平解约同步为双方写入 24h 重绑冷却");
    check(
        hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_TOTAL_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 201, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE)
            && hasPush(pushes, 202, L009MentorSnapshotEncoder.OP_S2C_MENTORING_INFO_CHANGE),
        "0x394F 同意和平解约后向双方推送 0xBCA0 + 0xEBEA");

    // 5. 验证 L009ExtensionRegistrar 师徒对级里程碑去重门面
    try (Connection conn = db.open()) {
      check(
          L009ExtensionRegistrar.tryClaimMentorPairMilestone(conn, 201L, 202L, "stage-99", agreeTime),
          "首次师徒对级里程碑领取成功");
      check(
          !L009ExtensionRegistrar.tryClaimMentorPairMilestone(conn, 201L, 202L, "stage-99", agreeTime),
          "重复师徒对级里程碑被去重拦截");
    }
  }

  private static void verifyMasterSwitchGlobalBackoffAndSubSwitches(
      Database db, P12WaveStateDao dao) throws Exception {
    SessionManager sessions = new SessionManager();
    Session mentor = createSession(sessions, "s-m2", 101L, "acc_m1", 201);
    List<Packet> deliveredSocial = new ArrayList<>();
    L009SocialPushBootstrap.install(
        sessions,
        (target, pkt) -> deliveredSocial.add(pkt),
        s -> new P12SocialService.OnlineCharacterPresence(s.characterId(), "CH-01", "CH-01", "", 0, false, 0));

    // 先写入 1 条拉黑关系用于验证静默闸门、隐私过滤与 0x3BF5 分片在主开关关闭时同步退避
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT OR REPLACE INTO p12_friend_relation(character_id,target_name,relation_type,memo,updated_at) "
              + "VALUES(201,'PupilOne','BLOCKED','test',1760000000000)");
    }

    // 1. 显式开启全部子开关，但关闭主开关 -Djfzr.l009.enabled=false -> 全部 L009 子模块同步退避
    System.setProperty(L009ExtensionRegistrar.PROP_ENABLED, "false");
    System.setProperty(L009BlacklistSilentGate.ENABLED_PROPERTY, "true");
    System.setProperty(L009FriendQuotaAndFrameGuard.FEATURE_SWITCH_PROP, "true");
    System.setProperty(L009PrivacyPresenceFilter.PROP_ENABLED, "true");
    try (Connection conn = db.open()) {
      check(!L009ExtensionRegistrar.isEnabled(), "主开关关闭时 L009ExtensionRegistrar.isEnabled()=false");
      check(!L009MentorBreakRouter.isEnabled(), "主开关关闭时 L009MentorBreakRouter 退避");
      check(!L009MentorPeacefulBreakGuard.isEnabled(), "主开关关闭时 L009MentorPeacefulBreakGuard 退避");
      check(!L009FriendQueryHandler.isEnabled(), "主开关关闭时 L009FriendQueryHandler 退避");
      check(!L009SocialPushBootstrap.isEnabled(), "主开关关闭时 L009SocialPushBootstrap 退避");
      check(!L009FriendQuotaAndFrameGuard.isEnabled(), "主开关关闭优先于 friendGuard.enabled=true");
      check(!L009ExtensionRegistrar.isFriendGuardEnabled(), "门面 isFriendGuardEnabled() 同步退避");
      check(!L009PrivacyPresenceFilter.isEnabled(), "主开关关闭优先于 privacyFilter.enabled=true");
      check(
          L009PrivacyPresenceFilter.isTownAoiVisible(conn, 101L, 102L),
          "主开关关闭时隐私过滤绕过拉黑限制");
      check(
          !L009ExtensionRegistrar.silentGate().isEnabled()
              && !L009BlacklistSilentGate.DEFAULT.isEnabled(),
          "主开关关闭优先于 silentGate.enabled=true");
      check(
          L009ExtensionRegistrar.silentGate().evaluateTradeRequest(conn, 201L, "PupilOne").isAllowed(),
          "主开关关闭时静默闸门放行");
      check(
          !L009ExtensionRegistrar.delegateMentorBreak(
              dao,
              mentor.characterId(),
              mentor,
              breakPacket(P12FriendMentorService.BREAK_REQUEST_NEGOTIATE, 1L),
              new HashMap<>()),
          "主开关关闭时师徒解约委托退避");
      check(
          L009ExtensionRegistrar.tryClaimMentorPairMilestone(conn, 201L, 202L, "stage-99", 1L),
          "主开关关闭时师徒里程碑门面退避放行");
      check(
          !L009MentorLoginHydrator.onCharacterOnline(dao, mentor, pkt -> {}),
          "主开关关闭时师徒上线水合退避");
      check(
          L009BlockListPartialPusher.pushAllForCharacter(dao, mentor) == 0,
          "主开关关闭时 0x3BF5 黑名单分片推送退避");
    } finally {
      clearAllSwitches();
    }

    // 2. 验证 L009PrivacyPresenceFilter 独立系统属性开关 -Djfzr.l009.privacyFilter.enabled=false
    System.setProperty(L009PrivacyPresenceFilter.PROP_ENABLED, "false");
    try (Connection conn = db.open()) {
      check(L009ExtensionRegistrar.isEnabled(), "主开关保持开启");
      check(!L009PrivacyPresenceFilter.isEnabled(), "privacyFilter 系统属性可独立关闭");
      check(
          L009PrivacyPresenceFilter.isOtherPlayerDetailAllowed(conn, 101L, 102L),
          "独立关闭 privacyFilter 后详情可见性过滤退避");
      check(L009FriendQuotaAndFrameGuard.isEnabled(), "独立关闭 privacyFilter 不影响 friendGuard");
    } finally {
      clearAllSwitches();
    }
  }

  private static void invokePackagePrivateBinder(
      String className, String methodName, UnifiedOpcodeDispatcher.Builder<GameHandler> index)
      throws Exception {
    Class<?> clazz = Class.forName(className);
    Method method = clazz.getDeclaredMethod(methodName, UnifiedOpcodeDispatcher.Builder.class);
    method.setAccessible(true);
    method.invoke(null, index);
  }

  private static Packet breakPacket(int requestType, long targetId) {
    return new Packet(
        P12FriendMentorService.OP_BREAK_MENTOR,
        new PacketWriter().u32(requestType).u64(targetId).toByteArray());
  }

  private static Packet agreePacket(int opcode, long bindingId, boolean agree) {
    return new Packet(opcode, new PacketWriter().u64(bindingId).u8(agree ? 1 : 0).toByteArray());
  }

  private static int decodeAgreeResult(Packet reply) {
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeS2c(L009MentorBreakRouter.OP_S2C_BREAK_AGREE_DEFAULT, reply.body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static boolean hasPush(List<CapturedPush> pushes, int characterId, int opcode) {
    for (CapturedPush push : pushes) {
      if (push.characterId() == characterId && push.packet().opcode() == opcode) {
        return true;
      }
    }
    return false;
  }

  private static Session createSession(
      SessionManager manager, String id, long accountId, String login, int characterId) {
    Session session = new Session(id, null, Stage.GAME);
    session.accountId(accountId);
    session.account(login);
    session.characterId(characterId);
    manager.add(session);
    return session;
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      P12FriendMentorService.ensureMentorSchema(conn);
      L009MentorBreakGuardStore.ensureSchema(conn);
      st.execute(
          "CREATE TABLE IF NOT EXISTS p12_friend_relation ("
              + "character_id INTEGER NOT NULL, target_name TEXT NOT NULL, "
              + "relation_type TEXT NOT NULL, memo TEXT NOT NULL DEFAULT '', "
              + "updated_at INTEGER NOT NULL, PRIMARY KEY (character_id, target_name))");
      st.execute(
          "INSERT OR REPLACE INTO account(id,login,password_hash,banned) VALUES "
              + "(101,'acc_m1','',0),(102,'acc_p1','',0)");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold,delete_at) "
              + "VALUES (201,101,0,'MentorOne',1,70,10000,NULL),(202,102,0,'PupilOne',2,30,5000,NULL)");
    }
  }

  private static long seedActiveBinding(
      Database db, long mentorId, long apprenticeId, int milestonePoints, long now) throws Exception {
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
      ps.setLong(4, now);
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

  private static void clearAllSwitches() {
    System.clearProperty(L009ExtensionRegistrar.PROP_ENABLED);
    System.clearProperty(L009BlacklistSilentGate.ENABLED_PROPERTY);
    System.clearProperty(L009BlacklistSilentGate.AUDIT_PROPERTY);
    System.clearProperty(L009FriendQuotaAndFrameGuard.FEATURE_SWITCH_PROP);
    System.clearProperty(L009PrivacyPresenceFilter.PROP_ENABLED);
    System.clearProperty(L009MentorBreakRouter.PROP_BREAK_AGREE_REPLY_OPCODE);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L009ExtensionAssemblyTest FAILED: " + message);
    }
    assertions++;
  }
}
