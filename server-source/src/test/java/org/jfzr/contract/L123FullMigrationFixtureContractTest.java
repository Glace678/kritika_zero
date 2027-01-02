// 【模块职责】自检 L123FullMigrationServerFixture 的全量启动迁移、必需表守卫、静态表加载与子进程冷重启幂等性。
// 【上游入口与下游输出】独立 Java 21 契约测试入口，从仓库根目录与 server-source 目录均可零漂移运行。
// 【线程模型与不变量】所有用例独占临时目录与动态回环端口串行执行；验证 missingRequiredTables=0 且总耗时 <= 5s。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅测试层使用；改后于仓库根目录与 server-source 目录分别连跑 3 次。

package org.jfzr.contract;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayBanStore;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.game.GameContext;

public final class L123FullMigrationFixtureContractTest {
  private static final long MAX_COLD_CYCLE_MS = 5_000L;
  private static int assertions;

  private L123FullMigrationFixtureContractTest() {}

  public static void main(String[] args) throws Exception {
    long startNanos = System.nanoTime();
    testResourceMinimalDeterministicResolution();
    testFailFastGuardOnBareSchema();
    testInProcessFullMigrationAndSentinel();
    long coldCycleMs = testSubprocessColdStartStopAndRestart();
    long totalMs = (System.nanoTime() - startNanos) / 1_000_000L;
    System.out.println(
        "PASS L123FullMigrationFixtureContractTest"
            + " (assertions=" + assertions
            + ", missingRequiredTables=0"
            + ", coldCycleMs=" + coldCycleMs
            + ", totalMs=" + totalMs + ")");
  }

  private static void testResourceMinimalDeterministicResolution() {
    Path resolved = L123FullMigrationServerFixture.resolveRepositoryResourceMinimal();
    check(Files.isDirectory(resolved), "resource-minimal 必须是有效目录: " + resolved);
    check(
        Files.isRegularFile(resolved.resolve("Common/Database/DBList.xml")),
        "resource-minimal 必须包含 Common/Database/DBList.xml");
    check(
        Files.isRegularFile(resolved.resolve("Common/Script/Formula/ScoreFomula.lua")),
        "resource-minimal 必须包含 Common/Script/Formula/ScoreFomula.lua");
  }

  private static void testFailFastGuardOnBareSchema() throws Exception {
    Path tempDir = Files.createTempDirectory("l123-bare-guard-");
    Path bareDbPath = tempDir.resolve("bare.db");
    try (Database db = new Database(bareDbPath.toString(), SoloBalance.from(new Properties()))) {
      db.applySchema();
      List<String> missing = L123FullMigrationServerFixture.findMissingRequiredTables(db);
      check(
          missing.size() == L123FullMigrationServerFixture.REQUIRED_CORE_TABLES.size(),
          "仅 applySchema 应报告全部 9 张核心表缺失，实际=" + missing);
      boolean rejected = false;
      try {
        L123FullMigrationServerFixture.assertRequiredTablesPresent(db);
      } catch (IllegalStateException expected) {
        rejected = expected.getMessage().contains("missingRequiredTables=9");
      }
      check(rejected, "缺表守卫必须 fail-fast 抛出明确异常");
    } finally {
      cleanupTree(tempDir);
    }
  }

  private static void testInProcessFullMigrationAndSentinel() throws Exception {
    Database capturedDb = null;
    try (L123FullMigrationServerFixture fixture = new L123FullMigrationServerFixture()) {
      try (GameContext context = fixture.openContext()) {
        Database db = context.database();
        capturedDb = db;
        List<String> missing = L123FullMigrationServerFixture.findMissingRequiredTables(db);
        check(missing.isEmpty(), "全量迁移后缺表数必须为 0，实际=" + missing);
        L123FullMigrationServerFixture.assertRequiredTablesPresent(db);
        for (String staticTable : L123FullMigrationServerFixture.REQUIRED_STATIC_TABLES) {
          long count = queryRowCount(db, staticTable);
          check(count > 0L, "静态表必须可读且包含种子数据: " + staticTable + " rows=" + count);
        }
        L123InvariantSentinel.Report report = L123InvariantSentinel.assertAll(db);
        check(report.ok(), "哨兵巡检必须无违规");
        check(
            report.scannedTables() >= 6,
            "全量迁移后哨兵扫描表数必须大于存量 4 表，实际=" + report.scannedTables());
      }
    } finally {
      if (capturedDb != null) {
        FairPlayReportBridge.bindCaptchaIssuer(capturedDb, null);
        FairPlayBanStore.bindSessions(capturedDb, null);
      }
    }
  }

