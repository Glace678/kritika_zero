// 【模块职责】L053 饱和淘汰绕过与分布式源 IP 轮换实弹靶场测试，复现基线缺陷并验证锁定保护限流胶囊。
// 【上游入口与下游输出】独立 main 入口运行；直接调用真实 LoginRateLimiter、LauncherApi 与 L053_LockoutPreservingLimiterGuard 输出 5 组断言报告。
// 【线程模型与不变量】前四组用例使用确定性虚拟时钟，第五组含跨 IP 轮换拦截与 8 线程并发压测，断言 0 异常、0 锁丢失、0 容量越界。
// 【安全修改指南（供人类与轻量 AI 阅读）】使用 JDK 21 javac 编译后运行，全部 5/5 组断言通过时退出码为 0。
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.redteam.guards.L053_LockoutPreservingLimiterGuard;
import org.jfzr.redteam.guards.L053_LockoutPreservingLimiterGuard.Config;
import org.jfzr.redteam.guards.L053_LockoutPreservingLimiterGuard.Decision;
import org.jfzr.redteam.guards.L053_LockoutPreservingLimiterGuard.WriteOutcome;
import org.jfzr.session.LoginRateLimiter;

public final class L053_LockoutEvictionBypassFuzzTest {
  public static void main(String[] args) throws Exception {
    System.out.println("=== L053 锁定保护限流与饱和淘汰实弹靶场开始 ===");
    testGatewayBaselineEvictsActiveLockout();
    testLauncherBaselineEvictionAndIpRotationBypass();
    testGuardPreservesLockoutUnderSaturationFlood();
    testGuardRejectsNewUnlockedWhenTableFullOfLocks();
    testGuardBlocksDistributedIpRotationAndConcurrentStress();
    System.out.println("=== L053 锁定保护限流实弹靶场全部断言通过 (5/5) ===");
  }

  private static void testGatewayBaselineEvictsActiveLockout() {
    AtomicLong clock = new AtomicLong(1_000_000L);
    LoginRateLimiter limiter = new LoginRateLimiter(5, 30, 60_000L, 60_000L, 8, clock::get);

    for (int i = 0; i < 5; i++) {
      limiter.recordFailure("victim", "198.51.100.1");
    }
    String lockedReason = limiter.checkLockout("victim", "198.51.100.2");
    assertEquals("account temporarily locked", lockedReason, "基线触发 5 次失败后 victim 应处于锁定态");

    for (int i = 0; i < 8; i++) {
      clock.addAndGet(10L);
      limiter.recordFailure("dummy_acc_" + i, "198.51.100." + (10 + i));
    }
    String afterFlood = limiter.checkLockout("victim", "198.51.100.2");
    assertTrue(
        afterFlood == null,
        "基线复现失败: 期望 LoginRateLimiter.evictIfNeeded 驱逐 victim 活跃锁定返回 null，实际=" + afterFlood);

    System.out.println(
        "[PASS] 1/5 网关基线复现: LoginRateLimiter(maxEntries=8) 刷入 8 个虚拟账号后 victim 活跃锁定被驱逐为 null");
  }

