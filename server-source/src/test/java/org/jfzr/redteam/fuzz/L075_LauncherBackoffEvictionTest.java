// 【职责】复现 LauncherApi 4096 噪声驱逐与 127.0.0.2 回环轮换绕过，并验证 L075_LauncherBackoffEvictionGuard 100% 拦截。
// 【上下游】基线对照调用 LauncherApi 公开限流接口（临时 SQLite + 随机端口），防线验证直接覆盖 L075_LauncherBackoffEvictionGuard。
// 【线程/不变量】单进程确定性时钟执行，无外部网络依赖；所有临时文件与 LauncherApi 资源在 finally 块彻底回收。
// 【验证入口】javac --release 21 编译后通过 java -ea 运行 org.jfzr.redteam.fuzz.L075_LauncherBackoffEvictionTest。
package org.jfzr.redteam.fuzz;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.launcher.LauncherApi;
import org.jfzr.redteam.guards.L075_LauncherBackoffEvictionGuard;
import org.jfzr.redteam.guards.L075_LauncherBackoffEvictionGuard.ProtectedBackoffTable;

public final class L075_LauncherBackoffEvictionTest {
  private static final int NOISE_INJECTION_COUNT = 4_096;
  private static int assertions;

  private L075_LauncherBackoffEvictionTest() {}

