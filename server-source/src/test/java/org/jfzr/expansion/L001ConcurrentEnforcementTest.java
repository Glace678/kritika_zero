// 【模块职责】验证 L001 SecurityEnforcementCoordinator 的并发幂等封禁、预选角 IP 阻断、风险并桶与写库失败兜底。
// 【上游入口与下游输出】独立 main 入口在临时 SQLite 库运行；覆盖 16 线程并发 0xDCE6、预选角阻断与只读/关闭库兜底。
// 【线程模型与不变量】所有测试在独立临时目录执行并在 finally 清理连接与文件，不污染仓库目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿弱化断言；新增场景请保持独立临时库与确定性并发屏障。

package org.jfzr.expansion;

import io.netty.channel.embedded.EmbeddedChannel;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l001.SecurityEnforcementCoordinator;
import org.jfzr.expansion.l001.SecurityEnforcementCoordinator.EnforcementResult;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L001ConcurrentEnforcementTest {
  private static final class IpEmbeddedChannel extends EmbeddedChannel {
    private final SocketAddress remote;

    IpEmbeddedChannel(String ip, int port) {
      this.remote = new InetSocketAddress(ip, port);
    }

    @Override
    public SocketAddress remoteAddress() {
      return remote;
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l001-enforcement-test-");
    try {
      testConcurrent16ThreadsSameAccount(tempDir);
      testPreLoginNoAccountIpBlockAndRiskMerge(tempDir);
      testFailClosedOnReadOnlyAndClosedDatabase(tempDir);
      System.out.println("L001_CONCURRENT_ENFORCEMENT_TEST ALL PASSED");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  /**
   * 验收 1：16 线程/多连接并发触发同一账号 0xDCE6：
   * - p9_fairplay_bans 仅写入 1 条活跃封禁记录；
   * - 全部 16 条兄弟连接 100% isRevoked() == true 且通道关闭；
   * - 重启新开 Database 实例后 FairPlayBanStore.activeBan 仍返回活跃封禁。
   */
  private static void testConcurrent16ThreadsSameAccount(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("concurrent16.db");
    int concurrency = 16;
    String account = "CheaterZero";
    List<IpEmbeddedChannel> channels = new ArrayList<>(concurrency);
    List<Session> siblingSessions = new ArrayList<>(concurrency);
    SessionManager sessions = new SessionManager();

    try (Database db = new Database(dbPath.toString());
        SecurityEnforcementCoordinator coordinator =
            new SecurityEnforcementCoordinator(db, sessions)) {
      for (int i = 0; i < concurrency; i++) {
        IpEmbeddedChannel channel = new IpEmbeddedChannel("10.20.30." + (10 + i), 30000 + i);
        Session session = new Session(sessions.nextId(), channel, i % 2 == 0 ? Stage.GAME : Stage.GATEWAY);
        session.account(account);
        session.characterId(1001 + (i % 3));
        sessions.add(session);
        channels.add(channel);
        siblingSessions.add(session);
      }

      CountDownLatch ready = new CountDownLatch(concurrency);
      CountDownLatch start = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(concurrency);
      List<Future<EnforcementResult>> futures = new ArrayList<>(concurrency);
      try {
        for (int i = 0; i < concurrency; i++) {
          Session targetSession = siblingSessions.get(i);
          futures.add(
              pool.submit(
                  () -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                      throw new IllegalStateException("start barrier timeout");
                    }
                    return coordinator.handleBeingDebugged(targetSession, true);
                  }));
        }
        check(ready.await(5, TimeUnit.SECONDS), "all 16 worker threads ready");
        start.countDown();

        int newBanCount = 0;
        int dedupCount = 0;
        for (Future<EnforcementResult> future : futures) {
          EnforcementResult result = future.get(15, TimeUnit.SECONDS);
          check(result.enforced(), "every concurrent 0xDCE6 trigger enforced");
          check(!result.fallbackBlocked(), "healthy db should not hit fallback");
          check(result.banId() > 0L, "every result carries persisted banId");
          check(
              result.decision().grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
              "0xDCE6 produces AUTO_SUSPEND");
          if (result.deduplicated()) {
            dedupCount++;
          } else {
            newBanCount++;
          }
        }
        check(newBanCount == 1, "exactly 1 thread inserted new ban, got=" + newBanCount);
        check(dedupCount == concurrency - 1, "remaining 15 threads deduplicated, got=" + dedupCount);
      } finally {
        pool.shutdownNow();
      }

      long activeRows = countActiveBans(db);
      check(activeRows == 1L, "p9_fairplay_bans has exactly 1 active row, got=" + activeRows);

      for (int i = 0; i < concurrency; i++) {
        check(siblingSessions.get(i).isRevoked(), "sibling session #" + i + " isRevoked");
        check(!channels.get(i).isOpen(), "sibling channel #" + i + " is closed");
      }
    } finally {
      for (IpEmbeddedChannel ch : channels) {
        ch.finishAndReleaseAll();
      }
    }

    // 重启新开 Database 实例验证持久封禁仍然生效
    try (Database reopened = new Database(dbPath.toString())) {
      Map<String, Object> active = FairPlayBanStore.activeBan(reopened, account, 0L, "");
      check(active != null, "reopened Database still finds active ban");
      check("ACCOUNT".equals(active.get("target_type")), "persisted ban target_type is ACCOUNT");
      check(
          account.toLowerCase(java.util.Locale.ROOT).equals(active.get("target_value")),
          "persisted ban target_value matches normalized account");
    }
    System.out.println("PASS testConcurrent16ThreadsSameAccount");
  }

  /**
   * 验收 2：预选角无 account/characterId 会话触发 0xDCE6：
   * - 0 异常抛出且触发 IP 级阻断；
   * - 同 IP 兄弟连接被踢出；
   * - 同时验证预选角累计风险在绑定 account 后自动并入账号桶。
   */
  private static void testPreLoginNoAccountIpBlockAndRiskMerge(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("prelogin.db");
    SessionManager sessions = new SessionManager();
    IpEmbeddedChannel ch1 = new IpEmbeddedChannel("192.168.77.88", 41001);
    IpEmbeddedChannel ch2 = new IpEmbeddedChannel("192.168.77.88", 41002);
    IpEmbeddedChannel chMerge = new IpEmbeddedChannel("192.168.77.99", 41003);

    try (Database db = new Database(dbPath.toString());
        SecurityEnforcementCoordinator coordinator =
            new SecurityEnforcementCoordinator(db, sessions)) {
      Session preLogin = new Session(sessions.nextId(), ch1, Stage.GATEWAY);
      Session sameIpSibling = new Session(sessions.nextId(), ch2, Stage.GATEWAY);
      sessions.add(preLogin);
      sessions.add(sameIpSibling);

      check(
          "ip:192.168.77.88"
              .equals(SecurityEnforcementCoordinator.resolveCanonicalIdentity(preLogin, null)),
          "pre-login canonical identity resolves to ip:<addr>");

      EnforcementResult result = coordinator.handleBeingDebugged(preLogin, true);
      check(result.enforced(), "pre-login 0xDCE6 enforced without exception");
      check(!result.fallbackBlocked(), "healthy db IP ban persisted");
      check(result.banId() > 0L, "IP ban persisted with valid banId");
      check(preLogin.isRevoked(), "pre-login session revoked");
      check(!ch1.isOpen(), "pre-login channel closed");
      check(sameIpSibling.isRevoked(), "same-IP sibling session revoked");
      check(!ch2.isOpen(), "same-IP sibling channel closed");

      Map<String, Object> ipBan = FairPlayBanStore.activeBan(db, "", 0L, "::ffff:192.168.77.88");
      check(ipBan != null, "FairPlayBanStore.activeBan matches IPv4-mapped IPv6 form");
      check("IP".equals(ipBan.get("target_type")), "pre-login ban target_type is IP");

      // 验证预选角风险状态在绑定 account 后自动并入账号桶
      Session merging = new Session(sessions.nextId(), chMerge, Stage.GATEWAY);
      sessions.add(merging);
      Signal preSignal = new Signal(Signal.Kind.RATE, 55, 100, 10, false);
      EnforcementResult r1 = coordinator.recordAndEnforce(merging, preSignal, true);
      check(!r1.enforced(), "pre-login 55 score below quarantine");
      check(!merging.isRevoked(), "session not revoked below quarantine");

      // 绑定账号后再触发 35 分，若成功并桶则总分 >= 85 触发 QUARANTINE
      merging.account("MergedPlayer");
      Signal postSignal = new Signal(Signal.Kind.RATE, 35, 80, 10, false);
      EnforcementResult r2 = coordinator.recordAndEnforce(merging, postSignal, true);
      check(
          r2.decision().grade() == FairPlayEnforcementEngine.Grade.QUARANTINE
              || r2.decision().grade() == FairPlayEnforcementEngine.Grade.AUTO_SUSPEND,
          "merged pre-login + post-login risk reaches QUARANTINE, score=" + r2.decision().score());
      check(r2.enforced(), "merged account bucket triggers enforcement");
      check(merging.isRevoked(), "merged account session revoked");
    } finally {
      ch1.finishAndReleaseAll();
      ch2.finishAndReleaseAll();
      chMerge.finishAndReleaseAll();
    }
    System.out.println("PASS testPreLoginNoAccountIpBlockAndRiskMerge");
  }

  /**
   * 验收 3：注入只读/关闭数据库连接模拟写库异常：
   * - AUTO_SUSPEND 仍触发 session.revoke()、通道关闭与兄弟连接踢线；
   * - 临时黑名单拦截立即重连，绝不静默放行。
   */
  private static void testFailClosedOnReadOnlyAndClosedDatabase(Path tempDir) throws Exception {
    Path dbPath = tempDir.resolve("readonly.db");
    // 先创建表结构，确保只读库上的 activeBan SELECT 成功而 INSERT 失败
    try (Database initDb = new Database(dbPath.toString());
        Connection conn = initDb.open()) {
      FairPlayBanStore.ensureSchema(conn);
    }

    // 3A: 只读数据库（SELECT 正常，INSERT 抛 SQLITE_READONLY）
    SessionManager roSessions = new SessionManager();
    IpEmbeddedChannel roCh1 = new IpEmbeddedChannel("10.99.0.1", 50001);
    IpEmbeddedChannel roCh2 = new IpEmbeddedChannel("10.99.0.2", 50002);
    try (Database roDb = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA);
        SecurityEnforcementCoordinator coordinator =
            new SecurityEnforcementCoordinator(roDb, roSessions)) {
      Session s1 = new Session(roSessions.nextId(), roCh1, Stage.GAME);
      Session s2 = new Session(roSessions.nextId(), roCh2, Stage.GATEWAY);
      s1.account("ReadOnlyCheater");
      s2.account("ReadOnlyCheater");
      roSessions.add(s1);
      roSessions.add(s2);

      EnforcementResult res = coordinator.handleBeingDebugged(s1, true);
      check(res.enforced(), "read-only DB still enforces AUTO_SUSPEND");
      check(res.fallbackBlocked(), "read-only DB triggers fail-closed fallback");
      check(s1.isRevoked(), "read-only DB revokes triggering session");
      check(!roCh1.isOpen(), "read-only DB closes triggering channel");
      check(s2.isRevoked(), "read-only DB revokes sibling session");
      check(!roCh2.isOpen(), "read-only DB closes sibling channel");
      check(
          coordinator.isTemporarilyBlocked("readonlycheater", 0L, ""),
          "account immediately blocked in 30-min temp blocklist");
      check(
          coordinator.isTemporarilyBlocked("", 0L, "10.99.0.1"),
          "remote IP immediately blocked in 30-min temp blocklist");
      check(
          coordinator.isBlocked("ReadOnlyCheater", 0L, "10.99.0.1"),
          "isBlocked intercepts immediate reconnect on read-only DB");
    } finally {
      roCh1.finishAndReleaseAll();
      roCh2.finishAndReleaseAll();
    }

    // 3B: 已关闭数据库（activeBan 返回 STORE_UNAVAILABLE_BAN 哨兵）
    Path closedDbPath = tempDir.resolve("closed.db");
    Database closedDb = new Database(closedDbPath.toString());
    closedDb.close();
    SessionManager closedSessions = new SessionManager();
    IpEmbeddedChannel clCh = new IpEmbeddedChannel("10.99.1.5", 50003);
    try (SecurityEnforcementCoordinator coordinator =
        new SecurityEnforcementCoordinator(closedDb, closedSessions)) {
      Session s = new Session(closedSessions.nextId(), clCh, Stage.GAME);
      s.account("ClosedDbCheater");
      closedSessions.add(s);

      EnforcementResult res = coordinator.handleBeingDebugged(s, true);
      check(res.enforced(), "closed DB still enforces AUTO_SUSPEND");
      check(res.fallbackBlocked(), "closed DB triggers fail-closed fallback (not misread as dedup)");
      check(!res.deduplicated(), "STORE_UNAVAILABLE_BAN must not be misread as deduplicated ban");
      check(s.isRevoked(), "closed DB revokes session");
      check(!clCh.isOpen(), "closed DB closes channel");
      check(
          coordinator.isTemporarilyBlocked("ClosedDbCheater", 0L, ""),
          "closed DB records account in temp blocklist");
      check(
          coordinator.isTemporarilyBlocked("", 0L, "10.99.1.5"),
          "closed DB records IP in temp blocklist");
    } finally {
      clCh.finishAndReleaseAll();
    }
    System.out.println("PASS testFailClosedOnReadOnlyAndClosedDatabase");
  }

  private static long countActiveBans(Database db) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT COUNT(*) FROM p9_fairplay_bans WHERE active=1");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(java.util.Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // best-effort temp cleanup
                }
              });
    } catch (Exception ignored) {
      // best-effort temp cleanup
    }
  }
}