  private static void testLauncherBaselineEvictionAndIpRotationBypass() throws Exception {
    Path tempDir = Files.createTempDirectory("l053-launcher-baseline-");
    Path dbPath = tempDir.resolve("launcher_baseline.db");
    Path keyPath = tempDir.resolve("launcher.key");
    Files.writeString(keyPath, "l053-test-control-secret-key-0123456789abcdef0123456789");

    String prevKeyProp = System.getProperty("jfzr.launcher.key");
    String prevPortProp = System.getProperty("jfzr.launcher.port");
    System.setProperty("jfzr.launcher.key", keyPath.toString());
    System.setProperty("jfzr.launcher.port", "0");

    AtomicLong clock = new AtomicLong(2_000_000L);
    try (Database db = new Database(dbPath.toString());
        LauncherApi api = new LauncherApi(db, clock::get)) {
      // (a) 饱和淘汰复现：198.51.100.1 触发 victim 5 次失败进入退避锁定，再用 4096 个虚拟账号挤出
      for (int i = 0; i < LauncherApi.ACCOUNT_FAILURE_THRESHOLD; i++) {
        api.recordAuthFailure("198.51.100.1", "victim");
      }
      long initialRetry = api.checkRateLimitSeconds("198.51.100.1", "victim");
      assertTrue(initialRetry > 0L, "启动器基线触发 5 次失败后应进入退避锁定");

      for (int i = 0; i < LauncherApi.MAX_BACKOFF_ENTRIES; i++) {
        api.recordAuthFailure("203.0.113.200", "dummy_launcher_" + i);
      }
      long afterEvictRetry = api.checkRateLimitSeconds("198.51.100.1", "victim");
      assertEquals(
          0L,
          afterEvictRetry,
          "启动器基线复现失败: BackoffTable 刷满 4096 项后 victim 活跃退避应被按插入序驱逐归零");

      // (b) 分布式源 IP 轮换绕过复现：10 个不同源 IP 对同一 victim 账号各获 5 次无退避尝试
      int totalUnthrottledAttempts = 0;
      for (int ipIdx = 1; ipIdx <= 10; ipIdx++) {
        String ip = "198.51.100." + ipIdx;
        int perIpAttempts = 0;
        for (int attempt = 0; attempt < 5; attempt++) {
          long retry = api.checkRateLimitSeconds(ip, "rotation_victim");
          assertEquals(0L, retry, "新源 IP " + ip + " 第 " + (attempt + 1) + " 次尝试应未被退避");
          api.recordAuthFailure(ip, "rotation_victim");
          perIpAttempts++;
          totalUnthrottledAttempts++;
        }
        assertEquals(5, perIpAttempts, "每个新源 IP 在基线启动器均可获得 5 次尝试");
        assertTrue(
            api.checkRateLimitSeconds(ip, "rotation_victim") > 0L,
            "单 IP 满 5 次后仅锁定该 IP+账号组合");
      }
      assertEquals(50, totalUnthrottledAttempts, "10 个轮换源 IP 累计应绕过并获得 50 次无退避尝试");
    } finally {
      restoreProperty("jfzr.launcher.key", prevKeyProp);
      restoreProperty("jfzr.launcher.port", prevPortProp);
      deleteRecursively(tempDir);
    }

    System.out.println(
        "[PASS] 2/5 启动器基线复现: LauncherApi.BackoffTable 4096 饱和驱逐活跃锁定 + 10 源 IP 轮换获 50 次无退避尝试");
  }

  private static void testGuardPreservesLockoutUnderSaturationFlood() {
    AtomicLong clock = new AtomicLong(3_000_000L);
    Config cfg = Config.gatewayDefaults().withMaxEntries(8);
    L053_LockoutPreservingLimiterGuard guard = new L053_LockoutPreservingLimiterGuard(cfg, clock::get);

    for (int i = 0; i < 5; i++) {
      guard.recordFailure("Victim", "[::ffff:198.51.100.1]");
    }
    Decision locked = guard.checkAllowed("victim", "198.51.100.1");
    assertTrue(!locked.allowed(), "victim 触发 5 次失败后应被胶囊锁定");
    assertEquals(60_000L, locked.retryAfterMs(), "网关默认首次锁定窗口应为 60000ms");

    for (int i = 0; i < 200; i++) {
      clock.addAndGet(50L);
      guard.recordFailure("flood_dummy_" + i, "203.0.113." + (i % 250 + 1));
      Decision victimCheck = guard.checkAllowed("VICTIM", "198.51.100.99");
      assertTrue(!victimCheck.allowed(), "第 " + (i + 1) + " 个虚拟账号刷表后 victim 仍必须保持锁定");
      assertTrue(guard.trackedGlobalAccountCount() <= 8, "全局账号表大小必须严格 <= 8");
      assertTrue(guard.trackedIpAccountCount() <= 8, "IP+账号表大小必须严格 <= 8");
      assertTrue(guard.trackedIpCount() <= 8, "IP 表大小必须严格 <= 8");
    }

    // 验证合法登录成功清理：清除账号表与 IP+账号表，但不清除 IP 表
    guard.recordFailure("legit_user", "198.51.100.77");
    assertTrue(guard.trackedIpCount() <= 8, "写入合法账号后 IP 表仍受容量约束");
    guard.recordSuccess("legit_user", "198.51.100.77");
    assertTrue(guard.checkAllowed("legit_user", "198.51.100.77").allowed(), "成功登录后账号状态应清零放行");

    System.out.println(
        "[PASS] 3/5 胶囊饱和淘汰保护: maxEntries=8 下灌入 200 虚拟账号，victim 全程保持锁定且三表均 <= 8");
  }