  private static long testSubprocessColdStartStopAndRestart() throws Exception {
    Path capturedWorkDir;
    L123FullMigrationServerFixture fixture = new L123FullMigrationServerFixture();
    capturedWorkDir = fixture.workDir();
    long coldCycleMs;
    try (L123FullMigrationServerFixture managed = fixture) {
      long t0 = System.nanoTime();
      L123FullMigrationServerFixture.SubprocessRun run1 = managed.startSubprocess();
      check(managed.hasActiveSubprocess(), "第 1 次冷启动后必须跟踪活跃子进程");
      check(
          L123IsolatedServerFixture.isPortAccepting(run1.ports().wsPort())
              && L123IsolatedServerFixture.isPortAccepting(run1.ports().gwPort())
              && L123IsolatedServerFixture.isPortAccepting(run1.ports().gamePort()),
          "第 1 次冷启动三端口必须全部监听");

      L123FullMigrationServerFixture.StopResult stop1 = managed.stopSubprocess();
      long phase1Nanos = System.nanoTime() - t0;
      check(stop1.exitCode() == 0, "第 1 次优雅停服退出码必须为 0");
      check(stop1.walBytes() == 0L, "第 1 次停服后 WAL 必须归零");
      writeSentinelPersistence(managed.dbPath(), "l123_full_relogin_v1");

      long t1 = System.nanoTime();
      L123FullMigrationServerFixture.SubprocessRun run2 = managed.coldRestartSubprocess();
      coldCycleMs = (phase1Nanos + (System.nanoTime() - t1)) / 1_000_000L;
      check(run2.pid() != run1.pid(), "冷重启子进程 PID 必须与首次不同");
      L123FullMigrationServerFixture.StopResult stop2 = managed.stopSubprocess();
      check(stop2.exitCode() == 0, "第 2 次冷重启停服退出码必须为 0");
      check(stop2.walBytes() == 0L, "第 2 次停服后 WAL 必须归零");

      verifyAfterColdRestart(managed.dbPath(), "l123_full_relogin_v1");
    }
    check(!fixture.hasActiveSubprocess(), "close() 后不得残留活跃子进程");
    check(!Files.exists(capturedWorkDir), "close() 后临时目录必须彻底清理: " + capturedWorkDir);
    check(
        coldCycleMs <= MAX_COLD_CYCLE_MS,
        "冷启动+关闭+重启耗时必须 <= " + MAX_COLD_CYCLE_MS + "ms，实际=" + coldCycleMs + "ms");
    return coldCycleMs;
  }

  private static void writeSentinelPersistence(Path dbPath, String marker) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
        Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO account(login, password_hash) VALUES('l123_full_user', ?) "
                + "ON CONFLICT(login) DO UPDATE SET password_hash = excluded.password_hash")) {
      ps.setString(1, marker);
      ps.executeUpdate();
    }
  }

  private static void verifyAfterColdRestart(Path dbPath, String expectedMarker) throws Exception {
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()))) {
      L123FullMigrationServerFixture.assertRequiredTablesPresent(db);
      L123InvariantSentinel.Report report = L123InvariantSentinel.assertAll(db);
      check(report.ok() && report.scannedTables() >= 6, "冷重启后哨兵必须覆盖全量迁移表");
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT password_hash FROM account WHERE login = 'l123_full_user'");
          ResultSet rs = ps.executeQuery()) {
        check(rs.next() && expectedMarker.equals(rs.getString(1)), "冷重启后持久化数据必须完整保留");
      }
    }
  }

  private static long queryRowCount(Database db, String table) throws Exception {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void cleanupTree(Path root) {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted((a, b) -> b.compareTo(a)).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception failure) {
          System.err.println("[L123FullTest] 清理失败 " + path + ": " + failure.getMessage());
        }
      });
    } catch (Exception failure) {
      System.err.println("[L123FullTest] 遍历清理失败: " + failure.getMessage());
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }
}
