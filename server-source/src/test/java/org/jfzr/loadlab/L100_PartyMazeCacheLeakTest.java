// 【模块职责】独立验证 PartyMazeProgressStore 20,000+ 角色缓存泄漏驱逐、SQLite 零丢失回源、容量上限兜底与并发边界安全性。
// 【上游入口与下游输出】独立 main 入口驱动 PartyMazeProgressStore、PartyRuntimeService 与 L100_PartyMazeCacheLeakGuard。
// 【线程模型与不变量】全部临时 SQLite 文件创建于系统临时目录并在 finally 彻底清理；并发压测使用固定线程池与闭锁并在 finally 关闭。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 -Xlint:all -Werror 编译并通过 java -ea 运行本类，确保退出码 0 且输出 PASS。

package org.jfzr.loadlab;

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.data.Database;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyMazeProgressStore;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L100_PartyMazeCacheLeakGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageReferences;

/** L100 迷宫进度缓存泄漏独立回归与 20,000+ 角色压测验证套件。 */
public final class L100_PartyMazeCacheLeakTest {
  private static final int LEAK_VERIFY_CHARACTERS = 20_000;
  private static final int CAP_VERIFY_CHARACTERS = 10_000;
  private static final int CACHE_CAP = L100_PartyMazeCacheLeakGuard.DEFAULT_MAX_ENTRIES;

  private L100_PartyMazeCacheLeakTest() {}

  public static void main(String[] args) throws Exception {
    long startNs = System.nanoTime();
    StageReferences.Maze maze = makeMazeConfig();

    testTwentyThousandCharactersEvictedToZero(maze);
    testSqliteReloadPreservesUnlockedStepAfterEvict(maze);
    testEnforceCacheCapBoundsUnboundedGrowth(maze);
    testEdgeCasesIdempotencyAndConcurrency(maze);

    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
    System.out.printf(
        "PASS L100_PartyMazeCacheLeakTest evicted=%d cache_after_detach=0 sqlite_reload_verified=true cap_limit=%d elapsed_ms=%d%n",
        LEAK_VERIFY_CHARACTERS, CACHE_CAP, elapsedMs);
  }

  /** 断言 1：20,000 个不同角色查询后经 evictCharacter 与 onSessionDetach 归零，3 次 GC 后无残余键。 */
  private static void testTwentyThousandCharactersEvictedToZero(StageReferences.Maze maze)
      throws Exception {
    TempDbFixture fixture = openTempDb("l100-maze-20k-");
    EmbeddedChannel sharedChannel = new EmbeddedChannel();
    try (Database db = fixture.db()) {
      PartyMazeProgressStore store = new PartyMazeProgressStore(db);
      PartyRuntimeService partyService = createPartyServiceWithStore(store, maze);
      populateCharacters(store, maze, 1, LEAK_VERIFY_CHARACTERS);

      check(
          L100_PartyMazeCacheLeakGuard.snapshotCacheSize(store) == LEAK_VERIFY_CHARACTERS,
          "20k 查询后 store 缓存应滞留 20000 条");
      check(
          L100_PartyMazeCacheLeakGuard.snapshotCacheSize(partyService) == LEAK_VERIFY_CHARACTERS,
          "20k 查询后 partyService 缓存快照应为 20000 条");

      int half = LEAK_VERIFY_CHARACTERS / 2;
      for (int charId = 1; charId <= half; charId++) {
        check(
            L100_PartyMazeCacheLeakGuard.evictCharacter(store, charId),
            "evictCharacter 应成功移除 charId=" + charId);
      }
      for (int charId = half + 1; charId <= LEAK_VERIFY_CHARACTERS; charId++) {
        Session session = makeSession(sharedChannel, charId);
        L100_PartyMazeCacheLeakGuard.onSessionDetach(partyService, session);
      }

      check(
          L100_PartyMazeCacheLeakGuard.snapshotCacheSize(store) == 0,
          "20k 角色驱逐后 store 缓存必须归零");
      check(
          L100_PartyMazeCacheLeakGuard.snapshotCacheSize(partyService) == 0,
          "20k 角色驱逐后 partyService 缓存必须归零");

      triggerThreeGcCycles();
      check(
          L100_PartyMazeCacheLeakGuard.snapshotCacheSize(store) == 0,
          "3 次 System.gc() 后不应有任何残余键");
    } finally {
      sharedChannel.finishAndReleaseAll();
      fixture.cleanup();
    }
  }

