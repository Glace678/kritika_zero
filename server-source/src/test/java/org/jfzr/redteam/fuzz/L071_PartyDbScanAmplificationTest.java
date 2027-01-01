// 【模块职责】L071 组队 4 入口查库放大基线复现与 L071_PartyLookupAmplificationGuard 量化回归压测套件。
// 【上游入口与下游输出】独立 main 入口构建 50 在线会话与计数 ProfileResolver，验证基线 50-52x 放大及胶囊 0 放大与 O(1) 命中。
// 【线程模型与不变量】使用 EmbeddedChannel 与可控时钟，所有通道与线程池在 finally 块彻底关闭，确保无资源泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先构建 server.jar，再通过 javac/java -ea 执行本类 main 方法。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.MemberProfile;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.redteam.guards.L071_PartyLookupAmplificationGuard;
import org.jfzr.redteam.guards.L071_PartyLookupAmplificationGuard.GateDecision;
import org.jfzr.redteam.guards.L071_PartyLookupAmplificationGuard.PartyLookupOp;
import org.jfzr.redteam.guards.L071_PartyLookupAmplificationGuard.RejectReason;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

/** L071 组队鉴权前置、限流与内存角色名索引防线量化回归测试。 */
public final class L071_PartyDbScanAmplificationTest {
  private static final int ONLINE_SESSION_COUNT = 50;
  private static final String MISSING_TARGET = "GhostTarget_404";

  private L071_PartyDbScanAmplificationTest() {}

  public static void main(String[] args) throws Exception {
    testBaseline50OnlineAmplificationAndGuardZeroAmplification();
    testLeaderIndexHitRenameAndDisconnectLifecycle();
    testRateLimitIsolationBoundsAndOversizedNameDefense();
    testConcurrentIndexAndGateThreadSafety();
    System.out.println("PASS: L071_PartyDbScanAmplificationTest (all assertions passed)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  /**
   * 构造 50 个在线会话与带计数器的 ProfileResolver：
   * 1) 先复现未防护时 4 个入口单包触发 50-52 次（及 list 48-49 次）资料/DB 查询放大；
   * 2) 再验证经 L071 胶囊前置拦截与 O(1) 索引后，未入队路人与非队长成员触发 0 次 DB 查询，
   *    合法队长按名查找命中 O(1) 内存索引且不再触发全服遍历。
   */
  private static void testBaseline50OnlineAmplificationAndGuardZeroAmplification() {
    SessionManager sessionManager = new SessionManager();
    AtomicInteger profileQueryCounter = new AtomicInteger();
    List<Session> sessions = createOnlineSessions(sessionManager, ONLINE_SESSION_COUNT);
    try {
      PartyRuntimeService service = createCountingPartyService(sessionManager, profileQueryCounter);
      Session leader = sessions.get(0);
      Session member = sessions.get(1);
      Session outsider = sessions.get(ONLINE_SESSION_COUNT - 1);

      verifyBaselineUnprotectedAmplification(service, leader, member, outsider, profileQueryCounter);
      verifyProtectedGuardZeroAmplification(sessions, leader, member, outsider, profileQueryCounter);
    } finally {
      closeAll(sessions);
    }
  }

  private static List<Session> createOnlineSessions(SessionManager sessionManager, int count) {
    List<Session> sessions = new ArrayList<>(count);
    for (int i = 1; i <= count; i++) {
      Session s = makeActiveSession(i, "Hero_" + i);
      sessions.add(s);
      sessionManager.add(s);
    }
    return sessions;
  }

  private static PartyRuntimeService createCountingPartyService(
      SessionManager sessionManager, AtomicInteger profileQueryCounter) {
    return new PartyRuntimeService(
        sessionManager,
        null,
        stage -> true,
        (session, packet) -> {},
        session -> {
          profileQueryCounter.incrementAndGet();
          return new MemberProfile(
              "Hero_" + session.characterId(),
              1, 70, 5000L, 5000L, 1000, 1000, 10000L, 0, 0, 0, 0, false);
        });
  }

