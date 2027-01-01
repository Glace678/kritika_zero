// 【模块职责】L053 红队爆破与会话池耗尽靶场测试，验证登录频控、大小写归并、注册限流、配额淘汰与高基数并发内存界。
// 【上游入口与下游输出】独立 main 入口运行；调用 GatewayHandler 密码校验与 L053_LoginThrottleAndPoolGuard，输出逐项断言报告。
// 【线程模型与不变量】前四组场景使用确定性虚拟时钟，第五组使用 8 线程并发压测并断言无未捕获异常与容量越界。
// 【安全修改指南（供人类与轻量 AI 阅读）】使用 JDK 21 javac 编译后运行，全部断言通过时退出码为 0。
package org.jfzr.redteam.fuzz;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.handler.GatewayHandler;
import org.jfzr.redteam.guards.L053_GatewayInflightQuotaGuard;
import org.jfzr.redteam.guards.L053_LoginThrottleAndPoolGuard;
import org.jfzr.redteam.guards.L053_LoginThrottleAndPoolGuard.Config;
import org.jfzr.redteam.guards.L053_LoginThrottleAndPoolGuard.Decision;

public final class L053_LoginBruteforceFuzzTest {
  private static final long SESSION_TTL_MS = 86_400_000L;
  private static final int LAUNCHER_GLOBAL_POOL_LIMIT = 4_096;
  private static final SecureRandom RANDOM = new SecureRandom();

  private record SimulatedCredential(String account, long expires) {}

  public static void main(String[] args) throws Exception {
    System.out.println("=== L053 红队登录爆破与会话池耗尽靶场开始 ===");
    testGatewayBruteforceBaselineAndGuard();
    testCaseVariantAccountBypassBlocked();
    testSourceIpSprayAndRegisterFlood();
    testLauncherPoolExhaustionBaselineAndGuard();
    testHighCardinalityConcurrencyMemoryBound();
    testGateway260BurstInflightQuotaGuard();
    System.out.println("=== L053 红队靶场全部断言通过 (6/6) ===");
  }