  private static void testGuardRejectsNewUnlockedWhenTableFullOfLocks() {
    AtomicLong clock = new AtomicLong(4_000_000L);
    Config cfg = Config.launcherDefaults().withMaxEntries(8);
    L053_LockoutPreservingLimiterGuard guard = new L053_LockoutPreservingLimiterGuard(cfg, clock::get);

    // 1) 将 8 个不同账号全部触发活跃锁定占满整表
    for (int accIdx = 0; accIdx < 8; accIdx++) {
      String account = "locked_user_" + accIdx;
      String ip = "198.51.100." + (accIdx + 1);
      for (int attempt = 0; attempt < 5; attempt++) {
        guard.recordFailure(account, ip);
      }
      assertTrue(!guard.checkAllowed(account, ip).allowed(), account + " 必须处于活跃锁定态");
    }
    assertEquals(8, guard.trackedGlobalAccountCount(), "全局账号表应恰好被 8 个活跃锁定占满");
    assertEquals(8, guard.trackedIpAccountCount(), "IP+账号表应恰好被 8 个活跃锁定占满");

    // 2) 注入第 9 个新未锁账号失败：绝不驱逐任何活跃锁定，拒写新未锁项且表大小恒为 8
    Decision saturated = guard.recordFailure("fresh_unlocked_9", "198.51.100.99");
    assertTrue(!saturated.allowed(), "全锁满容时第 9 个新未锁项应返回饱和降级拒写");
    assertEquals(
        WriteOutcome.REJECTED_TABLE_SATURATED_WITH_LOCKS,
        saturated.writeOutcome(),
        "写结果必须为 REJECTED_TABLE_SATURATED_WITH_LOCKS");
    assertEquals(
        L053_LockoutPreservingLimiterGuard.DEFAULT_SATURATED_RETRY_AFTER_MS,
        saturated.retryAfterMs(),
        "饱和降级应返回默认短退避 1000ms");
    assertEquals(8, guard.trackedGlobalAccountCount(), "拒写后全局账号表大小必须恒为 8");
    assertEquals(8, guard.trackedIpAccountCount(), "拒写后 IP+账号表大小必须恒为 8");

    for (int accIdx = 0; accIdx < 8; accIdx++) {
      String account = "locked_user_" + accIdx;
      assertTrue(
          !guard.checkAllowed(account, "203.0.113.200").allowed(),
          "全锁满容拒写后已有活跃锁定 " + account + " 必须 100% 保留");
    }

    // 3) 时钟推进使 2000ms 锁定过期后，新条目恢复正常写入
    clock.addAndGet(2_001L);
    Decision recovered = guard.recordFailure("fresh_unlocked_9", "198.51.100.99");
    assertTrue(recovered.allowed(), "锁定过期后第 9 个新账号首次失败应恢复正常写入");
    assertEquals(WriteOutcome.INSERTED, recovered.writeOutcome(), "锁定过期后应成功插入新条目");
    assertTrue(guard.trackedGlobalAccountCount() <= 8, "恢复写入后表大小仍严格 <= 8");

    System.out.println(
        "[PASS] 4/5 全锁满容拒写边界: 8/8 活跃锁定 100% 保留，第 9 项返回 REJECTED_TABLE_SATURATED_WITH_LOCKS，过期后恢复写入");
  }

