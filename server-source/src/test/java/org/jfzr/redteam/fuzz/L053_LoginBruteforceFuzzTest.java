// 【模块职责】L053 红队爆破与会话池耗尽靶场测试，验证登录频控、大小写归并、注册限流、配额淘汰与高基数并发内存界。
// 【上游入口与下游输出】独立 main 入口运行；调用 GatewayHandler 密码校验与 L053_LoginThrottleAndPoolGuard，输出逐项断言报告。
// 【线程模型与不变量】前四组场景使用确定性虚拟时钟，第五组使用 8 线程并发压测并断言无未捕获异常与容量越界。
// 【安全修改指南（供人类与轻量 AI 阅读）】使用 JDK 21 javac 编译后运行，全部断言通过时退出码为 0。
package org.jfzr.redteam.fuzz;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.handler.GatewayHandler;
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
    testRegisterSuccessThrottleAndPoolExhaustion();
    testHighCardinalityConcurrencyMemoryBound();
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

  private static void testRegisterSuccessThrottleAndPoolExhaustion() {
    AtomicLong clock = new AtomicLong(4_500_000L);

    // 1) 基线复现：模拟 LauncherApi.handleRegister (L633-L651) 无成功注册频控 + issueSession (L277-L295) 单号限 1
    //    本机循环注册 4096 个不同新账号并登录，绕过单账号 1 槽限制并占满全局 MAX_CREDENTIALS = 4096 池
    ConcurrentMap<String, SimulatedCredential> baselineSessions = new ConcurrentHashMap<>();
    ConcurrentMap<String, String> baselineAccountSessions = new ConcurrentHashMap<>();
    for (int i = 0; i < LAUNCHER_GLOBAL_POOL_LIMIT; i++) {
      clock.addAndGet(1L);
      simulateSingleActiveIssueSession(
          baselineSessions, baselineAccountSessions, "bot_acc_" + i, SESSION_TTL_MS, clock.get());
    }
    assertEquals(LAUNCHER_GLOBAL_POOL_LIMIT, baselineSessions.size(), "基线 4096 个新号应占满全局会话池");

    boolean baselinePoolExhausted = false;
    try {
      simulateSingleActiveIssueSession(
          baselineSessions, baselineAccountSessions, "legit_player", SESSION_TTL_MS, clock.get());
    } catch (IllegalArgumentException expected) {
      baselinePoolExhausted = expected.getMessage().contains("登录请求过多");
    }
    assertTrue(baselinePoolExhausted, "基线多新号注册打满 4096 池后正常玩家登录必须触发拒绝服务");

    // 2) 接入守卫：正常家庭用户注册 1-2 个账号 200 通过，无感知影响
    Config cfg = new Config(5, 15, 300_000L, 15_000L, 120_000L, 5, 600_000L, 4, 512);
    L053_LoginThrottleAndPoolGuard guard = new L053_LoginThrottleAndPoolGuard(cfg, clock::get);
    ConcurrentMap<String, SimulatedCredential> guardedSessions = new ConcurrentHashMap<>();
    ConcurrentMap<String, String> guardedAccountSessions = new ConcurrentHashMap<>();

    String normalIp = "127.0.0.2";
    for (int i = 0; i < 2; i++) {
      long now = clock.addAndGet(10L);
      assertTrue(guard.checkRegisterAllowed(normalIp, now).allowed(), "正常用户注册 1-2 个账号应放行");
      assertTrue(guard.recordRegisterSuccess(normalIp, now).allowed(), "正常用户记录注册成功应放行");
      simulateSingleActiveIssueSession(
          guardedSessions, guardedAccountSessions, "family_" + i, SESSION_TTL_MS, now);
    }
    assertEquals(2, guardedSessions.size(), "正常用户 2 个账号应正常持有会话");

    // 3) 失败计数隔离：注册失败不消耗成功注册配额，注册成功也不清除 IP 失败计数
    String attackerIp = "127.0.0.1";
    for (int i = 0; i < 3; i++) {
      guard.recordFailure("bad_reg_" + i, attackerIp);
    }
    assertTrue(
        guard.checkRegisterAllowed(attackerIp, clock.get()).allowed(),
        "注册失败计数不得占用成功注册滑窗配额");
    assertEquals(1, guard.trackedIpCount(), "IP 失败桶应独立保留");

    // 4) 自动化脚本循环注册 4096 个新号 + 登录：单 IP 10 分钟内仅放行 5 次，其余 4091 次触发 HTTP 429 语义
    int allowedCount = 0;
    int throttled429Count = 0;
    long firstAllowedMs = 0L;
    for (int i = 0; i < LAUNCHER_GLOBAL_POOL_LIMIT; i++) {
      long now = clock.addAndGet(1L);
      Decision gate = guard.checkRegisterAllowed(attackerIp, now);
      if (!gate.allowed()) {
        throttled429Count++;
        assertEquals("register_rate_limited", gate.reason(), "HTTP 429 限流原因应为 register_rate_limited");
        long retryAfterSeconds = Math.max(1L, (gate.retryAfterMs() + 999L) / 1000L);
        assertTrue(gate.retryAfterMs() > 0L && retryAfterSeconds >= 1L, "HTTP 429 应提供正数 Retry-After");
        continue;
      }
      if (allowedCount == 0) {
        firstAllowedMs = now;
      }
      assertTrue(guard.recordRegisterSuccess(attackerIp, now).allowed(), "阈值内注册成功记录应返回允许");
      simulateSingleActiveIssueSession(
          guardedSessions, guardedAccountSessions, "bot_guarded_" + i, SESSION_TTL_MS, now);
      allowedCount++;
    }
    assertEquals(5, allowedCount, "单 IP 10 分钟窗口内仅允许 5 次成功注册");
    assertEquals(LAUNCHER_GLOBAL_POOL_LIMIT - 5, throttled429Count, "超出阈值的 4091 次注册必须返回 429 拦截");
    assertEquals(1, guard.trackedIpCount(), "成功注册不得清零既有 IP 失败跟踪记录");
    assertTrue(guardedSessions.size() < LAUNCHER_GLOBAL_POOL_LIMIT, "4096 全局会话池免遭单源耗尽");
    assertEquals(7, guardedSessions.size(), "池中应仅有 2 个正常用户 + 5 个受限注册会话");

    // 正常玩家登录不受影响
    String legitToken =
        simulateSingleActiveIssueSession(
            guardedSessions, guardedAccountSessions, "legit_player", SESSION_TTL_MS, clock.get());
    assertTrue(guardedSessions.containsKey(legitToken), "受守卫保护时正常玩家登录必须成功");

    // 5) 窗口未过期仍被拒绝，窗口过期后自动恢复（注入时钟，无 Thread.sleep）
    long midWindowMs = firstAllowedMs + 300_000L;
    clock.set(midWindowMs);
    Decision stillDenied = guard.checkRegisterAllowed(attackerIp, midWindowMs);
    assertTrue(!stillDenied.allowed(), "10 分钟窗口半程时仍应处于限流态");
    assertTrue(stillDenied.retryAfterMs() > 0L, "半程限流 retryAfterMs 应为正数");

    long afterWindowMs = firstAllowedMs + 600_001L;
    clock.set(afterWindowMs);
    assertTrue(guard.checkRegisterAllowed(attackerIp, afterWindowMs).allowed(), "窗口过期后应恢复放行");
    assertTrue(guard.recordRegisterSuccess(attackerIp, afterWindowMs).allowed(), "恢复后可记录新成功注册");

    // 6) 有界 Map 淘汰验证：大量不同源 IP 注册成功时，registerWindows 严格受 maxTrackedKeys 约束
    Config tinyCfg = new Config(5, 15, 300_000L, 15_000L, 120_000L, 5, 600_000L, 4, 16);
    L053_LoginThrottleAndPoolGuard boundedGuard =
        new L053_LoginThrottleAndPoolGuard(tinyCfg, clock::get);
    for (int i = 0; i < 64; i++) {
      long now = clock.addAndGet(5L);
      assertTrue(boundedGuard.recordRegisterSuccess("10.99.0." + i, now).allowed(), "新 IP 首次注册应放行");
    }
    assertTrue(
        boundedGuard.trackedRegisterIpCount() <= 16,
        "注册成功跟踪表必须受 maxTrackedKeys(16) 有界淘汰约束，实际=" + boundedGuard.trackedRegisterIpCount());

    System.out.printf(
        "[PASS] 5/6 注册成功频控与 4096 池防耗尽: allowed=%d, blocked429=%d, pool=%d/%d, boundedIps=%d/16%n",
        allowedCount,
        throttled429Count,
        guardedSessions.size(),
        LAUNCHER_GLOBAL_POOL_LIMIT,
        boundedGuard.trackedRegisterIpCount());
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
                      long now = clock.get();
                      if (guard.checkRegisterAllowed(ip, now).allowed()) {
                        guard.recordRegisterSuccess(ip, now);
                      }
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
        "[PASS] 6/6 高基数并发内存界压测: accounts=%d/%d, ips=%d/%d, registerIps=%d/%d, errors=0%n",
        guard.trackedAccountCount(),
        maxTracked,
        guard.trackedIpCount(),
        maxTracked,
        guard.trackedRegisterIpCount(),
        maxTracked);
  }

  private static String simulateSingleActiveIssueSession(
      ConcurrentMap<String, SimulatedCredential> sessions,
      ConcurrentMap<String, String> accountSessions,
      String account,
      long ttlMs,
      long now) {
    String canonical = L053_LoginThrottleAndPoolGuard.normalizeAccount(account);
    String previousToken = accountSessions.remove(canonical);
    if (previousToken != null) {
      sessions.remove(previousToken);
    }
    sessions.entrySet().removeIf(entry -> entry.getValue().expires() < now);
    accountSessions.entrySet().removeIf(entry -> !sessions.containsKey(entry.getValue()));
    if (sessions.size() >= LAUNCHER_GLOBAL_POOL_LIMIT) {
      throw new IllegalArgumentException("登录请求过多，请稍后重试");
    }
    byte[] buffer = new byte[32];
    RANDOM.nextBytes(buffer);
    String token = HexFormat.of().formatHex(buffer);
    sessions.put(token, new SimulatedCredential(account, now + ttlMs));
    accountSessions.put(canonical, token);
    return token;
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