  private static void testGatewayBruteforceBaselineAndGuard() throws Exception {
    String storedHash = GatewayHandler.hashSaltedPassword("CorrectPass#2026");

    // 1) 基线复现：无守卫时连续错误密码全部穿透 210,000 轮 PBKDF2
    int baselineRounds = 6;
    int baselinePenetrated = 0;
    long baselineStartNs = System.nanoTime();
    for (int i = 0; i < baselineRounds; i++) {
      boolean ok = GatewayHandler.verifySaltedPassword("WrongPass_" + i, storedHash);
      assertTrue(!ok, "基线错误密码不应通过校验");
      baselinePenetrated++;
    }
    long baselineElapsedMs = (System.nanoTime() - baselineStartNs) / 1_000_000L;
    assertEquals(baselineRounds, baselinePenetrated, "基线无守卫时所有失败尝试均穿透认证层");

    // 2) 接入守卫：第 5 次失败触发退避锁定，后续 100 次在进入 PBKDF2 前 O(1) 截断
    AtomicLong clock = new AtomicLong(1_000_000L);
    Config cfg = new Config(5, 15, 300_000L, 15_000L, 120_000L, 5, 600_000L, 4, 512);
    L053_LoginThrottleAndPoolGuard guard = new L053_LoginThrottleAndPoolGuard(cfg, clock::get);

    int pbkdf2Calls = 0;
    int blockedCalls = 0;
    long guardedStartNs = System.nanoTime();
    for (int i = 0; i < 105; i++) {
      Decision check = guard.checkAllowed("hero_001", "198.51.100.11");
      if (!check.allowed()) {
        blockedCalls++;
        continue;
      }
      boolean ok = GatewayHandler.verifySaltedPassword("WrongPass_" + i, storedHash);
      pbkdf2Calls++;
      assertTrue(!ok, "错误密码校验应失败");
      guard.recordFailure("hero_001", "198.51.100.11");
    }
    long guardedElapsedMs = (System.nanoTime() - guardedStartNs) / 1_000_000L;
    assertEquals(5, pbkdf2Calls, "守卫应仅放行阈值内 5 次进入 PBKDF2");
    assertEquals(100, blockedCalls, "阈值后的 100 次爆破必须 O(1) 拦截");

    Decision locked = guard.checkAllowed("hero_001", "198.51.100.11");
    assertTrue(!locked.allowed(), "达到阈值后应处于锁定态");
    assertEquals(15_000L, locked.retryAfterMs(), "首次锁定退避应为 baseLockoutMs=15000ms");

    // 3) 首次锁定到期后再次失败：验证指数退避翻倍 (30,000ms)
    clock.addAndGet(15_001L);
    assertTrue(guard.checkAllowed("hero_001", "198.51.100.11").allowed(), "窗口过期后应恢复尝试");
    Decision secondLock = guard.recordFailure("hero_001", "198.51.100.11");
    assertTrue(!secondLock.allowed(), "第 6 次连续失败应再次触发锁定");
    assertEquals(30_000L, secondLock.retryAfterMs(), "第 6 次失败应指数退避至 30000ms");

    // 4) 到期后成功登录：验证失败计数清零，偶发输错 1 次不会立即触发锁定
    clock.addAndGet(30_001L);
    assertTrue(guard.checkAllowed("hero_001", "198.51.100.11").allowed(), "二次锁定到期后应放行");
    assertTrue(
        GatewayHandler.verifySaltedPassword("CorrectPass#2026", storedHash), "正确密码应校验通过");
    guard.recordSuccess("hero_001", "198.51.100.11");
    Decision afterReset = guard.recordFailure("hero_001", "198.51.100.11");
    assertTrue(afterReset.allowed(), "登录成功清零后单次误输不应立即锁定");

    System.out.printf(
        "[PASS] 1/6 网关爆破基线与守卫: baseline=%d/%d穿透(%dms), guarded=%d次PBKDF2 + %d次O(1)拦截(%dms)%n",
        baselinePenetrated, baselineRounds, baselineElapsedMs, pbkdf2Calls, blockedCalls, guardedElapsedMs);
  }

  private static void testCaseVariantAccountBypassBlocked() {
    AtomicLong clock = new AtomicLong(2_000_000L);
    L053_LoginThrottleAndPoolGuard guard = new L053_LoginThrottleAndPoolGuard(clock::get);
    String[] variants = {"Victim", "victim", "VICTIM", " ViCtIm ", "vIcTiM"};

    for (int i = 0; i < variants.length; i++) {
      String ip = "198.51.100." + (20 + i);
      assertTrue(guard.checkAllowed(variants[i], ip).allowed(), "第 " + (i + 1) + " 次变体尝试前应放行");
      guard.recordFailure(variants[i], ip);
    }
    for (String variant : variants) {
      Decision decision = guard.checkAllowed(variant, "198.51.100.99");
      assertTrue(!decision.allowed(), "大小写变体 '" + variant + "' 必须归并锁定，禁止绕过");
      assertEquals("account_locked", decision.reason(), "拦截原因应为 account_locked");
    }
    assertEquals(1, guard.trackedAccountCount(), "5 种大小写变体应归并为 1 条账号桶");
    System.out.println("[PASS] 2/6 跨大小写账号变体绕过拦截: 5 种变体归并为 1 桶并同步锁定");
  }