  /** 断言 2：recordClear 落库 SQLite 后驱逐缓存，再次 maxUnlockedStep 必须透明回源并精确还原阶层。 */
  private static void testSqliteReloadPreservesUnlockedStepAfterEvict(StageReferences.Maze maze)
      throws Exception {
    TempDbFixture fixture = openTempDb("l100-maze-sqlite-");
    try (Database db = fixture.db()) {
      PartyMazeProgressStore store = new PartyMazeProgressStore(db);
      long nowMs = 1_700_000_000_000L;

      int stepAfterClear1 = store.recordClear(1001, maze, 1, true, nowMs);
      int stepAfterClear2 = store.recordClear(1002, maze, 2, true, nowMs + 1000L);
      check(stepAfterClear1 == 2, "通关 1 阶应解锁 2 阶，实际=" + stepAfterClear1);
      check(stepAfterClear2 == 3, "通关 2 阶应解锁 3 阶，实际=" + stepAfterClear2);
      check(L100_PartyMazeCacheLeakGuard.snapshotCacheSize(store) == 2, "落库后缓存应有 2 条");

      check(L100_PartyMazeCacheLeakGuard.evictCharacter(store, 1001), "驱逐 1001 应返回 true");
      check(L100_PartyMazeCacheLeakGuard.evictCharacter(store, 1002), "驱逐 1002 应返回 true");
      check(L100_PartyMazeCacheLeakGuard.snapshotCacheSize(store) == 0, "驱逐后缓存应归零");

      int reloaded1 = store.maxUnlockedStep(1001, maze);
      int reloaded2 = store.maxUnlockedStep(1002, maze);
      check(reloaded1 == 2, "SQLite 回源角色 1001 应精确还原 2 阶，实际=" + reloaded1);
      check(reloaded2 == 3, "SQLite 回源角色 1002 应精确还原 3 阶，实际=" + reloaded2);
    } finally {
      fixture.cleanup();
    }
  }

  /** 断言 3：不触发断线清理时连续写入 10,000 个角色并调用 enforceCacheCap(store, 4096)，缓存必须 <= 4096。 */
  private static void testEnforceCacheCapBoundsUnboundedGrowth(StageReferences.Maze maze)
      throws Exception {
    TempDbFixture fixture = openTempDb("l100-maze-cap-");
    try (Database db = fixture.db()) {
      PartyMazeProgressStore store = new PartyMazeProgressStore(db);
      populateCharacters(store, maze, 50_001, CAP_VERIFY_CHARACTERS);
      check(
          L100_PartyMazeCacheLeakGuard.snapshotCacheSize(store) == CAP_VERIFY_CHARACTERS,
          "写入 10,000 角色后缓存应为 10000");

      int evicted = L100_PartyMazeCacheLeakGuard.enforceCacheCap(store, CACHE_CAP);
      int remaining = L100_PartyMazeCacheLeakGuard.snapshotCacheSize(store);
      check(remaining <= CACHE_CAP, "enforceCacheCap 后缓存必须 <= 4096，实际=" + remaining);
      check(
          evicted >= CAP_VERIFY_CHARACTERS - CACHE_CAP,
          "裁切驱逐数量应至少为 5904，实际=" + evicted);

      int secondEvicted = L100_PartyMazeCacheLeakGuard.enforceCacheCap(store);
      check(secondEvicted == 0, "已满足默认上限时再次调用应幂等返回 0，实际=" + secondEvicted);
    } finally {
      fixture.cleanup();
    }
  }

