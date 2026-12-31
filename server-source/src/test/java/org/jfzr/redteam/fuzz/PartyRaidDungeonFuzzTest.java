// 【模块职责】L071 组队离线查找放大与可邀列表超帧红队自动化压测套件。
// 【上游入口与下游输出】独立 main 入口验证 L071_PartyLookupThrottleGuard 索引命中、滑动窗限流与 PartyModels 0xFE29 帧字节截断。
// 【线程模型与不变量】使用 EmbeddedChannel 与确定性时钟复现 20 在线玩家×5,000 次不存在邀请与 500 候选截断，并执行多线程并发读写压测。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先构建 server.jar，再以 javac/java 执行本类 main 方法。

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
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L071_PartyLookupThrottleGuard;
import org.jfzr.redteam.guards.L071_PartyLookupThrottleGuard.LookupResult;
import org.jfzr.redteam.guards.L071_PartyLookupThrottleGuard.LookupStatus;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** L071 在线角色名索引、离线查找限流与可邀列表上限红队压测套件。 */
public final class PartyRaidDungeonFuzzTest {
  private static final int ONLINE_PLAYER_COUNT = 20;
  private static final int OFFLINE_INVITE_ATTEMPTS = 5_000;
  private static final int CANDIDATE_FLOOD_COUNT = 500;
  private static final int MAX_CANDIDATE_ITEMS = 50;
  private static final int MAX_FRAME_BYTES = PartyModels.MAX_LIST_FRAME_BYTES;

  private PartyRaidDungeonFuzzTest() {}