  private static void testSourceIpSprayAndRegisterFlood() {
    AtomicLong clock = new AtomicLong(3_000_000L);
    Config cfg = new Config(5, 15, 300_000L, 15_000L, 120_000L, 5, 600_000L, 4, 512);
    L053_LoginThrottleAndPoolGuard guard = new L053_LoginThrottleAndPoolGuard(cfg, clock::get);

    // 1) 同源 IP 跨 15 个不同账号喷洒猜密
    String attackerIp = "203.0.113.10";
    for (int i = 0; i < 15; i++) {
      String acc = "spray_user_" + i;
      assertTrue(guard.checkAllowed(acc, attackerIp).allowed(), "未达 IP 阈值前应放行");
      guard.recordFailure(acc, attackerIp);
    }
    Decision sprayed = guard.checkAllowed("brand_new_victim", attackerIp);
    assertTrue(!sprayed.allowed(), "第 16 次同源 IP 跨账号喷洒必须被阻断");
    assertEquals("ip_locked", sprayed.reason(), "拦截原因应为 ip_locked");
    assertTrue(
        guard.checkAllowed("brand_new_victim", "198.51.100.7").allowed(),
        "其他正常源 IP 登录不应受攻击 IP 锁定牵连");

    clock.addAndGet(15_001L);
    assertTrue(
        guard.checkAllowed("brand_new_victim", attackerIp).allowed(), "IP 锁定窗口到期后应自动恢复");

    // 2) /api/register 同源 IP 高频注册洪泛
    for (int i = 0; i < 5; i++) {
      assertTrue(guard.checkAndRecordRegister("127.0.0.1").allowed(), "窗口内前 5 次注册应放行");
    }
    Decision regBlocked = guard.checkAndRecordRegister("127.0.0.1");
    assertTrue(!regBlocked.allowed(), "第 6 次同源注册必须被限流阻断");
    assertEquals("register_rate_limited", regBlocked.reason(), "拦截原因应为 register_rate_limited");
    assertTrue(regBlocked.retryAfterMs() > 0L, "注册限流应返回正数 retryAfterMs");

    clock.addAndGet(600_001L);
    assertTrue(guard.checkAndRecordRegister("127.0.0.1").allowed(), "注册窗口过期后应恢复放行");

    System.out.println("[PASS] 3/6 同源 IP 密码喷洒与 /api/register 洪泛阻断及窗口恢复验证通过");
  }

  private static void testLauncherPoolExhaustionBaselineAndGuard() {
    AtomicLong clock = new AtomicLong(4_000_000L);

    // 1) 基线复现：模拟 LauncherApi.issue 仅清过期条目 + size > 4096 抛异常
    ConcurrentMap<String, SimulatedCredential> baselineSessions = new ConcurrentHashMap<>();
    for (int i = 0; i < LAUNCHER_GLOBAL_POOL_LIMIT + 1; i++) {
      clock.addAndGet(1L);
      simulateNativeIssue(baselineSessions, "attacker_01", SESSION_TTL_MS, clock.get());
    }
    assertEquals(LAUNCHER_GLOBAL_POOL_LIMIT + 1, baselineSessions.size(), "基线单账号应占满 4097 槽位");

    boolean baselineDoSObserved = false;
    try {
      simulateNativeIssue(baselineSessions, "legit_player", SESSION_TTL_MS, clock.get());
    } catch (IllegalArgumentException expected) {
      baselineDoSObserved = expected.getMessage().contains("登录请求过多");
    }
    assertTrue(baselineDoSObserved, "基线第 4098 次正常玩家登录必须复现全局 4096 池满拒绝服务");

    // 2) 接入守卫配额：单账号连续签发 4097 次，始终 <= 4 个活跃会话，第 4098 次正常玩家成功
    L053_LoginThrottleAndPoolGuard guard = new L053_LoginThrottleAndPoolGuard(clock::get);
    ConcurrentMap<String, SimulatedCredential> guardedSessions = new ConcurrentHashMap<>();
    List<String> issuedTokens = new ArrayList<>(LAUNCHER_GLOBAL_POOL_LIMIT + 1);
    for (int i = 0; i < LAUNCHER_GLOBAL_POOL_LIMIT + 1; i++) {
      clock.addAndGet(1L);
      guard.reserveAccountSessionSlot(
          guardedSessions,
          "attacker_01",
          4,
          SimulatedCredential::account,
          SimulatedCredential::expires);
      String token =
          simulateNativeIssue(guardedSessions, "attacker_01", SESSION_TTL_MS, clock.get());
      issuedTokens.add(token);
      assertTrue(guardedSessions.size() <= 4, "单账号活跃会话数恒定 <= 4");
    }
    assertEquals(4, guardedSessions.size(), "单账号 4097 次登录后池内仅保留最新 4 个会话");
    assertTrue(!guardedSessions.containsKey(issuedTokens.get(0)), "最早签发的旧令牌应已被淘汰");
    assertTrue(
        guardedSessions.containsKey(issuedTokens.get(issuedTokens.size() - 1)),
        "最新签发的令牌应保留在池中");

    String legitToken =
        simulateNativeIssue(guardedSessions, "legit_player", SESSION_TTL_MS, clock.get());
    assertTrue(guardedSessions.containsKey(legitToken), "第 4098 次正常玩家登录必须成功签发会话");
    assertEquals(5, guardedSessions.size(), "池中应为 4 个攻击者会话 + 1 个正常玩家会话");

    // 3) 显式注销清理：大小写不敏感回收攻击者全部会话，不影响正常玩家
    int revoked =
        guard.revokeAccountSessions(
            guardedSessions, "ATTACKER_01", SimulatedCredential::account);
    assertEquals(4, revoked, "注销清理应精准回收 attacker_01 的全部 4 个会话");
    assertEquals(1, guardedSessions.size(), "回收后正常玩家会话不受影响");
    assertTrue(guardedSessions.containsKey(legitToken), "正常玩家令牌必须仍然有效");

    System.out.println(
        "[PASS] 4/6 LauncherApi 4097 池耗尽基线复现与守卫配额(<=4)/注销回收验证通过");
  }