  /** 断言 4：null 入参、characterId <= 0、重复驱逐与并发读写+驱逐均无异常且幂等。 */
  private static void testEdgeCasesIdempotencyAndConcurrency(StageReferences.Maze maze)
      throws Exception {
    TempDbFixture fixture = openTempDb("l100-maze-edge-");
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = fixture.db()) {
      PartyMazeProgressStore store = new PartyMazeProgressStore(db);
      PartyRuntimeService partyService = createPartyServiceWithStore(store, maze);
      verifyNullAndInvalidInputs(store, partyService, channel);
      verifyRepeatedEvictionIdempotency(store, maze);
      verifyConcurrentReadWriteEvictSafety(store, maze);
    } finally {
      channel.finishAndReleaseAll();
      fixture.cleanup();
    }
  }

  private static void verifyNullAndInvalidInputs(
      PartyMazeProgressStore store, PartyRuntimeService partyService, EmbeddedChannel channel) {
    check(!L100_PartyMazeCacheLeakGuard.evictCharacter(null, 1), "null store 驱逐应返回 false");
    check(!L100_PartyMazeCacheLeakGuard.evictCharacter(store, 0), "charId=0 驱逐应返回 false");
    check(!L100_PartyMazeCacheLeakGuard.evictCharacter(store, -99), "负数 charId 驱逐应返回 false");
    check(L100_PartyMazeCacheLeakGuard.enforceCacheCap(null, 100) == 0, "null store 裁切应返回 0");
    check(L100_PartyMazeCacheLeakGuard.enforceCacheCap(store, -1) == 0, "负数上限裁切应返回 0");
    check(L100_PartyMazeCacheLeakGuard.snapshotCacheSize((PartyMazeProgressStore) null) == 0, "null store 快照为 0");
    check(L100_PartyMazeCacheLeakGuard.snapshotCacheSize((PartyRuntimeService) null) == 0, "null service 快照为 0");

    Session unbound = new Session("unbound", channel, Stage.GAME);
    L100_PartyMazeCacheLeakGuard.onSessionDetach(null, null);
    L100_PartyMazeCacheLeakGuard.onSessionDetach(partyService, null);
    L100_PartyMazeCacheLeakGuard.onSessionDetach(null, unbound);
    L100_PartyMazeCacheLeakGuard.onSessionDetach(partyService, unbound);
  }

  private static void verifyRepeatedEvictionIdempotency(
      PartyMazeProgressStore store, StageReferences.Maze maze) {
    store.maxUnlockedStep(9001, maze);
    check(L100_PartyMazeCacheLeakGuard.evictCharacter(store, 9001), "首次驱逐应返回 true");
    check(!L100_PartyMazeCacheLeakGuard.evictCharacter(store, 9001), "重复驱逐应幂等返回 false");
    check(L100_PartyMazeCacheLeakGuard.snapshotCacheSize(store) == 0, "重复驱逐后缓存仍为 0");
  }

  private static void verifyConcurrentReadWriteEvictSafety(
      PartyMazeProgressStore store, StageReferences.Maze maze) throws Exception {
    int workerCount = 6;
    int idsPerWorker = 150;
    ExecutorService pool = Executors.newFixedThreadPool(workerCount);
    CountDownLatch startGate = new CountDownLatch(1);
    List<Future<?>> futures = new ArrayList<>();
    try {
      for (int worker = 0; worker < workerCount; worker++) {
        int baseId = 80_000 + worker * idsPerWorker;
        futures.add(
            pool.submit(() -> runConcurrentWorker(store, maze, baseId, idsPerWorker, startGate)));
      }
      startGate.countDown();
      for (Future<?> future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }

    int totalIds = workerCount * idsPerWorker;
    for (int offset = 0; offset < totalIds; offset++) {
      L100_PartyMazeCacheLeakGuard.evictCharacter(store, 80_000 + offset);
    }
    check(L100_PartyMazeCacheLeakGuard.snapshotCacheSize(store) == 0, "并发后全量驱逐缓存必须为 0");
    check(store.maxUnlockedStep(80_000, maze) == 2, "并发写入后 SQLite 回源进度不应回退");
  }

  private static void runConcurrentWorker(
      PartyMazeProgressStore store,
      StageReferences.Maze maze,
      int baseId,
      int count,
      CountDownLatch startGate) {
    try {
      startGate.await();
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("并发测试工作线程被中断", ex);
    }
    long nowMs = System.currentTimeMillis();
    for (int i = 0; i < count; i++) {
      int charId = baseId + i;
      store.maxUnlockedStep(charId, maze);
      if (i % 10 == 0) {
        store.recordClear(charId, maze, 1, true, nowMs + i);
      }
      L100_PartyMazeCacheLeakGuard.evictCharacter(store, charId);
      if (i % 25 == 0) {
        L100_PartyMazeCacheLeakGuard.enforceCacheCap(store, 64);
      }
    }
  }

  private static void populateCharacters(
      PartyMazeProgressStore store, StageReferences.Maze maze, int startCharId, int count) {
    for (int i = 0; i < count; i++) {
      int step = store.maxUnlockedStep(startCharId + i, maze);
      check(step == 1, "初始解锁阶层应为 1，实际=" + step);
    }
  }

  private static Session makeSession(EmbeddedChannel channel, int characterId) {
    Session session = new Session("s-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    return session;
  }

  private static void triggerThreeGcCycles() throws InterruptedException {
    for (int i = 0; i < 3; i++) {
      System.gc();
      Thread.sleep(20L);
    }
  }

  private static PartyRuntimeService createPartyServiceWithStore(
      PartyMazeProgressStore store, StageReferences.Maze maze) throws Exception {
    Constructor<PartyRuntimeService> ctor =
        PartyRuntimeService.class.getDeclaredConstructor(
            SessionManager.class,
            RoomInviteLobbyService.class,
            Predicate.class,
            BiConsumer.class,
            BiPredicate.class,
            Map.class,
            StageReferences.Maze.class,
            Function.class,
            Function.class,
            long.class,
            LongSupplier.class,
            LongSupplier.class,
            Function.class,
            PartyMazeProgressStore.class,
            boolean.class);
    ctor.setAccessible(true);
    return ctor.newInstance(
        new SessionManager(),
        new RoomInviteLobbyService(),
        (Predicate<String>) st -> true,
        (BiConsumer<Session, Packet>) (peer, pkt) -> {},
        null,
        Map.of(30001, "ParallelMaze_Stage"),
        maze,
        (Function<String, StageGraph>) null,
        null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        (LongSupplier) System::nanoTime,
        (LongSupplier) System::currentTimeMillis,
        null,
        store,
        false);
  }

  private static StageReferences.Maze makeMazeConfig() {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(1, new ParallelMazeRules.Step(70, 1000, "Boss1", 1_000L, 0L, Map.of(), Map.of()));
    levels.put(2, new ParallelMazeRules.Step(70, 2000, "Boss2", 1_000L, 0L, Map.of(), Map.of()));
    levels.put(3, new ParallelMazeRules.Step(70, 3000, "Boss3", 1_000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds =
        Map.of(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 3), 1));
    Map<String, ParallelMazeRules.Rank> ranks =
        Map.of(
            "Normal",
            new ParallelMazeRules.Rank(
                "Normal",
                10,
                100,
                new ParallelMazeRules.Range(1, 1),
                1.0,
                "BundleA",
                new ParallelMazeRules.Points("BundleA", "PointItem", 10),
                Map.of()));
    ParallelMazeRules rules =
        new ParallelMazeRules(
            levels,
            kinds,
            ranks,
            new ParallelMazeRules.Range(10, 10),
            new ParallelMazeRules.Range(1, 1),
            5.0,
            List.of("Buff_Atk"),
            0.5,
            1,
            0,
            50,
            20,
            500);
    StageReferences.Branch branch =
        new StageReferences.Branch("MazeSourceStage", "BossSector", List.of("S1", "S2"), Set.of());
    return new StageReferences.Maze(
        "ParallelMaze_Stage", 600, 100, List.of(branch), Set.of(1, 2, 3), rules);
  }

  private static TempDbFixture openTempDb(String prefix) throws Exception {
    Path dir = Files.createTempDirectory(prefix);
    Path dbPath = dir.resolve("party_maze.db");
    return new TempDbFixture(dir, dbPath, new Database(dbPath.toString()));
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private record TempDbFixture(Path dir, Path dbPath, Database db) {
    void cleanup() throws Exception {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath.toString() + "-wal"));
      Files.deleteIfExists(Path.of(dbPath.toString() + "-shm"));
      Files.deleteIfExists(dir);
    }
  }
}
