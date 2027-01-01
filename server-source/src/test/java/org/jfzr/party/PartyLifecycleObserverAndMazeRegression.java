// 【模块职责】验证组队副本 2 秒生命周期观测器、速通回城不锁队、30 分钟活跃续期/卡死回收及平行迷宫阶层资格推导与落库。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService、PartyDungeonSync、PartyMazeProgressStore 与 ParallelMazeRules。
// 【线程模型与不变量】主测试使用确定性时钟避免 flaky；临时 SQLite 数据库均落在系统临时目录并在 finally 清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改组队生命周期对账、超时策略或迷宫阶层规则后须全量回归本用例。

package org.jfzr.party;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class PartyLifecycleObserverAndMazeRegression {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name, String stage) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        100 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static StageReferences.Maze makeMazeConfig(int baseClearStep, int bonusSteps) {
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
            baseClearStep,
            bonusSteps,
            50,
            20,
            500);
    StageReferences.Branch branch =
        new StageReferences.Branch("MazeSourceStage", "BossSector", List.of("S1", "S2"), Set.of());
    return new StageReferences.Maze(
        "ParallelMaze_Stage", 600, 100, List.of(branch), Set.of(1, 2, 3), rules);
  }

  private record Fixture(
      SessionManager sessions,
      PartyRuntimeService parties,
      AtomicLong clockNs,
      AtomicLong clockMs,
      Session alice,
      Session bob,
      Session carol,
      int partySerial) {}

  private static Fixture makeStandardParty() {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(10_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties =
        new PartyRuntimeService(
            sm,
            new RoomInviteLobbyService(),
            st -> true,
            (peer, pkt) -> {},
            null,
            Map.of(101, "TownA"),
            null,
            null,
            null,
            PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
            clockNs::get,
            clockMs::get);
    Session alice = makeSession(sm, 1, "Alice", "TownA");
    Session bob = makeSession(sm, 2, "Bob", "TownA");
    Session carol = makeSession(sm, 3, "Carol", "TownA");
    int serial =
        parties
            .createParty(alice, "FastClear", "TownA", 101, "TownA", 1, 4, "", false)
            .party()
            .partySerial();
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    return new Fixture(sm, parties, clockNs, clockMs, alice, bob, carol, serial);
  }

  private static void launchRun(Fixture f, int step) {
    check(f.parties.setReady(f.alice, true).status() == Status.OK, "Alice ready");
    check(f.parties.setReady(f.bob, true).status() == Status.OK, "Bob ready");
    check(f.parties.startEnterWaiting(f.alice, step).status() == Status.OK, "launch run ok");
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "active run started");
  }

  /** 判据 1：速通 5 分钟内回城不锁队。 */
  private static void testFastClearWithinFiveMinutesDoesNotLockParty() {
    Fixture f = makeStandardParty();
    AtomicInteger completedCount = new AtomicInteger();
    f.parties.setDungeonEventListener(
        new PartyDungeonSync.DungeonEventListener() {
          @Override
          public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
            completedCount.incrementAndGet();
          }
        });

    launchRun(f, 0);
    f.alice.dungeonRunId("run-fast");
    f.alice.villageEntry(false);
    f.bob.dungeonRunId("run-fast");
    f.bob.villageEntry(false);

    // 模拟 2 秒观测周期捕获成员入本（observedInDungeon = true）
    f.clockNs.addAndGet(2_000_000_000L);
    check(f.parties.tickMaintenance() == 0, "tickMaintenance keeps active run while in dungeon");
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "run still active in dungeon");

    // 推进 60 秒后全员速通回城
    f.clockNs.addAndGet(60_000_000_000L);
    f.alice.dungeonRunId(null);
    f.alice.villageEntry(true);
    f.bob.dungeonRunId(null);
    f.bob.villageEntry(true);

    // 立即重开或邀请均不应被 RUN_IN_PROGRESS 锁死
    check(f.parties.invite(f.alice, "Carol").status() == Status.OK, "invite succeeds immediately");
    check(completedCount.get() == 1, "onRunCompleted fired exactly once");
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "active run cleared after return");

    check(f.parties.setReady(f.alice, true).status() == Status.OK, "Alice ready for next run");
    check(f.parties.setReady(f.bob, true).status() == Status.OK, "Bob ready for next run");
    check(
        f.parties.startEnterWaiting(f.alice, 0).status() == Status.OK,
        "startEnterWaiting succeeds immediately after fast clear");
  }

  /** 判据 2：touchMemberInDungeon 置位 observedInDungeon，30 秒内回城可重开。 */
  private static void testTouchMemberInDungeonSetsObservedFlag() {
    Fixture f = makeStandardParty();
    launchRun(f, 0);

    // 通过 notifyMemberStageChanged(isVillage=false) 触发 touchMemberInDungeon
    f.parties.notifyMemberStageChanged(f.alice, "Dungeon_1", false);
    f.clockNs.addAndGet(30_000_000_000L);

    // 模拟回城（仅恢复 session 状态，不再额外调用 notifyMemberStageChanged）
    f.alice.dungeonRunId(null);
    f.alice.villageEntry(true);
    f.alice.currentStage("TownA");
    f.bob.dungeonRunId(null);
    f.bob.villageEntry(true);
    f.bob.currentStage("TownA");

    check(f.parties.setReady(f.alice, true).status() == Status.OK, "Alice ready");
    check(f.parties.setReady(f.bob, true).status() == Status.OK, "Bob ready");
    check(
        f.parties.startEnterWaiting(f.alice, 0).status() == Status.OK,
        "startEnterWaiting succeeds 30s after touchMemberInDungeon + return to town");
  }

  /** 判据 3：30 分钟以上长时活跃副本零误杀。 */
  private static void testLongActiveRunBeyondThirtyMinutesNotAborted() {
    Fixture f = makeStandardParty();
    AtomicInteger abortedCount = new AtomicInteger();
    f.parties.setDungeonEventListener(
        new PartyDungeonSync.DungeonEventListener() {
          @Override
          public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
            abortedCount.incrementAndGet();
          }
        });

    launchRun(f, 0);
    f.alice.dungeonRunId("run-long");
    f.alice.villageEntry(false);
    f.bob.dungeonRunId("run-long");
    f.bob.villageEntry(false);

    long tenMinutesNs = 10L * 60_000_000_000L;
    for (int i = 1; i <= 4; i++) {
      f.clockNs.addAndGet(tenMinutesNs);
      f.alice.countRxFrame();
      check(f.parties.tickMaintenance() == 0, "active run kept alive at " + (i * 10) + "m");
      check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "hasActiveRun true at " + (i * 10) + "m");
    }
    // 再推进 5 分钟至 45 分钟
    f.clockNs.addAndGet(5L * 60_000_000_000L);
    f.alice.countRxFrame();
    check(f.parties.tickMaintenance() == 0, "active run kept alive at 45m");
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "hasActiveRun still true at 45m");
    check(abortedCount.get() == 0, "onRunAborted never fired for active 45m run");
  }

  /** 判据 4：真正卡死副本连续 30 分钟无活跃变化安全回收为 STALE_IDLE_TIMEOUT。 */
  private static void testTrulyStuckRunAbortedAfterThirtyMinutes() {
    Fixture f = makeStandardParty();
    List<String> abortedReasons = new ArrayList<>();
    f.parties.setDungeonEventListener(
        new PartyDungeonSync.DungeonEventListener() {
          @Override
          public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
            abortedReasons.add(reason);
          }
        });

    launchRun(f, 0);
    f.alice.dungeonRunId("run-stuck");
    f.alice.villageEntry(false);
    f.bob.dungeonRunId("run-stuck");
    f.bob.villageEntry(false);

    // 2 秒后观测到入本，但此后无任何帧/战斗/扇区变化
    f.clockNs.addAndGet(2_000_000_000L);
    check(f.parties.tickMaintenance() == 0, "stuck run not aborted at 2s");

    // 推进至满 30 分钟
    f.clockNs.addAndGet(PartyModels.RUN_MAX_IDLE_TTL_NS);
    check(f.parties.tickMaintenance() == 1, "stuck run reclaimed by tickMaintenance at 30m");
    check(!f.parties.dungeonSync().hasActiveRun(f.partySerial), "hasActiveRun false after timeout");
    check(
        abortedReasons.equals(List.of("STALE_IDLE_TIMEOUT")),
        "onRunAborted fired once with STALE_IDLE_TIMEOUT");
  }

  /** 判据 5：平行迷宫默认资格推导、MAZE_STEP_LOCKED 可达及通关落库解锁下一阶层。 */
  private static void testMazeEligibilityAndProgressPersistence() throws Exception {
    StageReferences.Maze maze = makeMazeConfig(1, 0);
    check(ParallelMazeRules.initialUnlockedStep(maze) == 1, "initialUnlockedStep == 1");
    check(ParallelMazeRules.nextUnlockedStep(maze, 1, true) == 2, "nextUnlockedStep(1) == 2");
    check(ParallelMazeRules.nextUnlockedStep(maze, 3, true) == 3, "nextUnlockedStep clamped at max 3");

    StageReferences.Maze bonusMaze = makeMazeConfig(0, 1);
    check(ParallelMazeRules.initialUnlockedStep(bonusMaze) == 1, "baseClearStep=0 falls back to minStep=1");
    check(ParallelMazeRules.nextUnlockedStep(bonusMaze, 1, true) == 3, "bonusSteps=1 within limit -> 3");
    check(ParallelMazeRules.nextUnlockedStep(bonusMaze, 1, false) == 2, "bonusSteps=1 timed out -> 2");

    Path tmpDir = Files.createTempDirectory("party-maze-progress-");
    Path dbPath = tmpDir.resolve("party_maze_test.db");
    try (Database db = new Database(dbPath.toString())) {
      PartyMazeProgressStore store = new PartyMazeProgressStore(db);
      SessionManager sm = new SessionManager();
      AtomicLong clockNs = new AtomicLong(50_000_000_000L);
      AtomicLong clockMs = new AtomicLong(5_000_000L);
      Map<Integer, String> hashToId = Map.of(30001, "ParallelMaze_Stage", 30002, "MazeSourceStage");

      PartyRuntimeService parties =
          new PartyRuntimeService(
              sm,
              new RoomInviteLobbyService(),
              st -> true,
              (peer, pkt) -> {},
              null,
              hashToId,
              maze,
              null,
              PartyRuntimeService.buildMazeEligibility(maze, store, s -> 50_000L),
              PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
              clockNs::get,
              clockMs::get,
              null,
              store,
              false);

      Session alice = makeSession(sm, 101, "Alice", "TownA");
      int serial =
          parties
              .createParty(alice, "MazeParty", "TownA", 30001, "ParallelMaze_Stage", 1, 4, "", false)
              .party()
              .partySerial();
      check(parties.setReady(alice, true).status() == Status.OK, "Alice ready for maze");

      // 无通关记录时申请 step=2 必须被 MAZE_STEP_LOCKED 拦截
      var locked = parties.startEnterWaiting(alice, 2);
      check(
          locked.status() == Status.INVALID_STATE && locked.message().startsWith("MAZE_STEP_LOCKED:"),
          "step=2 blocked by MAZE_STEP_LOCKED, got: " + locked.message());

      // 申请 step=1 成功开本
      check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "step=1 allowed");
      alice.dungeonRunId("maze-run-1");
      alice.villageEntry(false);
      alice.combatSector("S2");
      clockNs.addAndGet(2_000_000_000L);
      clockMs.addAndGet(2_000L);
      parties.tickMaintenance();

      // 模拟观测到清除首领扇区并回城
      alice.clearedSectors().add("BossSector");
      clockNs.addAndGet(5_000_000_000L);
      clockMs.addAndGet(5_000L);
      parties.tickMaintenance();
      alice.dungeonRunId(null);
      alice.villageEntry(true);
      clockNs.addAndGet(2_000_000_000L);
      clockMs.addAndGet(2_000L);
      check(parties.tickMaintenance() == 1, "maze run settled on return to town");
      check(!parties.dungeonSync().hasActiveRun(serial), "maze run completed");
      var settledSnap = parties.dungeonSync().getMazeRunSnapshot(serial);
      check(settledSnap != null && settledSnap.cleared(), "maze snapshot marked cleared=true");

      // 校验持久化：新建独立 store 实例从同一 SQLite 读出已解锁 step=2
      PartyMazeProgressStore reloaded = new PartyMazeProgressStore(db);
      check(reloaded.maxUnlockedStep(101, maze) == 2, "step=2 persisted in SQLite");

      // 再次申请 step=2 应返回 Status.OK
      check(parties.setReady(alice, true).status() == Status.OK, "Alice ready for step 2");
      check(
          parties.startEnterWaiting(alice, 2).status() == Status.OK,
          "step=2 allowed after clearing step 1");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath.toString() + "-wal"));
      Files.deleteIfExists(Path.of(dbPath.toString() + "-shm"));
      Files.deleteIfExists(tmpDir);
    }
  }

  /** 验证复合监听器协同、锁外资格预取与后台观测器启停。 */
  private static void testCompositeListenersAndObserverLifecycle() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService[] holder = new PartyRuntimeService[1];
    PartyRuntimeService parties =
        new PartyRuntimeService(
            sm,
            new RoomInviteLobbyService(),
            st -> true,
            (peer, pkt) -> {},
            null,
            Map.of(101, "TownA"),
            null,
            null,
            null,
            PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
            clockNs::get,
            clockMs::get,
            null,
            null,
            true);
    holder[0] = parties;
    try {
      check(parties.isLifecycleObserverRunning(), "observer started when startObserver=true");
      AtomicInteger primaryStarts = new AtomicInteger();
      AtomicInteger extraStarts = new AtomicInteger();
      PartyDungeonSync.DungeonEventListener extra =
          new PartyDungeonSync.DungeonEventListener() {
            @Override
            public void onRunStarted(PartyDungeonSync.RunSnapshot run) {
              extraStarts.incrementAndGet();
              try {
                // 确认回调期间未持有 PartyState 锁
                var snap =
                    CompletableFuture.supplyAsync(() -> holder[0].getPartyInfo(run.partySerial()))
                        .get(2, TimeUnit.SECONDS);
                check(snap != null, "lock-free read during composite listener callback");
              } catch (Exception e) {
                throw new AssertionError("Lock held during onRunStarted callback", e);
              }
            }
          };
      parties.setDungeonEventListener(
          new PartyDungeonSync.DungeonEventListener() {
            @Override
            public void onRunStarted(PartyDungeonSync.RunSnapshot run) {
              primaryStarts.incrementAndGet();
            }
          });
      parties.addDungeonEventListener(extra);

      Session alice = makeSession(sm, 1, "Alice", "TownA");
      parties.createParty(alice, "ObsTest", "TownA", 101, "TownA", 1, 4, "", false);
      parties.setReady(alice, true);
      check(parties.startEnterWaiting(alice, 0).status() == Status.OK, "observer test run started");
      check(primaryStarts.get() == 1 && extraStarts.get() == 1, "both primary and extra listeners fired");

      parties.removeDungeonEventListener(extra);
    } finally {
      parties.close();
    }
    check(!parties.isLifecycleObserverRunning(), "observer stopped after close()");

    // 验证系统属性开关可禁用观测器
    String prev = System.getProperty(PartyRunLifecycleObserver.ENABLED_PROPERTY);
    try {
      System.setProperty(PartyRunLifecycleObserver.ENABLED_PROPERTY, "false");
      check(!PartyRunLifecycleObserver.isEnabledByProperty(), "property disables observer");
    } finally {
      if (prev == null) {
        System.clearProperty(PartyRunLifecycleObserver.ENABLED_PROPERTY);
      } else {
        System.setProperty(PartyRunLifecycleObserver.ENABLED_PROPERTY, prev);
      }
    }
  }

  /** 判据 6：生产带 stage 前缀清图键可结算通关并持久化解锁 step=2，且 reconcileActiveRunLocked 可提前锁存。 */
  private static void testPrefixedBossClearKeyAndEarlyLatch() throws Exception {
    StageReferences.Maze maze = makeMazeConfig(1, 0);
    Path tmpDir = Files.createTempDirectory("party-maze-prefixed-");
    Path dbPath = tmpDir.resolve("party_maze_prefixed.db");
    try (Database db = new Database(dbPath.toString())) {
      PartyMazeProgressStore store = new PartyMazeProgressStore(db);
      SessionManager sm = new SessionManager();
      AtomicLong clockNs = new AtomicLong(80_000_000_000L);
      AtomicLong clockMs = new AtomicLong(8_000_000L);
      Map<Integer, String> hashToId = Map.of(30001, "ParallelMaze_Stage", 30002, "MazeSourceStage");
      PartyRuntimeService parties =
          new PartyRuntimeService(
              sm,
              new RoomInviteLobbyService(),
              st -> true,
              (peer, pkt) -> {},
              null,
              hashToId,
              maze,
              null,
              PartyRuntimeService.buildMazeEligibility(maze, store, s -> 50_000L),
              PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
              clockNs::get,
              clockMs::get,
              null,
              store,
              false);

      Session alice = makeSession(sm, 201, "AlicePrefixed", "TownA");
      int serial =
          parties
              .createParty(alice, "PrefixedMaze", "TownA", 30001, "ParallelMaze_Stage", 1, 4, "", false)
              .party()
              .partySerial();
      check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
      check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "step=1 allowed");

      alice.dungeonRunId("maze-prefixed-1");
      alice.villageEntry(false);
      alice.currentStage("MazeSourceStage");
      alice.combatSector("S2");
      clockNs.addAndGet(2_000_000_000L);
      clockMs.addAndGet(2_000L);
      parties.tickMaintenance();

      // 生产格式：stage + "/" + bossSectorId
      alice.clearedSectors().add("MazeSourceStage/BossSector");
      check(
          PartyRuntimeService.matchesClearedSector(
              alice.clearedSectors(), "MazeSourceStage", "BossSector"),
          "matchesClearedSector recognizes stage/sector format");
      check(
          PartyRuntimeService.matchesClearedSector(Set.of("OtherStage/BossSector"), "MazeSourceStage", "BossSector"),
          "matchesClearedSector recognizes /sector suffix");
      check(
          PartyRuntimeService.matchesClearedSector(Set.of("BossSector"), "MazeSourceStage", "BossSector"),
          "matchesClearedSector retains bare sector compatibility");

      // 在下一次 tick 前通过 startEnterWaiting 触发 reconcileActiveRunLocked，提前锁存 bossClearedObserved
      parties.startEnterWaiting(alice, 1);
      check(
          parties.dungeonSync().isMazeBossClearedObserved(serial),
          "reconcileActiveRunLocked latched bossClearedObserved for prefixed key");

      // 模拟回城清空 clearedSectors
      alice.clearedSectors().clear();
      alice.dungeonRunId(null);
      alice.villageEntry(true);
      alice.currentStage("TownA");
      clockNs.addAndGet(2_000_000_000L);
      clockMs.addAndGet(2_000L);
      check(parties.tickMaintenance() == 1, "prefixed clear run settled on return to town");
      var settledSnap = parties.dungeonSync().getMazeRunSnapshot(serial);
      check(settledSnap != null && settledSnap.cleared(), "prefixed key settled cleared=true");

      PartyMazeProgressStore reloaded = new PartyMazeProgressStore(db);
      check(reloaded.maxUnlockedStep(201, maze) == 2, "prefixed clear persisted step=2 in SQLite");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath.toString() + "-wal"));
      Files.deleteIfExists(Path.of(dbPath.toString() + "-shm"));
      Files.deleteIfExists(tmpDir);
    }
  }

  /** 判据 7：多人分处 S2/S3 静止超过 30 分钟不发生异扇区乒乓且正常触发 STALE_IDLE_TIMEOUT 回收。 */
  private static void testDifferentSectorsAntiPingPongAndIdleTimeout() {
    StageReferences.Maze baseMaze = makeMazeConfig(1, 0);
    StageReferences.Branch threeSectorBranch =
        new StageReferences.Branch("MazeSourceStage", "BossSector", List.of("S1", "S2", "S3"), Set.of());
    StageReferences.Maze maze =
        new StageReferences.Maze(
            baseMaze.id(),
            baseMaze.seconds(),
            baseMaze.openingPoints(),
            List.of(threeSectorBranch),
            baseMaze.steps(),
            baseMaze.rules());

    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(100_000_000_000L);
    AtomicLong clockMs = new AtomicLong(10_000_000L);
    Map<Integer, String> hashToId = Map.of(30001, "ParallelMaze_Stage", 30002, "MazeSourceStage");
    PartyRuntimeService parties =
        new PartyRuntimeService(
            sm,
            new RoomInviteLobbyService(),
            st -> true,
            (peer, pkt) -> {},
            null,
            hashToId,
            maze,
            null,
            s -> new PartyRuntimeService.MemberMazeEligibility(50_000L, 3),
            PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
            clockNs::get,
            clockMs::get);
    List<String> abortedReasons = new ArrayList<>();
    parties.setDungeonEventListener(
        new PartyDungeonSync.DungeonEventListener() {
          @Override
          public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
            abortedReasons.add(reason);
          }
        });

    Session alice = makeSession(sm, 301, "AliceSplit", "TownA");
    Session bob = makeSession(sm, 302, "BobSplit", "TownA");
    int serial =
        parties
            .createParty(alice, "SplitParty", "TownA", 30001, "ParallelMaze_Stage", 1, 4, "", false)
            .party()
            .partySerial();
    check(parties.invite(alice, "BobSplit").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "maze run started");

    alice.dungeonRunId("maze-split-1");
    alice.villageEntry(false);
    alice.currentStage("MazeSourceStage");
    alice.combatSector("S2");
    bob.dungeonRunId("maze-split-1");
    bob.villageEntry(false);
    bob.currentStage("MazeSourceStage");
    bob.combatSector("S3");

    // 前两次 2 秒 tick 依次观测到队长 S2 与队员 S3
    for (int i = 0; i < 2; i++) {
      clockNs.addAndGet(2_000_000_000L);
      clockMs.addAndGet(2_000L);
      parties.tickMaintenance();
    }
    var afterInitialSnap = parties.dungeonSync().getMazeRunSnapshot(serial);
    check(afterInitialSnap != null, "maze snapshot present after initial sector observation");
    int stableStageIndex = afterInitialSnap.currentStageIndex();
    check(stableStageIndex == 2, "expected stage index 2 after observing S2 and S3, got " + stableStageIndex);

    // 连续每 2 秒 tick 超过 RUN_MAX_IDLE_TTL_NS（30 分钟 = 900 次 2 秒 tick）
    int totalIdleTicks = (int) (PartyModels.RUN_MAX_IDLE_TTL_NS / 2_000_000_000L) + 2;
    boolean reclaimed = false;
    for (int i = 0; i < totalIdleTicks; i++) {
      clockNs.addAndGet(2_000_000_000L);
      clockMs.addAndGet(2_000L);
      int events = parties.tickMaintenance();
      var snap = parties.dungeonSync().getMazeRunSnapshot(serial);
      check(
          snap != null && snap.currentStageIndex() == stableStageIndex,
          "currentStageIndex must not ping-pong during idle ticks");
      if (!parties.dungeonSync().hasActiveRun(serial)) {
        check(events >= 1, "reclaim tick reports termination event");
        reclaimed = true;
        break;
      }
    }
    check(reclaimed, "split-sector idle maze run must be reclaimed by STALE_IDLE_TIMEOUT");
    check(
        abortedReasons.equals(List.of("STALE_IDLE_TIMEOUT")),
        "expected single STALE_IDLE_TIMEOUT abort, got: " + abortedReasons);
  }

  /** 判据 8：普通扇区清空按原版规则累计积分并开放 Boss，RouteSession 锁定单次 Boss 进入且单扇区耗尽安全返回 null。 */
  private static void testMazeScoringBossUnlockAndSingleSectorExhaustion() {
    StageReferences.Maze maze = makeMazeConfig(1, 0);
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(200_000_000_000L);
    AtomicLong clockMs = new AtomicLong(20_000_000L);
    Map<Integer, String> hashToId = Map.of(30001, "ParallelMaze_Stage", 30002, "MazeSourceStage");
    PartyRuntimeService parties =
        new PartyRuntimeService(
            sm,
            new RoomInviteLobbyService(),
            st -> true,
            (peer, pkt) -> {},
            null,
            hashToId,
            maze,
            null,
            s -> new PartyRuntimeService.MemberMazeEligibility(50_000L, 3),
            PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
            clockNs::get,
            clockMs::get);

    Session alice = makeSession(sm, 401, "AliceScore", "TownA");
    int serial =
        parties
            .createParty(alice, "ScoreParty", "TownA", 30001, "ParallelMaze_Stage", 1, 4, "", false)
            .party()
            .partySerial();
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "maze run started");

    alice.dungeonRunId("maze-score-1");
    alice.villageEntry(false);
    alice.currentStage("MazeSourceStage");
    alice.combatSector("S1");

    // 清空 S1 -> 按 clearPoints=50 计分，尚未达 openingPoints=100
    alice.clearedSectors().add("MazeSourceStage/S1");
    clockNs.addAndGet(2_000_000_000L);
    clockMs.addAndGet(2_000L);
    parties.tickMaintenance();
    var afterS1 = parties.dungeonSync().getMazeRunSnapshot(serial);
    check(
        afterS1 != null && afterS1.confirmedPoints() == 50 && !afterS1.bossUnlocked(),
        "clearing S1 grants clearPoints=50, got: " + (afterS1 == null ? "null" : afterS1.confirmedPoints()));

    // 重复 tick 不应重复计分
    clockNs.addAndGet(2_000_000_000L);
    clockMs.addAndGet(2_000L);
    parties.tickMaintenance();
    var afterRepeat = parties.dungeonSync().getMazeRunSnapshot(serial);
    check(afterRepeat != null && afterRepeat.confirmedPoints() == 50, "already-cleared S1 not double-counted");

    // 清空 S2 -> 再得 clearPoints=50，总计 100 >= openingPoints=100，开放并进入 BossSector
    alice.clearedSectors().add("MazeSourceStage/S2");
    clockNs.addAndGet(2_000_000_000L);
    clockMs.addAndGet(2_000L);
    parties.tickMaintenance();
    var afterS2 = parties.dungeonSync().getMazeRunSnapshot(serial);
    check(
        afterS2 != null
            && afterS2.confirmedPoints() == 100
            && afterS2.bossUnlocked()
            && "BossSector".equals(afterS2.currentSectorId()),
        "clearing S2 reaches openingPoints=100 and enters BossSector");

    // Boss 单次进入锁：重复进入 Boss 或随机推进均返回 null
    check(
        parties.dungeonSync().advanceMazeStage(serial, "BossSector", 0, clockMs.get() + 1_000L) == null,
        "boss sector cannot be re-entered explicitly");
    check(
        parties.dungeonSync().advanceMazeStage(serial, null, 0, clockMs.get() + 2_000L) == null,
        "boss sector cannot be re-entered via RouteSession.next");

    // 验证单扇区配置耗尽时安全返回 null 而不抛出异常
    StageReferences.Branch singleBranch =
        new StageReferences.Branch("MazeSourceStage", "BossSector", List.of("OnlyS1"), Set.of());
    StageReferences.Maze singleMaze =
        new StageReferences.Maze(
            maze.id(), maze.seconds(), maze.openingPoints(), List.of(singleBranch), maze.steps(), maze.rules());
    SessionManager sm2 = new SessionManager();
    PartyRuntimeService singleSvc =
        new PartyRuntimeService(
            sm2,
            new RoomInviteLobbyService(),
            st -> true,
            (peer, pkt) -> {},
            null,
            hashToId,
            singleMaze,
            null,
            s -> new PartyRuntimeService.MemberMazeEligibility(50_000L, 3),
            PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
            clockNs::get,
            clockMs::get);
    Session solo = makeSession(sm2, 402, "SoloExhaust", "TownA");
    int singleSerial =
        singleSvc
            .createParty(solo, "SingleSector", "TownA", 30001, "ParallelMaze_Stage", 1, 4, "", false)
            .party()
            .partySerial();
    check(singleSvc.setReady(solo, true).status() == Status.OK, "solo ready");
    check(singleSvc.startEnterWaiting(solo, 1).status() == Status.OK, "single-sector maze started");
    check(
        singleSvc.dungeonSync().advanceMazeStage(singleSerial, null, 20, clockMs.get() + 1_000L) != null,
        "first draw on single-sector route succeeds");
    check(
        singleSvc.dungeonSync().advanceMazeStage(singleSerial, null, 20, clockMs.get() + 2_000L) == null,
        "second normal draw on single-sector route safely returns null on IllegalStateException");
  }

  public static void main(String[] args) throws Exception {
    testFastClearWithinFiveMinutesDoesNotLockParty();
    testTouchMemberInDungeonSetsObservedFlag();
    testLongActiveRunBeyondThirtyMinutesNotAborted();
    testTrulyStuckRunAbortedAfterThirtyMinutes();
    testMazeEligibilityAndProgressPersistence();
    testCompositeListenersAndObserverLifecycle();
    testPrefixedBossClearKeyAndEarlyLatch();
    testDifferentSectorsAntiPingPongAndIdleTimeout();
    testMazeScoringBossUnlockAndSingleSectorExhaustion();
    System.out.println("PASS: PartyLifecycleObserverAndMazeRegression (all 9 cases)");
  }
}