  private static void testHighCardinalityConcurrencyMemoryBound() throws Exception {
    int maxTracked = 128;
    AtomicLong clock = new AtomicLong(5_000_000L);
    Config cfg = new Config(5, 15, 300_000L, 15_000L, 120_000L, 5, 600_000L, 4, maxTracked);
    L053_LoginThrottleAndPoolGuard guard = new L053_LoginThrottleAndPoolGuard(cfg, clock::get);
    ConcurrentMap<String, SimulatedCredential> sessions = new ConcurrentHashMap<>();

    int threads = 8;
    int opsPerThread = 400;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    AtomicInteger errors = new AtomicInteger();
    List<Future<?>> futures = new ArrayList<>();

    for (int t = 0; t < threads; t++) {
      final int tid = t;
      futures.add(
          pool.submit(
              () -> {
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                for (int i = 0; i < opsPerThread; i++) {
                  try {
                    String acc = "rnd_acc_" + tid + "_" + rnd.nextInt(2_000);
                    String ip = "10." + tid + "." + rnd.nextInt(256) + "." + rnd.nextInt(256);
                    guard.checkAllowed(acc, ip);
                    guard.recordFailure(acc, ip);
                    if ((i & 7) == 0) {
                      guard.checkAndRecordRegister(ip);
                    }
                    if ((i & 15) == 0) {
                      guard.recordSuccess(acc, ip);
                    }
                    if ((i & 31) == 0) {
                      guard.reserveAccountSessionSlot(
                          sessions,
                          acc,
                          4,
                          SimulatedCredential::account,
                          SimulatedCredential::expires);
                      sessions.put(
                          acc + "_" + i,
                          new SimulatedCredential(acc, clock.get() + SESSION_TTL_MS));
                    }
                    if ((i & 63) == 0) {
                      clock.addAndGet(50L);
                    }
                  } catch (Throwable failure) {
                    errors.incrementAndGet();
                    failure.printStackTrace(System.err);
                  }
                }
              }));
    }
    for (Future<?> f : futures) {
      f.get();
    }
    pool.shutdownNow();

    assertEquals(0, errors.get(), "高并发高基数压测不得抛出任何未捕获异常");
    assertTrue(
        guard.trackedAccountCount() <= maxTracked,
        "账号跟踪表必须 <= maxTrackedKeys(" + maxTracked + "), 实际=" + guard.trackedAccountCount());
    assertTrue(
        guard.trackedIpCount() <= maxTracked,
        "IP 跟踪表必须 <= maxTrackedKeys(" + maxTracked + "), 实际=" + guard.trackedIpCount());
    assertTrue(
        guard.trackedRegisterIpCount() <= maxTracked,
        "注册限流表必须 <= maxTrackedKeys("
            + maxTracked
            + "), 实际="
            + guard.trackedRegisterIpCount());

    System.out.printf(
        "[PASS] 5/6 高基数并发内存界压测: accounts=%d/%d, ips=%d/%d, registerIps=%d/%d, errors=0%n",
        guard.trackedAccountCount(),
        maxTracked,
        guard.trackedIpCount(),
        maxTracked,
        guard.trackedRegisterIpCount(),
        maxTracked);
  }

