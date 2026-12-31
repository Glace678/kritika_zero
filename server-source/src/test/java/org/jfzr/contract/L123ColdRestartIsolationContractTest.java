// 【模块职责】固定 L123 冷重启静态泄漏复现基线，并验证子进程冷重启隔离夹具的 WAL 与状态一致性。
// 【上游入口与下游输出】独立 Java 21 契约测试入口，消费 L123IsolatedServerFixture 验证同 JVM 基线与 3 次子进程冷重启。
// 【线程模型与不变量】所有用例在临时目录与动态回环端口串行执行；零改动生产文件，结束后清理探针静态绑定与临时目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】生产修复 CAPTCHA_ISSUERS 解绑后需同步更新本哨兵基线断言；执行耗时须 <= 5s。

package org.jfzr.contract;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;

public final class L123ColdRestartIsolationContractTest {
  private static final String SENTINEL_ACCOUNT = "l123_cold_restart_sentinel";
  private static int assertions;

  private L123ColdRestartIsolationContractTest() {}

  public static void main(String[] args) throws Exception {
    long startNanos = System.nanoTime();
    testInProcessWalLeaseAndCaptchaRetentionBaseline();
    testSubprocessColdRestartIsolationAndCleanup();
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    System.out.println(
        "PASS L123ColdRestartIsolationContractTest ("
            + assertions
            + " assertions, elapsedMs="
            + elapsedMs
            + ")");
  }

  private static void testInProcessWalLeaseAndCaptchaRetentionBaseline() throws Exception {
    Map<?, ?> captchaIssuers = readStaticMap(FairPlayReportBridge.class, "CAPTCHA_ISSUERS");
    Map<?, ?> banSessions = readStaticMap(FairPlayBanStore.class, "SESSIONS");
    int baselineCaptcha = captchaIssuers.size();

    Database db1 = null;
    Database db2 = null;
    try (L123IsolatedServerFixture fixture = new L123IsolatedServerFixture()) {
      db1 = runInProcessCycleAndClose(fixture, "cycle1_hash", true);
      assertClosedDatabaseClean(db1, fixture.dbPath(), "同JVM第1次冷重启");
      int afterClose1 = captchaIssuers.size();
      check(
          afterClose1 == baselineCaptcha + 1 && captchaIssuers.containsKey(db1),
          "基线哨兵：第1次 close 后 CAPTCHA_ISSUERS 应强滞留 db1 (expected="
              + (baselineCaptcha + 1)
              + ", actual="
              + afterClose1
              + ")");

      db2 = runInProcessCycleAndClose(fixture, "cycle2_hash", false);
      assertClosedDatabaseClean(db2, fixture.dbPath(), "同JVM第2次冷重启");
      int afterClose2 = captchaIssuers.size();
      check(
          afterClose2 == baselineCaptcha + 2
              && captchaIssuers.containsKey(db1)
              && captchaIssuers.containsKey(db2),
          "基线哨兵：第2次 close 后 CAPTCHA_ISSUERS 应强滞留 db1+db2 (expected="
              + (baselineCaptcha + 2)
              + ", actual="
              + afterClose2
              + ")");
      boolean sessionsRetained = banSessions.containsKey(db1) && banSessions.containsKey(db2);
      check(sessionsRetained, "基线哨兵：CAPTCHA_ISSUERS 强引用击穿 FairPlayBanStore.SESSIONS 弱引用");
      System.out.println(
          "[L123-Baseline] CAPTCHA_ISSUERS: before="
              + baselineCaptcha
              + " -> afterClose1="
              + afterClose1
              + " -> afterClose2="
              + afterClose2
              + ", SESSIONS_retained="
              + sessionsRetained);
    } finally {
      unbindStaticProbeEntries(db1, db2);
    }
  }

  private static Database runInProcessCycleAndClose(
      L123IsolatedServerFixture fixture, String markerHash, boolean applySchema) throws Exception {
    L123IsolatedServerFixture.Ports ports = L123IsolatedServerFixture.allocateDistinctPorts();
    ServerConfig config =
        L123IsolatedServerFixture.buildConfig(ports, fixture.dbPath(), fixture.resourceRoot());
    GameContext context = L123IsolatedServerFixture.openContext(config, applySchema);
    Database db = context.database();
    try (GameContext managed = context) {
      new GameHandler(managed);
      upsertSentinelAccount(db, SENTINEL_ACCOUNT, markerHash);
      check(
          markerHash.equals(readSentinelAccountHash(db, SENTINEL_ACCOUNT)),
          "同JVM周期写入的持久化标记必须可立即读回: " + markerHash);
    }
    return db;
  }