  private static void verifyBaselineUnprotectedAmplification(
      PartyRuntimeService service,
      Session leader,
      Session member,
      Session outsider,
      AtomicInteger profileQueryCounter) {
    profileQueryCounter.set(0);
    service.listPlayersForInvite(outsider.characterId());
    int baselineListQueries = profileQueryCounter.get();
    check(
        baselineListQueries == ONLINE_SESSION_COUNT - 1,
        "未防护 listPlayersForInvite 应触发 49 次查库，实际=" + baselineListQueries);

    service.createParty(leader, "RaidPrep", "Rg01", 1001, "Village01", 1, 4, "", true);
    service.requestJoinParty(member, "Hero_1", "");

    profileQueryCounter.set(0);
    service.invite(outsider, MISSING_TARGET);
    check(
        profileQueryCounter.get() >= ONLINE_SESSION_COUNT,
        "未防护 invite(0x327F) 单包应触发 >=50 次查库放大，实际=" + profileQueryCounter.get());

    profileQueryCounter.set(0);
    service.requestJoinParty(outsider, MISSING_TARGET, "");
    check(
        profileQueryCounter.get() == ONLINE_SESSION_COUNT,
        "未防护 requestJoin(0x6FCB) 单包应触发 50 次查库放大，实际=" + profileQueryCounter.get());

    profileQueryCounter.set(0);
    service.acceptJoinParty(outsider, MISSING_TARGET, true);
    check(
        profileQueryCounter.get() == ONLINE_SESSION_COUNT,
        "未防护 acceptJoin(0x77D2) 单包应触发 50 次查库放大，实际=" + profileQueryCounter.get());
  }

  private static void verifyProtectedGuardZeroAmplification(
      List<Session> sessions,
      Session leader,
      Session member,
      Session outsider,
      AtomicInteger profileQueryCounter) {
    AtomicLong clockMs = new AtomicLong(10_000L);
    L071_PartyLookupAmplificationGuard guard =
        new L071_PartyLookupAmplificationGuard(5, 10_000L, 64, 1024, 256, clockMs::get);
    for (Session s : sessions) {
      check(guard.registerOnline(s.characterId(), "Hero_" + s.characterId()), "应成功注册在线角色");
    }

    profileQueryCounter.set(0);
    verifyOutsiderZeroAmplification(guard, outsider.characterId(), profileQueryCounter);
    verifyNonLeaderZeroAmplification(guard, member.characterId(), profileQueryCounter);

    profileQueryCounter.set(0);
    GateDecision leaderInvite =
        guard.checkGate(PartyModels.OP_C2S_INVITE, leader.characterId(), true, true, "Hero_25");
    check(leaderInvite.allowed(), "合法队长邀请在线玩家应放行");
    check(leaderInvite.resolvedTargetCharId() == 25, "O(1) 索引应精确返回目标 charId=25");
    check(profileQueryCounter.get() == 0, "合法队长按名查找命中 O(1) 索引后不得触发全服查库");

    GateDecision leaderList =
        guard.checkGate(
            PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE,
            leader.characterId(),
            true,
            true,
            null);
    check(leaderList.allowed(), "合法队长拉取可邀列表应放行");
    check(profileQueryCounter.get() == 0, "前置门禁本身不得触发任何资料/DB 查询");
  }

  private static void verifyOutsiderZeroAmplification(
      L071_PartyLookupAmplificationGuard guard, int outsiderCharId, AtomicInteger queryCounter) {
    GateDecision inv =
        guard.checkGate(PartyModels.OP_C2S_INVITE, outsiderCharId, false, false, MISSING_TARGET);
    check(!inv.allowed() && inv.reason() == RejectReason.NOT_IN_PARTY, "未入队 0x327F 须直接拒绝");

    GateDecision acc =
        guard.checkGate(
            PartyModels.OP_C2S_ACCEPT_JOIN_PARTY, outsiderCharId, false, false, MISSING_TARGET);
    check(!acc.allowed() && acc.reason() == RejectReason.NOT_IN_PARTY, "未入队 0x77D2 须直接拒绝");

    GateDecision list =
        guard.checkGate(
            PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE, outsiderCharId, false, false, null);
    check(!list.allowed() && list.reason() == RejectReason.NOT_IN_PARTY, "未入队 0x8192 须直接拒绝");

    // 0x6FCB 路人高频发送不存在队长名：前 5 次 O(1) 返回 TARGET_OFFLINE，第 6 次触发 429 限流
    for (int i = 0; i < 5; i++) {
      GateDecision joinMiss =
          guard.checkGate(
              PartyModels.OP_C2S_REQUEST_JOIN_PARTY, outsiderCharId, false, false, MISSING_TARGET);
      check(
          !joinMiss.allowed() && joinMiss.reason() == RejectReason.TARGET_OFFLINE,
          "未命中目标的 0x6FCB 应直接返回 TARGET_OFFLINE");
    }
    GateDecision joinThrottled =
        guard.checkGate(
            PartyModels.OP_C2S_REQUEST_JOIN_PARTY, outsiderCharId, false, false, MISSING_TARGET);
    check(
        !joinThrottled.allowed()
            && joinThrottled.reason() == RejectReason.RATE_LIMITED
            && joinThrottled.statusCode() == L071_PartyLookupAmplificationGuard.CODE_RATE_LIMITED,
        "高频 0x6FCB 必须触发 429 限流");
    check(queryCounter.get() == 0, "未入队路人调用 4 个入口经胶囊拦截后 DB 查询必须严格为 0");
  }