  private static void testGateway260BurstInflightQuotaGuard() throws Exception {
    int burstSize = 260;
    String attackerIp = "203.0.113.66";
    int baselineLegitRejected = runBaseline260Burst(burstSize, attackerIp);
    assertEquals(8, baselineLegitRejected, "无配额基线在单 IP 260 并发突发时应导致正常 IP 100% 拒载");

    ThreadPoolExecutor guardedPool = createGatewayAuthPool();
    L053_GatewayInflightQuotaGuard guard = new L053_GatewayInflightQuotaGuard();
    CountDownLatch releaseWorkers = new CountDownLatch(1);
    CountDownLatch allFinished = new CountDownLatch(28);
    AtomicInteger admittedAttacker = new AtomicInteger();
    AtomicInteger quotaRejectedAttacker = new AtomicInteger();
    AtomicInteger executorRejectedAttacker = new AtomicInteger();

    try {
      runConcurrentAttackerBurst(
          burstSize,
          attackerIp,
          guard,
          guardedPool,
          releaseWorkers,
          allFinished,
          admittedAttacker,
          quotaRejectedAttacker,
          executorRejectedAttacker);
      assertEquals(4, admittedAttacker.get(), "受守卫保护时单 IP 最多仅 4 个任务进入计算队列");
      assertEquals(256, quotaRejectedAttacker.get(), "其余 256 个同源突发必须在 EventLoop O(1) 拒载");
      assertEquals(0, executorRejectedAttacker.get(), "全局 256 队列不得因单 IP 突发触发 AbortPolicy");
      assertEquals(4, guard.inFlightForIp(attackerIp), "攻击 IP 当前在途计数应精确为 4");

      verifyThirdPartyAndNatLogins(guard, guardedPool, releaseWorkers, allFinished);
      releaseWorkers.countDown();
      assertTrue(allFinished.await(10, TimeUnit.SECONDS), "全部 28 个受保护登录任务应在 10s 内完成并归还配额");
    } finally {
      releaseWorkers.countDown();
      guardedPool.shutdownNow();
    }

    assertEquals(0, guard.trackedAccountCount(), "任务结束后账号在途映射表必须归零清理，无内存泄漏");
    assertEquals(0, guard.trackedIpCount(), "任务结束后 IP 在途映射表必须归零清理，无内存泄漏");
    assertEquals(0, guard.inFlightForIp(attackerIp), "攻击 IP 计数必须归零");
    assertEquals(0, guard.inFlightForIp("192.0.2.50"), "NAT IP 计数必须归零");
    verifyInflightMapCapacityBound();

    System.out.printf(
        "[PASS] 6/6 网关 260 并发突发配额守卫: baselineLegitRejected=%d/8, guardedAdmitted=%d/260, "
            + "quotaRejected=%d, legitPass=20/20, natPass=4/4, leakedKeys=%d/%d%n",
        baselineLegitRejected,
        admittedAttacker.get(),
        quotaRejectedAttacker.get(),
        guard.trackedAccountCount(),
        guard.trackedIpCount());
  }