  private static void testGuardBlocksDistributedIpRotationAndConcurrentStress() throws Exception {
    AtomicLong clock = new AtomicLong(5_000_000L);
    L053_LockoutPreservingLimiterGuard launcherGuard =
        L053_LockoutPreservingLimiterGuard.forLauncherDefaults(clock::get);

    // 1) 10 个不同源 IP 轮换攻击同一 victim 账号：累计第 5 次即触发全局账号锁定，后续新 IP 第 1 次即被拦截
    int allowedBeforeLock = 0;
    int blockedAfterLock = 0;
    for (int ipIdx = 1; ipIdx <= 10; ipIdx++) {
      String ip = "198.51.100." + ipIdx;
      Decision preCheck = launcherGuard.checkAllowed("victim", ip);
      if (!preCheck.allowed()) {
        assertEquals(
            "global_account_locked", preCheck.reason(), "跨 IP 轮换拦截原因必须为 global_account_locked");
        assertTrue(preCheck.retryAfterMs() > 0L, "跨 IP 拦截必须返回正数 retryAfterMs");
        blockedAfterLock++;
        continue;
      }
      allowedBeforeLock++;
      Decision postFail = launcherGuard.recordFailure("victim", ip);
      if (allowedBeforeLock == 5) {
        assertTrue(!postFail.allowed(), "累计第 5 次跨 IP 失败应立即触发全局账号锁定");
        assertEquals("global_account_locked", postFail.reason(), "第 5 次跨 IP 锁定原因应为 global_account_locked");
      }
    }
    assertEquals(5, allowedBeforeLock, "跨 10 个源 IP 轮换时最多仅放行 5 次失败");
    assertEquals(5, blockedAfterLock, "后续 5 个新源 IP 第 1 次尝试即应全部被全局账号锁定拦截");

    // 2) 验证 recordSuccess 不清除 ipTable（避免单账号成功登录解锁恶意共享 IP）
    for (int i = 0; i < 15; i++) {
      launcherGuard.recordFailure("spray_" + i, "203.0.113.55");
    }
    assertEquals(
        "ip_locked",
        launcherGuard.checkAllowed("any_user", "203.0.113.55").reason(),
        "恶意共享 IP 满 15 次应被锁定");
    launcherGuard.recordSuccess("spray_0", "203.0.113.55");
    assertEquals(
        "ip_locked",
        launcherGuard.checkAllowed("spray_0", "203.0.113.55").reason(),
        "单账号登录成功不得解锁恶意共享 IP");

    // 3) 8 线程并发混合刷表与查询压测：0 异常、0 锁定丢失、0 容量越界
    int maxEntries = 32;
    AtomicLong stressClock = new AtomicLong(6_000_000L);
    Config stressCfg = Config.gatewayDefaults().withMaxEntries(maxEntries);
    L053_LockoutPreservingLimiterGuard stressGuard =
        new L053_LockoutPreservingLimiterGuard(stressCfg, stressClock::get);

    String[] protectedVictims = {"vip_locked_0", "vip_locked_1", "vip_locked_2", "vip_locked_3"};
    for (int i = 0; i < protectedVictims.length; i++) {
      for (int attempt = 0; attempt < 5; attempt++) {
        stressGuard.recordFailure(protectedVictims[i], "198.51.100." + (50 + i));
      }
    }

    int threads = 8;
    int opsPerThread = 500;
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
                    String dummyAcc = "stress_" + tid + "_" + rnd.nextInt(2_000);
                    String dummyIp = "10." + tid + "." + rnd.nextInt(256) + "." + rnd.nextInt(256);
                    stressGuard.checkAllowed(dummyAcc, dummyIp);
                    stressGuard.recordFailure(dummyAcc, dummyIp);
                    if ((i & 15) == 0) {
                      stressGuard.recordSuccess(dummyAcc, dummyIp);
                    }
                    String target = protectedVictims[i % protectedVictims.length];
                    if (stressGuard.checkAllowed(target, "198.51.100.250").allowed()) {
                      errors.incrementAndGet();
                    }
                    if (stressGuard.trackedGlobalAccountCount() > maxEntries
                        || stressGuard.trackedIpAccountCount() > maxEntries
                        || stressGuard.trackedIpCount() > maxEntries) {
                      errors.incrementAndGet();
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

    assertEquals(0, errors.get(), "8 线程并发压测期间不得出现任何异常、锁定丢失或容量越界");
    for (String victim : protectedVictims) {
      assertTrue(!stressGuard.checkAllowed(victim, "198.51.100.250").allowed(), victim + " 压测后仍必须保持锁定");
    }
    assertTrue(stressGuard.trackedGlobalAccountCount() <= maxEntries, "压测后全局账号表 <= " + maxEntries);
    assertTrue(stressGuard.trackedIpAccountCount() <= maxEntries, "压测后 IP+账号表 <= " + maxEntries);
    assertTrue(stressGuard.trackedIpCount() <= maxEntries, "压测后 IP 表 <= " + maxEntries);

    System.out.printf(
        "[PASS] 5/5 分布式 IP 轮换拦截 + 8 线程并发压测: rotationAllowed=%d, rotationBlocked=%d, "
            + "global=%d/%d, ipAcc=%d/%d, ip=%d/%d, errors=0%n",
        allowedBeforeLock,
        blockedAfterLock,
        stressGuard.trackedGlobalAccountCount(),
        maxEntries,
        stressGuard.trackedIpAccountCount(),
        maxEntries,
        stressGuard.trackedIpCount(),
        maxEntries);
  }

  private static void restoreProperty(String key, String previousValue) {
    if (previousValue == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previousValue);
    }
  }

  private static void deleteRecursively(Path dir) {
    try (var stream = Files.walk(dir)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    } catch (Exception cleanupFailure) {
      System.err.println("[WARN] 清理临时目录失败: " + dir + " -> " + cleanupFailure.getMessage());
    }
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
    if (!Objects.equals(expected, actual)) {
      throw new AssertionError(
          "ASSERTION FAILED: " + message + " (expected=" + expected + ", actual=" + actual + ")");
    }
  }
}