  private static void testSubprocessColdRestartIsolationAndCleanup() throws Exception {
    int cycles = Math.max(2, Integer.getInteger("jfzr.l123.subprocessCycles", 2));
    Set<Long> seenPids = new HashSet<>();
    Path capturedWorkDir;
    L123IsolatedServerFixture fixture = new L123IsolatedServerFixture();
    capturedWorkDir = fixture.workDir();
    try (L123IsolatedServerFixture managed = fixture) {
      for (int cycle = 1; cycle <= cycles; cycle++) {
        String expectedBefore = cycle == 1 ? null : "relogin_state_v" + (cycle - 1);
        String nextMarker = "relogin_state_v" + cycle;
        verifyAndAdvancePersistedState(managed.dbPath(), expectedBefore, nextMarker);

        L123IsolatedServerFixture.SubprocessRun run = managed.startSubprocess();
        check(managed.hasActiveSubprocess(), "第" + cycle + "次启动后夹具必须跟踪活跃子进程");
        check(seenPids.add(run.pid()), "第" + cycle + "次冷重启子进程 PID 必须唯一: " + run.pid());
        check(
            L123IsolatedServerFixture.isPortAccepting(run.ports().wsPort())
                && L123IsolatedServerFixture.isPortAccepting(run.ports().gwPort())
                && L123IsolatedServerFixture.isPortAccepting(run.ports().gamePort()),
            "第" + cycle + "次冷重启三端口必须全部监听");

        L123IsolatedServerFixture.StopResult stop = managed.stopSubprocess();
        check(stop.exitCode() == 0, "第" + cycle + "次优雅停服退出码必须为 0");
        check(stop.walBytes() == 0L, "第" + cycle + "次停服后 WAL 必须为 0 字节");
        check(stop.stopReply().startsWith("OK " + run.pid()), "STOP 响应必须匹配子进程 PID");
      }
      verifyPersistedMarkerOnly(managed.dbPath(), "relogin_state_v" + cycles);
      check(seenPids.size() == cycles, "连续子进程冷重启应产生 " + cycles + " 个独立 JVM 进程");
    }
    check(!fixture.hasActiveSubprocess(), "close() 后不得残留活跃子进程");
    check(!Files.exists(capturedWorkDir), "close() 后临时目录必须彻底清理: " + capturedWorkDir);
  }

  private static void verifyAndAdvancePersistedState(
      Path dbPath, String expectedBefore, String nextMarker) throws Exception {
    boolean needSchema = expectedBefore == null;
    try (Database db = new Database(dbPath.toString())) {
      if (needSchema) {
        db.applySchema();
      }
      String actual = readSentinelAccountHash(db, SENTINEL_ACCOUNT);
      check(
          (expectedBefore == null && actual == null)
              || (expectedBefore != null && expectedBefore.equals(actual)),
          "冷重启前落盘 SQLite 状态不匹配: expected=" + expectedBefore + ", actual=" + actual);
      upsertSentinelAccount(db, SENTINEL_ACCOUNT, nextMarker);
    }
    check(L123IsolatedServerFixture.walBytes(dbPath) == 0L, "预置写入关闭后 WAL 必须归零");
  }

  private static void verifyPersistedMarkerOnly(Path dbPath, String expected) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      String actual = readSentinelAccountHash(db, SENTINEL_ACCOUNT);
      check(
          expected.equals(actual),
          "第3次冷重启停服后落盘 SQLite 状态不匹配: expected=" + expected + ", actual=" + actual);
    }
    check(L123IsolatedServerFixture.walBytes(dbPath) == 0L, "终态校验关闭后 WAL 必须归零");
  }

  private static void upsertSentinelAccount(Database db, String login, String passwordHash)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement(
                "INSERT INTO account(login, password_hash) VALUES(?, ?) "
                    + "ON CONFLICT(login) DO UPDATE SET password_hash = excluded.password_hash")) {
      stmt.setString(1, login);
      stmt.setString(2, passwordHash);
      stmt.executeUpdate();
    }
  }

  private static String readSentinelAccountHash(Database db, String login) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement stmt =
            conn.prepareStatement("SELECT password_hash FROM account WHERE login = ?")) {
      stmt.setString(1, login);
      try (ResultSet rs = stmt.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void assertClosedDatabaseClean(Database db, Path dbPath, String label)
      throws Exception {
    int[] leases = db.openLeaseCounts();
    check(
        leases.length == 3 && leases[0] == 0 && leases[1] == 0 && leases[2] == 0,
        label + " openLeaseCounts() 必须全为 0，实际=" + Arrays.toString(leases));
    long walSize = L123IsolatedServerFixture.walBytes(dbPath);
    check(walSize == 0L, label + " -wal 必须截断为 0 字节，实际=" + walSize);
  }

  private static void unbindStaticProbeEntries(Database... dbs) {
    for (Database db : dbs) {
      if (db != null) {
        FairPlayReportBridge.bindCaptchaIssuer(db, null);
        FairPlayBanStore.bindSessions(db, null);
      }
    }
  }

  private static Map<?, ?> readStaticMap(Class<?> owner, String fieldName) throws Exception {
    Field field = owner.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (Map<?, ?>) field.get(null);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }
}