  private static int runBaseline260Burst(int burstSize, String attackerIp) throws Exception {
    ThreadPoolExecutor baselinePool = createGatewayAuthPool();
    CountDownLatch workersBusy = new CountDownLatch(2);
    CountDownLatch releaseWorkers = new CountDownLatch(1);
    int attackerRejected = 0;
    int legitRejected = 0;
    try {
      for (int i = 0; i < burstSize; i++) {
        try {
          baselinePool.execute(
              () -> {
                workersBusy.countDown();
                awaitQuietly(releaseWorkers);
              });
        } catch (RejectedExecutionException rejected) {
          attackerRejected++;
        }
      }
      assertTrue(workersBusy.await(5, TimeUnit.SECONDS), "基线 2 个认证工作线程应全部被占用");
      assertTrue(attackerRejected >= 2, "基线 2 线程+256 队列被单 IP " + attackerIp + " 260 突发打满");
      for (int i = 0; i < 8; i++) {
        try {
          baselinePool.execute(() -> awaitQuietly(releaseWorkers));
        } catch (RejectedExecutionException rejected) {
          legitRejected++;
        }
      }
    } finally {
      releaseWorkers.countDown();
      baselinePool.shutdownNow();
    }
    return legitRejected;
  }

  private static void runConcurrentAttackerBurst(
      int burstSize,
      String attackerIp,
      L053_GatewayInflightQuotaGuard guard,
      ThreadPoolExecutor pool,
      CountDownLatch releaseWorkers,
      CountDownLatch allFinished,
      AtomicInteger admitted,
      AtomicInteger quotaRejected,
      AtomicInteger executorRejected)
      throws Exception {
    ExecutorService callers = Executors.newFixedThreadPool(8);
    CountDownLatch startGate = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>(burstSize);
    try {
      for (int i = 0; i < burstSize; i++) {
        final String acc = "burst_acc_" + i;
        futures.add(
            callers.submit(
                () -> {
                  awaitQuietly(startGate);
                  L053_GatewayInflightQuotaGuard.Permit permit =
                      guard.tryAcquireInFlight(acc, attackerIp);
                  if (permit == null) {
                    quotaRejected.incrementAndGet();
                    return;
                  }
                  try {
                    pool.execute(
                        () -> {
                          try {
                            awaitQuietly(releaseWorkers);
                          } finally {
                            L053_GatewayInflightQuotaGuard.releaseInFlight(permit);
                            permit.release();
                            allFinished.countDown();
                          }
                        });
                    admitted.incrementAndGet();
                  } catch (RejectedExecutionException rejected) {
                    L053_GatewayInflightQuotaGuard.releaseInFlight(permit);
                    executorRejected.incrementAndGet();
                  }
                }));
      }
      startGate.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      callers.shutdownNow();
    }
  }

  private static void verifyThirdPartyAndNatLogins(
      L053_GatewayInflightQuotaGuard guard,
      ThreadPoolExecutor pool,
      CountDownLatch releaseWorkers,
      CountDownLatch allFinished) {
    for (int i = 0; i < 20; i++) {
      String legitAcc = "legit_player_" + i;
      String legitIp = "198.51.100." + (i + 1);
      L053_GatewayInflightQuotaGuard.Permit permit = guard.tryAcquireInFlight(legitAcc, legitIp);
      assertTrue(permit != null, "第三方正常 IP " + legitIp + " 不应受攻击 IP 牵连");
      pool.execute(
          () -> {
            try {
              awaitQuietly(releaseWorkers);
            } finally {
              L053_GatewayInflightQuotaGuard.releaseInFlight(permit);
              allFinished.countDown();
            }
          });
    }
    String natIp = "192.0.2.50";
    for (int i = 0; i < 4; i++) {
      L053_GatewayInflightQuotaGuard.Permit permit = guard.tryAcquireInFlight("nat_user_" + i, natIp);
      assertTrue(permit != null, "同 NAT IP 下前 4 名不同账号玩家应全部放行");
      pool.execute(
          () -> {
            try {
              awaitQuietly(releaseWorkers);
            } finally {
              L053_GatewayInflightQuotaGuard.releaseInFlight(permit);
              allFinished.countDown();
            }
          });
    }
    L053_GatewayInflightQuotaGuard.Decision natFifth =
        guard.tryAcquireWithReason("nat_user_4", natIp);
    assertTrue(!natFifth.allowed(), "同 NAT IP 第 5 条并发必须被单 IP 上限拦截");
    assertEquals("ip_inflight_limit", natFifth.reason(), "拦截原因应为 ip_inflight_limit");
    L053_GatewayInflightQuotaGuard.Decision dupAccount =
        guard.tryAcquireWithReason("NAT_USER_0", "192.0.2.99");
    assertTrue(!dupAccount.allowed(), "同账号大小写变体跨 IP 并发必须被单账号上限 1 拦截");
    assertEquals("account_inflight_limit", dupAccount.reason(), "拦截原因应为 account_inflight_limit");
  }