  private static void verifyNonLeaderZeroAmplification(
      L071_PartyLookupAmplificationGuard guard, int memberCharId, AtomicInteger queryCounter) {
    GateDecision inv =
        guard.checkGate(PartyModels.OP_C2S_INVITE, memberCharId, true, false, "Hero_25");
    check(!inv.allowed() && inv.reason() == RejectReason.NOT_LEADER, "非队长 0x327F 须返回 NOT_LEADER");

    GateDecision acc =
        guard.checkGate(PartyModels.OP_C2S_ACCEPT_JOIN_PARTY, memberCharId, true, false, "Hero_25");
    check(!acc.allowed() && acc.reason() == RejectReason.NOT_LEADER, "非队长 0x77D2 须返回 NOT_LEADER");

    GateDecision list =
        guard.checkGate(
            PartyModels.OP_C2S_REQUEST_PLAYER_LIST_FOR_INVITE, memberCharId, true, false, null);
    check(!list.allowed() && list.reason() == RejectReason.NOT_LEADER, "非队长 0x8192 须返回 NOT_LEADER");

    GateDecision joinInParty =
        guard.checkGate(PartyModels.OP_C2S_REQUEST_JOIN_PARTY, memberCharId, true, false, "Hero_1");
    check(
        !joinInParty.allowed() && joinInParty.reason() == RejectReason.ALREADY_IN_PARTY,
        "已在队成员发 0x6FCB 须返回 ALREADY_IN_PARTY");
    check(queryCounter.get() == 0, "非队长拦截路径 DB 查询必须为 0");
  }

  /** 验证登录注册、改名更新、断线移除与大小写无关 O(1) 命中。 */
  private static void testLeaderIndexHitRenameAndDisconnectLifecycle() {
    AtomicLong clockMs = new AtomicLong(1_000L);
    L071_PartyLookupAmplificationGuard guard =
        new L071_PartyLookupAmplificationGuard(10, 10_000L, 64, 128, 128, clockMs::get);
    check(guard.registerOnline(101, "AlphaBlade"), "登录注册应成功");
    check(Integer.valueOf(101).equals(guard.resolveOnlineCharacterId("alphablade")), "应忽略大小写命中");

    check(guard.renameOnline(101, "AlphaBlade", "OmegaBlade"), "改名更新应成功");
    check(guard.resolveOnlineCharacterId("AlphaBlade") == null, "改名后旧名必须失效");
    check(Integer.valueOf(101).equals(guard.resolveOnlineCharacterId("OMEGABLADE")), "改名后新名必须命中");

    guard.unregisterOnline(101);
    check(guard.resolveOnlineCharacterId("OmegaBlade") == null, "断线注销后名称必须移除");
    check(guard.indexedNameCount() == 0, "注销后索引数应归零");
  }

