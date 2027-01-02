// 【模块职责】守护停服 P12 批写引擎优雅排空、WAL 截断归零与断连刷盘跨连接可见性契约。
// 【上游入口与下游输出】独立 Java 21 契约测试入口，覆盖显式停服、ServerListenerRun.close() 对照/严格门禁及断连 flushBatchEngine。
// 【线程模型与不变量】各用例使用隔离临时 SQLite 库，零改动生产文件；finally 兜底关闭批写引擎与连接，确保零线程泄漏。
// 【安全修改指南（供人类与轻量 AI 阅读）】生产修复停服链路后以 -Dl123.strict.shutdown.batch.flush=true 验收；单次耗时须 <= 5s。

package org.jfzr.contract;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L123ShutdownBatchFlushContractTest {
  private static final String STRICT_GATE_PROP = "l123.strict.shutdown.batch.flush";
  private static final int OP_P12_PROBE = 0xE1A6;
  private static final int GRACEFUL_BATCH_COUNT = 16;
  private static final int CONTROL_BATCH_COUNT = 8;
  private static final int DISCONNECT_BATCH_COUNT = 6;
  private static final long FUTURE_TIMEOUT_MS = 2_000L;
  private static int assertions;

  private L123ShutdownBatchFlushContractTest() {}

  public static void main(String[] args) throws Exception {
    long startNanos = System.nanoTime();
    boolean strictGate = Boolean.getBoolean(STRICT_GATE_PROP);
    Path workDir = Files.createTempDirectory("jfzr-l123-batch-flush-");
    try {
      verifyGracefulShutdownBeforeDbClose(workDir.resolve("graceful.db"), strictGate);
      verifyServerListenerCloseControlGroup(workDir, strictGate);
      verifyDisconnectFlushCrossConnectionRelogin(workDir.resolve("disconnect.db"));
    } finally {
      NpcClassifier.bindDatabase(null);
      deleteTree(workDir);
    }
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    System.out.printf(
        "PASS L123ShutdownBatchFlushContractTest (%d assertions, strictGate=%s, elapsedMs=%d)%n",
        assertions, strictGate, elapsedMs);
  }

  private static void verifyGracefulShutdownBeforeDbClose(Path dbPath, boolean strictGate)
      throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    Database db = openProbeDatabase(dbPath);
    SqliteWriteBatchEngine engine = null;
    try {
      Session session = makeProbeSession(channel, 1001, "l123_graceful_acc");
      engine = bootstrapBatchEngine(db, session);
      Thread worker = reflectWorkerThread(engine);
      check(worker.isAlive(), "优雅路径：批写引擎启动后 p9-WAL-writer 必须存活");
      check("p9-WAL-writer".equals(worker.getName()), "优雅路径：批写线程名必须为 p9-WAL-writer");

      List<CompletableFuture<Void>> futures =
          submitAsyncProbeWrites(engine, "graceful", GRACEFUL_BATCH_COUNT);
      P12WaveRouter.shutdownBatchEngine(db);

      assertAllFuturesSucceeded(futures, "优雅路径");
      check(engine.errors() == 0L, "优雅路径：批写引擎错误计数必须为 0，实际=" + engine.errors());
      check(P12WaveRouter.batchEngineFor(db) == null, "优雅路径：shutdownBatchEngine 后静态注册表必须无残留");
      check(!worker.isAlive(), "优雅路径：shutdownBatchEngine 后 p9-WAL-writer 必须退出");

      db.close();
      long walBytesAfterDbClose = L123IsolatedServerFixture.walBytes(dbPath);
      check(walBytesAfterDbClose == 0L, "优雅路径：关库后 WAL 必须归零，实际=" + walBytesAfterDbClose);

      int verifiedRows = verifyPersistedRowsOnReopen(dbPath, "graceful", GRACEFUL_BATCH_COUNT);
      int auditHits = queryAuditHitsOnReopen(dbPath, 1001, OP_P12_PROBE);
      check(auditHits >= 1, "优雅路径：重开库后 P12 异步审计记录必须可见，实际=" + auditHits);
      System.out.printf(
          "[L123-Graceful] strictGate=%s walBytesAfterDbClose=%d persistedRows=%d/%d"
              + " auditHits=%d registryCleared=true workerStopped=true%n",
          strictGate, walBytesAfterDbClose, verifiedRows, GRACEFUL_BATCH_COUNT, auditHits);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyServerListenerCloseControlGroup(Path workDir, boolean strictGate)
      throws Exception {
    Path dbPath = workDir.resolve("control-server-close.db");
    Path resRoot = prepareMinimalResources(workDir.resolve("control-res"));
    EmbeddedChannel channel = new EmbeddedChannel();
    L123IsolatedServerFixture.Ports ports = L123IsolatedServerFixture.allocateDistinctPorts();
    ServerConfig config = L123IsolatedServerFixture.buildConfig(ports, dbPath, resRoot);
    GameContext context = L123IsolatedServerFixture.openContext(config, true);
    Database db = context.database();
    SqliteWriteBatchEngine engine = null;
    Thread worker = null;
    try {
      ensureProbeTable(db);
      Session session = makeProbeSession(channel, 1002, "l123_control_acc");
      engine = bootstrapBatchEngine(db, session);
      worker = reflectWorkerThread(engine);

      List<CompletableFuture<Void>> preCloseFutures =
          submitAsyncProbeWrites(engine, "control", CONTROL_BATCH_COUNT);
      AutoCloseable runtime = newServerListenerRun(config, context);
      runtime.close();

      boolean engineStillInRegistry = P12WaveRouter.batchEngineFor(db) != null;
      boolean workerAliveAfterClose = worker.isAlive();
      long walBytesAfterDbClose = L123IsolatedServerFixture.walBytes(dbPath);
      boolean closedDbErrorObserved =
          detectClosedDatabaseError(preCloseFutures, engine, engineStillInRegistry);

      evaluateControlGroupOutcome(
          dbPath,
          engine,
          strictGate,
          engineStillInRegistry,
          workerAliveAfterClose,
          closedDbErrorObserved,
          walBytesAfterDbClose);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      NpcClassifier.bindDatabase(null);
      channel.finishAndReleaseAll();
    }
    check(P12WaveRouter.batchEngineFor(db) == null, "对照组 finally 兜底后注册表必须清空");
    check(worker == null || !worker.isAlive(), "对照组 finally 兜底后批写线程必须退出");
  }

  private static void evaluateControlGroupOutcome(
      Path dbPath,
      SqliteWriteBatchEngine engine,
      boolean strictGate,
      boolean engineStillInRegistry,
      boolean workerAliveAfterClose,
      boolean closedDbErrorObserved,
      long walBytesAfterDbClose)
      throws Exception {
    System.out.printf(
        "[L123-Control] strictGate=%s engineStillInRegistry=%s workerAliveAfterClose=%s"
            + " closedDbErrorObserved=%s walBytesAfterDbClose=%d%n",
        strictGate,
        engineStillInRegistry,
        workerAliveAfterClose,
        closedDbErrorObserved,
        walBytesAfterDbClose);
    if (strictGate) {
      check(!engineStillInRegistry, "严格门禁：ServerListenerRun.close() 必须反注册 P12 批写引擎");
      check(!workerAliveAfterClose, "严格门禁：ServerListenerRun.close() 后 p9-WAL-writer 必须停止");
      check(!closedDbErrorObserved && engine.errors() == 0L, "严格门禁：停服排空不得出现 Database is closed");
      check(walBytesAfterDbClose == 0L, "严格门禁：停服后 walBytesAfterDbClose 必须为 0");
      verifyPersistedRowsOnReopen(dbPath, "control", CONTROL_BATCH_COUNT);
      return;
    }
    if (engineStillInRegistry) {
      check(workerAliveAfterClose, "哨兵对照：引擎滞留注册表时 p9-WAL-writer 线程仍存活");
      check(closedDbErrorObserved, "哨兵对照：未先关闭批写引擎直接关库应复现 SQLException: Database is closed");
      return;
    }
    check(!workerAliveAfterClose, "哨兵对照：已反注册引擎后 p9-WAL-writer 必须退出");
    check(walBytesAfterDbClose == 0L, "哨兵对照：优雅排空后 walBytesAfterDbClose 必须为 0");
    verifyPersistedRowsOnReopen(dbPath, "control", CONTROL_BATCH_COUNT);
  }

  private static void verifyDisconnectFlushCrossConnectionRelogin(Path dbPath) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    Database db = openProbeDatabase(dbPath);
    try {
      Session session = makeProbeSession(channel, 2027, "l123_disconnect_acc");
      SqliteWriteBatchEngine engine = bootstrapBatchEngine(db, session);
      List<CompletableFuture<Void>> futures =
          submitAsyncProbeWrites(engine, "disconnect", DISCONNECT_BATCH_COUNT);
      List<Packet> replies = new ArrayList<>();
      boolean secondHandled =
          P12WaveRouter.dispatch(db, session, new Packet(OP_P12_PROBE, new byte[0]), replies::add);
      check(secondHandled, "断连路径：断连前 P12 路由必须命中");

      channel.finishAndReleaseAll();
      P12WaveRouter.flushBatchEngine(db);
      assertAllFuturesSucceeded(futures, "断连刷盘");

      int crossConnRows = verifyPersistedRowsOnReopen(dbPath, "disconnect", DISCONNECT_BATCH_COUNT);
      int crossConnAudit = queryAuditHitsOnReopen(dbPath, 2027, OP_P12_PROBE);
      check(crossConnAudit >= 2, "断连刷盘：跨连接重登读取的审计命中必须 >= 2，实际=" + crossConnAudit);

      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      long walBytesAfterDbClose = L123IsolatedServerFixture.walBytes(dbPath);
      check(walBytesAfterDbClose == 0L, "断连路径：停服后 WAL 必须归零，实际=" + walBytesAfterDbClose);
      System.out.printf(
          "[L123-DisconnectFlush] crossConnRows=%d/%d crossConnAuditHits=%d"
              + " walBytesAfterDbClose=%d%n",
          crossConnRows, DISCONNECT_BATCH_COUNT, crossConnAudit, walBytesAfterDbClose);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      channel.finishAndReleaseAll();
    }
  }

  private static Database openProbeDatabase(Path dbPath) throws SQLException {
    Database db = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
    try {
      db.applySchema();
      ensureProbeTable(db);
      return db;
    } catch (SQLException | RuntimeException failure) {
      db.close();
      throw failure;
    }
  }

  private static void ensureProbeTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS l123_batch_flush_probe ("
              + "probe_key TEXT PRIMARY KEY, "
              + "payload TEXT NOT NULL)");
    }
  }

  private static Session makeProbeSession(EmbeddedChannel channel, int charId, String account) {
    Session session = new Session("l123-probe-" + charId, channel, null);
    session.characterId(charId);
    session.playerSerial(9000 + charId);
    session.account(account);
    session.villageEntry(true);
    session.combatPlayerHp(0.0);
    return session;
  }

  private static SqliteWriteBatchEngine bootstrapBatchEngine(Database db, Session session) {
    List<Packet> replies = new ArrayList<>();
    boolean handled =
        P12WaveRouter.dispatch(db, session, new Packet(OP_P12_PROBE, new byte[0]), replies::add);
    check(handled, "P12WaveRouter.dispatch 必须命中探针路由 0xE1A6");
    SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(db);
    check(engine != null, "dispatch 后 P12WaveRouter 必须注册共享 SqliteWriteBatchEngine");
    return engine;
  }

  private static List<CompletableFuture<Void>> submitAsyncProbeWrites(
      SqliteWriteBatchEngine engine, String prefix, int count) {
    List<CompletableFuture<Void>> futures = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      String key = prefix + "_" + i;
      String payload = "payload_" + prefix + "_" + i;
      futures.add(
          engine.submit(
              false,
              conn -> {
                try (PreparedStatement ps =
                    conn.prepareStatement(
                        "INSERT OR REPLACE INTO l123_batch_flush_probe(probe_key, payload) "
                            + "VALUES(?, ?)")) {
                  ps.setString(1, key);
                  ps.setString(2, payload);
                  ps.executeUpdate();
                }
                return null;
              }));
    }
    return futures;
  }

  private static void assertAllFuturesSucceeded(
      List<CompletableFuture<Void>> futures, String label) throws Exception {
    for (int i = 0; i < futures.size(); i++) {
      futures.get(i).get(FUTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }
    check(!futures.isEmpty(), label + "：必须至少提交 1 条异步批写任务");
  }

  private static boolean detectClosedDatabaseError(
      List<CompletableFuture<Void>> preCloseFutures,
      SqliteWriteBatchEngine engine,
      boolean engineStillInRegistry) {
    for (CompletableFuture<Void> future : preCloseFutures) {
      if (awaitAndCheckClosedDbError(future)) {
        return true;
      }
    }
    if (!engineStillInRegistry) {
      return false;
    }
    CompletableFuture<Void> postCloseProbe =
        engine.submit(
            false,
            conn -> {
              try (Statement st = conn.createStatement()) {
                st.execute("SELECT 1");
              }
              return null;
            });
    return awaitAndCheckClosedDbError(postCloseProbe);
  }

  private static boolean awaitAndCheckClosedDbError(CompletableFuture<Void> future) {
    try {
      future.get(FUTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
      return false;
    } catch (ExecutionException failed) {
      return hasClosedDbMessage(failed.getCause());
    } catch (Exception interruptedOrTimeout) {
      return hasClosedDbMessage(interruptedOrTimeout);
    }
  }

  private static boolean hasClosedDbMessage(Throwable cause) {
    Throwable cursor = cause;
    while (cursor != null) {
      String msg = cursor.getMessage();
      if (msg != null && msg.contains("Database is closed")) {
        return true;
      }
      cursor = cursor.getCause();
    }
    return false;
  }

  private static int verifyPersistedRowsOnReopen(Path dbPath, String prefix, int expectedCount)
      throws Exception {
    int matched = 0;
    try (Database reopened = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
        Connection conn = reopened.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT payload FROM l123_batch_flush_probe WHERE probe_key = ?")) {
      for (int i = 0; i < expectedCount; i++) {
        ps.setString(1, prefix + "_" + i);
        try (ResultSet rs = ps.executeQuery()) {
          String actual = rs.next() ? rs.getString(1) : null;
          String expected = "payload_" + prefix + "_" + i;
          check(expected.equals(actual), "重开库数据核对失败 key=" + prefix + "_" + i + ", actual=" + actual);
          matched++;
        }
      }
    }
    return matched;
  }

  private static int queryAuditHitsOnReopen(Path dbPath, int characterId, int opcode)
      throws Exception {
    try (Database reopened = new Database(dbPath.toString(), SoloBalance.from(new Properties()));
        Connection conn = reopened.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT hit_count FROM p12_wave_audit_log "
                    + "WHERE character_id = ? AND c2s_opcode = ?")) {
      ps.setInt(1, characterId);
      ps.setInt(2, opcode);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static AutoCloseable newServerListenerRun(ServerConfig config, GameContext context)
      throws Exception {
    Class<?> runClass = Class.forName("org.jfzr.ServerListenerRun");
    Constructor<?> ctor =
        runClass.getDeclaredConstructor(ServerConfig.class, GameContext.class, AutoCloseable.class);
    ctor.setAccessible(true);
    return (AutoCloseable) ctor.newInstance(config, context, null);
  }

  private static Thread reflectWorkerThread(SqliteWriteBatchEngine engine) throws Exception {
    Field workerField = SqliteWriteBatchEngine.class.getDeclaredField("worker");
    workerField.setAccessible(true);
    return (Thread) workerField.get(engine);
  }

  private static Path prepareMinimalResources(Path root) throws IOException {
    Path fontConfig = root.resolve("Common").resolve("Database").resolve("FontConfig_zh-Hans.txt");
    Files.createDirectories(fontConfig.getParent());
    Files.writeString(fontConfig, "tr \"TEST_LOCALE_KEY\" = \"测试\"\n");
    Path formula =
        root.resolve("Common").resolve("Script").resolve("Formula").resolve("ScoreFomula.lua");
    Files.createDirectories(formula.getParent());
    Files.writeString(
        formula, "function CalculateScore(a, b)\n  return a + b\nend\n");
    return root;
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(Comparator.reverseOrder()).forEach(L123ShutdownBatchFlushContractTest::deleteOne);
    } catch (IOException failure) {
      System.err.println("[L123ShutdownBatchFlush] 清理临时目录失败: " + failure.getMessage());
    }
  }

  private static void deleteOne(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException failure) {
      System.err.println("[L123ShutdownBatchFlush] 删除临时文件失败 " + path + ": " + failure.getMessage());
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }
}