  private static void verifyInflightMapCapacityBound() {
    L053_GatewayInflightQuotaGuard tiny =
        new L053_GatewayInflightQuotaGuard(new L053_GatewayInflightQuotaGuard.Config(1, 4, 2));
    L053_GatewayInflightQuotaGuard.Permit p1 = tiny.tryAcquireInFlight("cap_a", "198.51.100.201");
    L053_GatewayInflightQuotaGuard.Permit p2 = tiny.tryAcquireInFlight("cap_b", "198.51.100.202");
    assertTrue(p1 != null && p2 != null, "容量上限内的前 2 个键应成功获取配额");
    L053_GatewayInflightQuotaGuard.Decision capHit =
        tiny.tryAcquireWithReason("cap_c", "198.51.100.203");
    assertTrue(!capHit.allowed(), "超过 maxTrackedKeys(2) 时应拒绝新键防止 OOM");
    assertEquals("account_map_capacity_exceeded", capHit.reason(), "超限时应返回容量受限原因");
    assertEquals(2, tiny.trackedAccountCount(), "账号键数不得超过 maxTrackedKeys");
    assertEquals(2, tiny.trackedIpCount(), "IP 键数不得超过 maxTrackedKeys");
    L053_GatewayInflightQuotaGuard.releaseInFlight(p1);
    L053_GatewayInflightQuotaGuard.releaseInFlight(p2);
    assertEquals(0, tiny.trackedAccountCount(), "释放后容量测试账号键应全部回收");
    assertEquals(0, tiny.trackedIpCount(), "释放后容量测试 IP 键应全部回收");
  }

  private static ThreadPoolExecutor createGatewayAuthPool() {
    return new ThreadPoolExecutor(
        2, 2, 60L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(256), new ThreadPoolExecutor.AbortPolicy());
  }

  private static void awaitQuietly(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static String simulateNativeIssue(
      ConcurrentMap<String, SimulatedCredential> sessions, String account, long ttlMs, long now) {
    sessions.entrySet().removeIf(entry -> entry.getValue().expires() < now);
    if (sessions.size() > LAUNCHER_GLOBAL_POOL_LIMIT) {
      throw new IllegalArgumentException("登录请求过多，请稍后重试");
    }
    byte[] buffer = new byte[32];
    RANDOM.nextBytes(buffer);
    String token = HexFormat.of().formatHex(buffer);
    sessions.put(token, new SimulatedCredential(account, now + ttlMs));
    return token;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("ASSERTION FAILED: " + message);
    }
  }

  private static void assertEquals(long expected, long actual, String message) {
    if (expected != actual) {
      throw new AssertionError(
          "ASSERTION FAILED: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }

  private static void assertEquals(Object expected, Object actual, String message) {
    if (!java.util.Objects.equals(expected, actual)) {
      throw new AssertionError(
          "ASSERTION FAILED: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