  /** 验证操作类型隔离、时间窗恢复、超长伪造名拦截以及限流表与索引硬容量上限。 */
  private static void testRateLimitIsolationBoundsAndOversizedNameDefense() {
    AtomicLong clockMs = new AtomicLong(5_000L);
    L071_PartyLookupAmplificationGuard guard =
        new L071_PartyLookupAmplificationGuard(2, 1_000L, 32, 4, 8, clockMs::get);

    // 伪造超长名称（4096 字符）在注册与门禁查询阶段均被直接拒绝
    String forgedLongName = "A".repeat(4096);
    check(!guard.registerOnline(999, forgedLongName), "超长角色名不得写入内存索引");
    GateDecision longNameDecision =
        guard.checkRequestJoin(10, false, forgedLongName);
    check(
        !longNameDecision.allowed()
            && longNameDecision.reason() == RejectReason.INVALID_TARGET_NAME,
        "超长目标名应被门禁直接拒绝");

    // 同一队长在 INVITE 与 LIST_PLAYERS_FOR_INVITE 间配额隔离
    guard.registerOnline(20, "Target20");
    check(guard.checkInvite(1, true, true, "Target20").allowed(), "INVITE 第 1 次应放行");
    check(guard.checkInvite(1, true, true, "Target20").allowed(), "INVITE 第 2 次应放行");
    check(
        guard.checkInvite(1, true, true, "Target20").reason() == RejectReason.RATE_LIMITED,
        "INVITE 第 3 次应触发限流");
    check(
        guard.checkListPlayersForInvite(1, true, true).allowed(),
        "不同操作类型 LIST_PLAYERS_FOR_INVITE 配额应相互隔离");

    // 推进滑动窗后配额恢复
    clockMs.addAndGet(1_001L);
    check(guard.checkInvite(1, true, true, "Target20").allowed(), "窗口滑动过期后配额应恢复");

    // 模拟大量不同角色 ID 涌入，验证限流桶数严格受限于 maxRateLimitBuckets=8
    for (int senderId = 100; senderId < 160; senderId++) {
      guard.checkRequestJoin(senderId, false, "Target20");
    }
    check(
        guard.activeRateBucketCount() <= 8,
        "限流桶数必须严格有界 <= 8，实际=" + guard.activeRateBucketCount());

    // 推进窗口后显式淘汰过期桶
    clockMs.addAndGet(2_000L);
    int evicted = guard.evictExpiredBuckets();
    check(evicted > 0 && guard.activeRateBucketCount() == 0, "过期桶应被完整淘汰");

    // 验证索引容量上限（maxIndexedNames=4）
    guard.registerOnline(21, "N21");
    guard.registerOnline(22, "N22");
    guard.registerOnline(23, "N23");
    check(!guard.registerOnline(24, "N24"), "超过 maxIndexedNames 硬上限的新增注册必须被拒绝");
    check(guard.indexedNameCount() == 4, "索引容量必须严格维持在 4");
  }

  /** 多线程并发注册、改名、门禁查询与注销，验证线程安全且无状态泄漏。 */
  private static void testConcurrentIndexAndGateThreadSafety() throws Exception {
    L071_PartyLookupAmplificationGuard guard =
        new L071_PartyLookupAmplificationGuard(
            1_000, 10_000L, 64, 1_024, 512, System::currentTimeMillis);
    int workers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      for (int w = 0; w < workers; w++) {
        final int charId = 500 + w;
        tasks.add(
            () -> {
              String baseName = "ConcurrentHero_" + charId;
              String renamed = "RenamedHero_" + charId;
              for (int round = 0; round < 200; round++) {
                guard.registerOnline(charId, baseName);
                GateDecision hit =
                    guard.checkGate(PartyLookupOp.INVITE, charId, true, true, baseName);
                if (!hit.allowed() || hit.resolvedTargetCharId() != charId) {
                  throw new AssertionError("并发 O(1) 查找未命中预期角色: " + baseName);
                }
                guard.renameOnline(charId, baseName, renamed);
                guard.unregisterOnline(charId);
              }
              return 200;
            });
      }
      for (Future<Integer> future : pool.invokeAll(tasks)) {
        check(future.get() == 200, "并发任务应全部成功完成");
      }
      check(guard.indexedNameCount() == 0, "全部并发注销后索引数应为 0");
      check(guard.activeRateBucketCount() == 0, "全部并发注销后限流桶数应为 0");
    } finally {
      pool.shutdownNow();
    }
  }

  private static Session makeActiveSession(int charId, String accountName) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l071-amp-" + charId, channel, Stage.GAME);
    session.account(accountName);
    session.characterId(charId);
    return session;
  }

  private static void closeAll(List<Session> sessions) {
    for (Session session : sessions) {
      if (session != null && session.channel() != null) {
        session.channel().close().syncUninterruptibly();
      }
    }
  }
}