  public static void main(String[] args) throws Exception {
    testBaselineLauncherApiBypassesReproduced();
    testLoopbackNormalization();
    testLoopbackRotationBlocked();
    testPureLoginBucketCrossIpBlocked();
    testNoiseFloodCannotEvictActiveLock();
    testEvictionPriorityExpiredThenLowestUnlocked();
    testFullActiveLocksRefuseOverwriteAndStayBounded();
    System.out.println("L075_LauncherBackoffEvictionTest PASS: assertions=" + assertions);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("断言失败: " + message);
    }
    assertions++;
  }

  private static void testBaselineLauncherApiBypassesReproduced() throws Exception {
    Path tempDir = Files.createTempDirectory("l075-backoff-baseline-");
    Path keyFile = tempDir.resolve("launcher.key");
    Path dbFile = tempDir.resolve("launcher.db");
    String prevKey = System.getProperty("jfzr.launcher.key");
    String prevPort = System.getProperty("jfzr.launcher.port");
    Files.writeString(
        keyFile, "0123456789abcdef0123456789abcdef0123456789abcdef", StandardCharsets.UTF_8);
    System.setProperty("jfzr.launcher.key", keyFile.toString());
    System.setProperty("jfzr.launcher.port", "0");
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    try (Database db = new Database(dbFile.toString());
        LauncherApi baseline = new LauncherApi(db, clockMs::get)) {
      for (int i = 0; i < 10; i++) {
        baseline.recordAuthFailure("127.0.0.1", "victim");
      }
      long lockedBefore = baseline.checkRateLimitSeconds("127.0.0.1", "victim");
      long loopbackAltBefore = baseline.checkRateLimitSeconds("127.0.0.2", "victim");
      check(lockedBefore == 60L, "基线 127.0.0.1|victim 10 次失败后应锁定 60s，实际=" + lockedBefore);
      check(
          loopbackAltBefore == 0L,
          "基线缺陷复现：换用 127.0.0.2 绕过应返回 0s，实际=" + loopbackAltBefore);

      for (int i = 0; i < NOISE_INJECTION_COUNT; i++) {
        String fakeIp = "10.0." + ((i >> 8) & 255) + "." + (i & 255);
        baseline.recordAuthFailure(fakeIp, "noise_" + i);
      }
      long lockedAfterNoise = baseline.checkRateLimitSeconds("127.0.0.1", "victim");
      check(
          lockedAfterNoise == 0L,
          "基线缺陷复现：注入 4096 噪声后原 60s 锁定被 FIFO 挤出归零，实际=" + lockedAfterNoise);
    } finally {
      restoreProperty("jfzr.launcher.key", prevKey);
      restoreProperty("jfzr.launcher.port", prevPort);
      Files.deleteIfExists(keyFile);
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(tempDir);
    }
  }

  private static void testLoopbackNormalization() throws Exception {
    check(
        "loopback".equals(L075_LauncherBackoffEvictionGuard.normalizeIp("127.0.0.1")),
        "127.0.0.1 应归并为 loopback");
    check(
        "loopback".equals(L075_LauncherBackoffEvictionGuard.normalizeIp("127.0.0.2")),
        "127.0.0.2 应归并为 loopback");
    check(
        "loopback".equals(L075_LauncherBackoffEvictionGuard.normalizeIp("127.255.255.254")),
        "127.255.255.254 应归并为 loopback");
    check(
        "loopback".equals(L075_LauncherBackoffEvictionGuard.normalizeIp("::1")),
        "::1 应归并为 loopback");
    check(
        "loopback".equals(L075_LauncherBackoffEvictionGuard.normalizeIp("[::1]")),
        "[::1] 应归并为 loopback");
    check(
        "loopback".equals(L075_LauncherBackoffEvictionGuard.normalizeIp("0:0:0:0:0:0:0:1")),
        "完整 IPv6 回环地址应归并为 loopback");
    check(
        "loopback".equals(L075_LauncherBackoffEvictionGuard.normalizeIp("::ffff:127.0.0.2")),
        "IPv4-mapped IPv6 回环地址应归并为 loopback");
    check(
        "loopback".equals(L075_LauncherBackoffEvictionGuard.normalizeIp("localhost")),
        "localhost 应归并为 loopback");
    check(
        "loopback"
            .equals(
                L075_LauncherBackoffEvictionGuard.normalizeRemoteAddress(
                    new InetSocketAddress(InetAddress.getByName("127.0.9.9"), 12345))),
        "InetSocketAddress(127.0.9.9) 应归并为 loopback");
    check(
        "192.0.2.1".equals(L075_LauncherBackoffEvictionGuard.normalizeIp("192.0.2.1")),
        "非回环 IPv4 应保持独立地址");
    check(
        "unknown".equals(L075_LauncherBackoffEvictionGuard.normalizeIp((String) null)),
        "null 地址应归并为 unknown");
    check(
        "unknown".equals(L075_LauncherBackoffEvictionGuard.normalizeIp("   ")),
        "空白地址应归并为 unknown");
  }

  private static void testLoopbackRotationBlocked() {
    AtomicLong clockMs = new AtomicLong(2_000_000L);
    L075_LauncherBackoffEvictionGuard guard = new L075_LauncherBackoffEvictionGuard(clockMs::get);
    for (int i = 0; i < 10; i++) {
      guard.recordAuthFailure("127.0.0.1", "victim");
    }
    check(
        guard.checkRateLimitSeconds("127.0.0.1", "victim") == 60L,
        "127.0.0.1|victim 10 次失败后应返回 60s");
    check(
        guard.checkRateLimitSeconds("127.0.0.2", "victim") == 60L,
        "换用 127.0.0.2 访问同账号仍应返回 60s");
    check(
        guard.checkRateLimitSeconds("::1", "VICTIM") == 60L,
        "换用 ::1 与大写账号仍应返回 60s");

    // 验证 IP 维度回环归并：127.0.0.1 跨 20 个不同账号喷洒后锁定 60s，127.0.0.2 访问新账号同样 60s。
    guard.clearAll();
    for (int i = 0; i < 20; i++) {
      guard.recordAuthFailure("127.0.0.1", "spray_" + i);
    }
    check(
        guard.checkRateLimitSeconds("127.0.0.1", "brand_new_user") == 60L,
        "127.0.0.1 IP 维度 20 次失败后应锁定 60s");
    check(
        guard.checkRateLimitSeconds("127.0.0.2", "brand_new_user") == 60L,
        "127.0.0.2 同回环源访问新账号仍应返回 60s");
  }

  private static void testPureLoginBucketCrossIpBlocked() {
    AtomicLong clockMs = new AtomicLong(3_000_000L);
    L075_LauncherBackoffEvictionGuard guard = new L075_LauncherBackoffEvictionGuard(clockMs::get);
    for (int i = 0; i < 10; i++) {
      guard.recordAuthFailure("198.51.100." + (i + 1), "victim");
    }
    check(
        guard.checkRateLimitSeconds("203.0.113.77", "victim") == 60L,
        "跨不同公网 IP 爆破同一账号时纯 login 桶应返回 60s");
    check(
        guard.checkRateLimitSeconds("203.0.113.77", "other_user") == 0L,
        "纯 login 桶不应误伤无关账号");

    guard.clearAccountFailure("203.0.113.77", "victim");
    check(
        guard.checkRateLimitSeconds("203.0.113.77", "victim") == 0L,
        "clearAccountFailure 应同时清理纯 login 维度退避桶");
  }

  private static void testNoiseFloodCannotEvictActiveLock() {
    AtomicLong clockMs = new AtomicLong(4_000_000L);
    L075_LauncherBackoffEvictionGuard guard = new L075_LauncherBackoffEvictionGuard(clockMs::get);
    for (int i = 0; i < 10; i++) {
      guard.recordAuthFailure("127.0.0.1", "victim");
    }
    check(
        guard.checkRateLimitSeconds("127.0.0.1", "victim") == 60L,
        "噪声注入前 127.0.0.1|victim 应锁定 60s");

    for (int i = 0; i < NOISE_INJECTION_COUNT + 512; i++) {
      String fakeIp = "10." + ((i >> 16) & 255) + "." + ((i >> 8) & 255) + "." + (i & 255);
      guard.recordAuthFailure(fakeIp, "noise_" + i);
      check(
          guard.ipBackoffSize() <= L075_LauncherBackoffEvictionGuard.MAX_BACKOFF_ENTRIES,
          "ipBackoffSize 不得超过 4096");
      check(
          guard.accountBackoffSize() <= L075_LauncherBackoffEvictionGuard.MAX_BACKOFF_ENTRIES,
          "accountBackoffSize 不得超过 4096");
      check(
          guard.pureLoginBackoffSize() <= L075_LauncherBackoffEvictionGuard.MAX_BACKOFF_ENTRIES,
          "pureLoginBackoffSize 不得超过 4096");
    }

    check(
        guard.checkRateLimitSeconds("127.0.0.1", "victim") == 60L,
        "注入 4608 条噪声后 127.0.0.1|victim 仍必须保持 60s 锁定");
    check(
        guard.checkRateLimitSeconds("127.0.0.2", "victim") == 60L,
        "注入 4608 条噪声后 127.0.0.2|victim 仍必须保持 60s 锁定");
    check(
        guard.checkRateLimitSeconds("198.51.100.99", "victim") == 60L,
        "注入 4608 条噪声后纯 login 桶 victim 仍必须保持 60s 锁定");
  }

  private static void testEvictionPriorityExpiredThenLowestUnlocked() {
    ProtectedBackoffTable table = new ProtectedBackoffTable(3, 5);
    long t0 = 5_000_000L;
    table.recordFailure("expired_key", t0);
    long t1 = t0 + L075_LauncherBackoffEvictionGuard.BACKOFF_IDLE_TTL_MS + 1_000L;
    // higher_unlocked: 3 failures (unlocked), lowest_unlocked: 1 failure (unlocked)
    for (int i = 0; i < 3; i++) {
      table.recordFailure("higher_unlocked", t1);
    }
    table.recordFailure("lowest_unlocked", t1 + 10L);
    check(table.size() == 3, "此时表满 3 项");

    // 插入第 4 项时，应优先清理 expired_key，不淘汰未过期的 unlocked 项。
    check(table.recordFailure("fresh_key", t1 + 20L), "清理过期项后应成功插入 fresh_key");
    check(table.size() == 3, "表大小应保持 3");

    // 再插入第 5 项时无过期项，应优先淘汰失败次数最少的 unlocked 项（lowest_unlocked，1 次失败）。
    // 先把 fresh_key 提升到 2 次失败，确保 lowest_unlocked 是唯一最少失败项。
    table.recordFailure("fresh_key", t1 + 30L);
    check(table.recordFailure("newcomer", t1 + 40L), "应淘汰失败次数最少的未锁定项并插入 newcomer");
    check(table.size() == 3, "表大小仍保持 3");

    // higher_unlocked 已有 3 次失败，再失败 2 次即达阈值 5 触发 2s 锁定，说明其未被错误淘汰。
    table.recordFailure("higher_unlocked", t1 + 50L);
    table.recordFailure("higher_unlocked", t1 + 60L);
    check(
        table.retryAfterSeconds("higher_unlocked", t1 + 60L) == 2L,
        "高失败未锁定项 higher_unlocked 应保留并在第 5 次失败时锁定 2s");
  }

  private static void testFullActiveLocksRefuseOverwriteAndStayBounded() {
    ProtectedBackoffTable table = new ProtectedBackoffTable(4, 2);
    long nowMs = 6_000_000L;
    for (int i = 0; i < 4; i++) {
      String key = "locked_" + i;
      table.recordFailure(key, nowMs);
      table.recordFailure(key, nowMs);
      check(table.retryAfterSeconds(key, nowMs) == 2L, key + " 应进入活跃锁定");
    }
    check(table.size() == 4 && table.activeLockCount(nowMs) == 4, "全表 4 项均为活跃锁定");

    boolean inserted = table.recordFailure("attacker_noise", nowMs);
    check(!inserted, "全表活跃锁定时必须拒绝写入新噪声项以保护既有活跃锁定");
    check(table.size() == 4, "拒绝写入后容量仍严格保持 4");
    for (int i = 0; i < 4; i++) {
      check(
          table.retryAfterSeconds("locked_" + i, nowMs) == 2L,
          "既有活跃锁定项 locked_" + i + " 不得被驱逐或覆盖");
    }

    // 推进时钟越过锁定与空闲 TTL 后，过期项可被正常清理并允许新项写入。
    long afterTtl = nowMs + L075_LauncherBackoffEvictionGuard.BACKOFF_IDLE_TTL_MS + 5_000L;
    check(table.recordFailure("after_ttl_key", afterTtl), "过期后应清理旧项并允许新写入");
    check(table.size() == 1, "清理全部过期项后表大小应为 1");
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }
}