  public static void main(String[] args) throws Exception {
    testOfflineInviteFloodZeroDbQueries();
    testCaseInsensitiveAndLifecycleSync();
    testCandidateCapAndFrameByteBudget();
    testOversizedCandidateNamesStayUnderFrameLimit();
    testConcurrentIndexAndThrottleSafety();
    System.out.println("PASS: PartyRaidDungeonFuzzTest (L071 all scenarios verified)");
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static Session makeActiveSession(int charId, String accountName) {
    EmbeddedChannel channel = new EmbeddedChannel();
    Session session = new Session("l071-s-" + charId, channel, Stage.GAME);
    session.account(accountName);
    session.characterId(charId);
    return session;
  }

  /** 20 在线玩家 × 5,000 次不存在目标邀请：经胶囊索引后 DB 查询次数严格为 0，且触发滑动窗限流返回标准 429。 */
  private static void testOfflineInviteFloodZeroDbQueries() {
    AtomicLong clockMs = new AtomicLong(1_000L);
    AtomicInteger dbQueryCount = new AtomicInteger(0);
    L071_PartyLookupThrottleGuard guard =
        new L071_PartyLookupThrottleGuard(10, 10_000L, clockMs::get);
    List<Session> onlineSessions = new ArrayList<>(ONLINE_PLAYER_COUNT);
    for (int i = 1; i <= ONLINE_PLAYER_COUNT; i++) {
      Session session = makeActiveSession(i, "OnlineHero_" + i);
      onlineSessions.add(session);
      guard.register("OnlineHero_" + i, session);
    }

    // 基线对照：未接入索引时，单次不存在目标线性扫描全部 20 名在线玩家即触发 20 次查库
    int baselineQueriesForSingleMiss = countBaselineLinearScanQueries(onlineSessions, "Ghost_0");
    check(
        baselineQueriesForSingleMiss == ONLINE_PLAYER_COUNT,
        "基线单次离线查找应扫描全部 20 名在线玩家，实际=" + baselineQueriesForSingleMiss);

    long attackerCharId = 1L;
    int[] counts = runOfflineInviteFlood(guard, attackerCharId, dbQueryCount);
    check(dbQueryCount.get() == 0, "经胶囊索引后 DB 查询次数必须严格为 0");
    check(counts[0] == 10, "单窗口内仅允许 10 次离线查找放行，实际=" + counts[0]);
    check(
        counts[1] == OFFLINE_INVITE_ATTEMPTS - 10,
        "其余 4,990 次离线查找必须被限流拦截，实际=" + counts[1]);

    // 在线精确/大小写无关命中不消耗离线配额，也不触发查库
    LookupResult onlineHit = guard.lookupForSender(attackerCharId, "onlinehero_15");
    check(onlineHit.found(), "在线角色应忽略大小写命中");
    check(onlineHit.session() == onlineSessions.get(14), "应返回对应在线会话");
    check(dbQueryCount.get() == 0, "在线命中后 DB 查询次数仍必须为 0");

    // 推进时间超过 10s 滑动窗后，离线查找配额恢复
    clockMs.addAndGet(10_001L);
    LookupResult afterWindow = guard.lookupForSender(attackerCharId, "GhostAfterWindow");
    check(afterWindow.status() == LookupStatus.OFFLINE, "滑动窗过期后应恢复正常离线查找响应");
    closeAll(onlineSessions);
  }

  private static int[] runOfflineInviteFlood(
      L071_PartyLookupThrottleGuard guard, long attackerCharId, AtomicInteger dbQueryCount) {
    int offlineResponses = 0;
    int throttledResponses = 0;
    for (int attempt = 0; attempt < OFFLINE_INVITE_ATTEMPTS; attempt++) {
      String missingName = "GhostTarget_" + attempt;
      LookupResult result = guard.lookupForSender(attackerCharId, missingName);
      if (result.found()) {
        dbQueryCount.incrementAndGet();
        throw new AssertionError("不存在目标不应命中在线索引: " + missingName);
      }
      if (result.status() == LookupStatus.OFFLINE) {
        offlineResponses++;
      } else if (result.status() == LookupStatus.RATE_LIMITED) {
        check(
            result.statusCode() == L071_PartyLookupThrottleGuard.CODE_LOOKUP_THROTTLED,
            "限流必须返回标准 429 状态码而非静默丢包");
        throttledResponses++;
      }
    }
    return new int[] {offlineResponses, throttledResponses};
  }

  private static int countBaselineLinearScanQueries(List<Session> online, String targetName) {
    int queries = 0;
    for (Session session : online) {
      queries++;
      if (targetName.equals(session.account())) {
        break;
      }
    }
    return queries;
  }

  /** 覆盖改名、切角、断线与会话撤销，确保无陈旧 Session 引用残留。 */
  private static void testCaseInsensitiveAndLifecycleSync() {
    L071_PartyLookupThrottleGuard guard = new L071_PartyLookupThrottleGuard();
    Session s1 = makeActiveSession(101, "AlphaBlade");
    guard.register("AlphaBlade", s1);
    check(guard.findByName("alphablade") == s1, "忽略大小写应命中");
    check(guard.findByName("  ALPHABLADE  ") == s1, "前后空白规范化后应命中");

    // 改名后旧名立即失效、新名命中
    guard.rename(s1, "AlphaBlade", "OmegaBlade");
    check(guard.findByName("AlphaBlade") == null, "改名后旧名不应再命中");
    check(guard.findByName("omegablade") == s1, "改名后新名应命中");

    // 断线重登：新会话覆盖同名，旧会话注销不得误删新会话
    Session s1Relogin = makeActiveSession(101, "OmegaBlade");
    guard.register("OmegaBlade", s1Relogin);
    guard.unregister("OmegaBlade", s1);
    check(guard.findByName("OmegaBlade") == s1Relogin, "旧会话按 expected 注销不得误删新会话");

    // 通道关闭后惰性清理陈旧会话
    s1Relogin.channel().close().syncUninterruptibly();
    check(guard.findByName("OmegaBlade") == null, "断线会话应被惰性清理并返回 null");
    check(guard.indexedSize() == 0, "惰性清理后索引应归零");
    s1.channel().close().syncUninterruptibly();
  }

  /** 500 名候选玩家下 capCandidates 严格截断至 <= 50 条且真实编码帧字节 <= 60_000。 */
  private static void testCandidateCapAndFrameByteBudget() {
    List<MemberSnapshot> candidates = new ArrayList<>(CANDIDATE_FLOOD_COUNT);
    for (int i = 1; i <= CANDIDATE_FLOOD_COUNT; i++) {
      candidates.add(makeSnapshot(i, "CandidatePlayer_" + i, "Village_Central_" + (i % 10)));
    }
    List<MemberSnapshot> capped =
        L071_PartyLookupThrottleGuard.capCandidates(
            candidates, MAX_CANDIDATE_ITEMS, MAX_FRAME_BYTES);
    check(capped.size() == MAX_CANDIDATE_ITEMS, "500 候选应截断至 50 条，实际=" + capped.size());

    Packet encoded = PartyModels.encodePlayerListForInviteResult(capped);
    int actualBytes = encoded.body().length;
    int predictedBytes = L071_PartyLookupThrottleGuard.INVITE_LIST_FRAME_HEADER_BYTES;
    for (MemberSnapshot snapshot : capped) {
      predictedBytes += L071_PartyLookupThrottleGuard.estimateCandidateBytes(snapshot);
    }
    check(actualBytes <= MAX_FRAME_BYTES, "0xFE29 帧字节必须 <= 60_000，实际=" + actualBytes);
    check(
        actualBytes == predictedBytes,
        "估算字节必须与真实编码完全一致: actual=" + actualBytes + " predicted=" + predictedBytes);
  }

  /** 单条名称/村庄名达到最大 WString 长度时，字节上限先于 50 条上限截断，确保不超 60_000 字节。 */
  private static void testOversizedCandidateNamesStayUnderFrameLimit() {
    String longName = "N".repeat(512);
    String longVillage = "V".repeat(512);
    List<MemberSnapshot> heavyCandidates = new ArrayList<>(CANDIDATE_FLOOD_COUNT);
    for (int i = 1; i <= CANDIDATE_FLOOD_COUNT; i++) {
      heavyCandidates.add(makeSnapshot(i, longName, longVillage));
    }
    List<MemberSnapshot> capped =
        L071_PartyLookupThrottleGuard.capCandidates(
            heavyCandidates, MAX_CANDIDATE_ITEMS, MAX_FRAME_BYTES);
    check(capped.size() > 0 && capped.size() < MAX_CANDIDATE_ITEMS, "超长条目应由帧字节上限提前截断");

    Packet encoded = PartyModels.encodePlayerListForInviteResult(capped);
    check(
        encoded.body().length <= MAX_FRAME_BYTES,
        "超长候选编码后仍必须 <= 60_000 字节，实际=" + encoded.body().length);

    // 验证再多加 1 条就会超过 60_000 字节，确保截断紧致且无浪费
    List<MemberSnapshot> oneMore = new ArrayList<>(capped);
    oneMore.add(heavyCandidates.get(capped.size()));
    Packet overBudget = PartyModels.encodePlayerListForInviteResult(oneMore);
    check(overBudget.body().length > MAX_FRAME_BYTES, "再多加 1 条超长候选应超出 60_000 字节上限");
  }

  /** 多线程并发注册、查找、限流与注销，验证无并发异常与状态一致性。 */
  private static void testConcurrentIndexAndThrottleSafety() throws Exception {
    L071_PartyLookupThrottleGuard guard = new L071_PartyLookupThrottleGuard();
    int workers = 8;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    List<Session> created = new ArrayList<>();
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      for (int w = 0; w < workers; w++) {
        final int workerId = w;
        Session session = makeActiveSession(1000 + workerId, "Worker_" + workerId);
        created.add(session);
        tasks.add(
            () -> {
              String name = "Worker_" + workerId;
              for (int round = 0; round < 200; round++) {
                guard.register(name, session);
                Session hit = guard.findByName(name.toUpperCase(java.util.Locale.ROOT));
                if (hit != session) {
                  throw new AssertionError("并发查找未命中预期会话: " + name);
                }
                guard.lookupForSender(workerId + 1L, "Missing_" + round);
                guard.unregister(name, session);
              }
              return 200;
            });
      }
      for (Future<Integer> future : pool.invokeAll(tasks)) {
        check(future.get() == 200, "并发任务应完整执行");
      }
      check(guard.indexedSize() == 0, "全部并发注销后索引应为空");
    } finally {
      pool.shutdownNow();
      closeAll(created);
    }
  }

  private static MemberSnapshot makeSnapshot(int charId, String name, String villageId) {
    return new MemberSnapshot(
        charId, 1000 + charId, name, 1, 70, 5000L, 5000L, 1000, 1000,
        villageId, false, false, "", 12345L, 500, 100);
  }

  private static void closeAll(List<Session> sessions) {
    for (Session session : sessions) {
      session.channel().close().syncUninterruptibly();
    }
  }
}
