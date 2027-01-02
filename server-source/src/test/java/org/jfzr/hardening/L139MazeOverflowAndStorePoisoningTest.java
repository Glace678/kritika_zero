// 【模块职责】验证平行迷宫扇区去重封顶、饱和积分防 32 位溢出以及进度缓存防数据库瞬时故障毒化。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService、PartyDungeonSync 与 PartyMazeProgressStore 回归检查。
// 【线程模型与不变量】单线程隔离夹具配合临时 SQLite 文件，测试结束清理临时目录；严禁污染生产库或遗留缓存。
// 【修改后的验证入口】编译 server.jar 后运行 org.jfzr.hardening.L139MazeOverflowAndStorePoisoningTest 与 PartyLifecycleObserverAndMazeRegression。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyMazeProgressStore;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class L139MazeOverflowAndStorePoisoningTest {
  private static final String MAZE_STAGE = "ParallelMaze_Stage";
  private static final String SOURCE_STAGE = "MazeSourceStage";

  public static void main(String[] args) throws Exception {
    testSectorPingPongDedupAndCaps();
    testSaturatedPointsNoInt32Overflow();
    testStoreTransientDbFailureDoesNotPoisonCache();
    System.out.println("PASS: L139MazeOverflowAndStorePoisoningTest");
  }

  private static StageReferences.Maze makeMazeConfig(int maximumPoints, int clearPoints) {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    for (int step = 1; step <= 5; step++) {
      levels.put(
          step,
          new ParallelMazeRules.Step(70, step * 1000, "Boss" + step, 0L, 0L, Map.of(), Map.of()));
    }
    Map<Integer, ParallelMazeRules.Kind> kinds =
        Map.of(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 5), 1));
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
            List.of("BUFF_1", "BUFF_2", "BUFF_3", "BUFF_4", "BUFF_5"),
            0.5,
            1,
            0,
            clearPoints,
            20,
            maximumPoints);
    StageReferences.Branch branch =
        new StageReferences.Branch(SOURCE_STAGE, "BossSector", List.of("S1", "S2"), Set.of());
    return new StageReferences.Maze(
        MAZE_STAGE, 600, 100, List.of(branch), Set.of(1, 2, 3, 4, 5), rules);
  }

  private static Session makeSession(SessionManager sm, int charId, String name) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        100 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private record MazeFixture(
      PartyRuntimeService parties,
      PartyDungeonSync sync,
      AtomicLong clockMs,
      int partySerial) {}

  private static MazeFixture startActiveMazeRun(StageReferences.Maze maze) {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(10_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    Map<Integer, String> hashToId = Map.of(30001, MAZE_STAGE, 30002, SOURCE_STAGE);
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
            s -> new PartyRuntimeService.MemberMazeEligibility(60_000L, 5),
            PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
            clockNs::get,
            clockMs::get);
    Session alice = makeSession(sm, 1, "Alice");
    int serial =
        parties
            .createParty(alice, "MazeHardening", "TownA", 30001, MAZE_STAGE, 1, 4, "", false)
            .party()
            .partySerial();
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "maze run started");
    return new MazeFixture(parties, parties.dungeonSync(), clockMs, serial);
  }

  /** 场景 1：相邻扇区反复乒乓切换不得重复递增 stageIdx 或刷满 Buff，且合法推进与边界增量受控。 */
  private static void testSectorPingPongDedupAndCaps() {
    StageReferences.Maze maze = makeMazeConfig(500, 50);
    MazeFixture fx = startActiveMazeRun(maze);
    AtomicInteger advanceEvents = new AtomicInteger();
    fx.sync.setListener(
        new PartyDungeonSync.DungeonEventListener() {
          @Override
          public void onMazeStageAdvanced(
              PartyDungeonSync.RunSnapshot run, PartyDungeonSync.MazeRunSnapshot m) {
            advanceEvents.incrementAndGet();
          }
        });

    var init = fx.sync.getMazeRunSnapshot(fx.partySerial);
    check(init != null && init.currentStageIndex() == 0 && "S1".equals(init.currentSectorId()),
        "initial maze state must start at S1 stageIdx=0");
    int initBuffCount = init.selectedBuffs().size();
    check(initBuffCount >= 1 && initBuffCount <= 3, "initial buffs bounded by slot cap");

    // 首次进入新扇区 S2：stageIdx 递增为 1，允许按规则抽一次 Buff
    var firstS2 = fx.sync.advanceMazeStage(fx.partySerial, "S2", 40, fx.clockMs.addAndGet(1_000L));
    check(firstS2 != null && firstS2.currentStageIndex() == 1 && "S2".equals(firstS2.currentSectorId()),
        "first entry to S2 must increment stageIdx to 1");
    check(firstS2.confirmedPoints() == 40, "points should become 40");
    int buffsAfterFirstS2 = firstS2.selectedBuffs().size();
    check(buffsAfterFirstS2 <= 3, "buffs after S2 must stay within cap");

    // 负积分增量请求必须被忽略且不得扣减积分
    check(fx.sync.advanceMazeStage(fx.partySerial, "S1", -30, fx.clockMs.addAndGet(1_000L)) == null,
        "negative gainedPoints must be rejected");
    check(fx.sync.getMazeRunSnapshot(fx.partySerial).confirmedPoints() == 40,
        "negative gainedPoints must not deduct points");

    // 在 S1 与 S2 间反复往返切换 20 次（0 增量），stageIdx 与 Buff 均不得继续增长
    int eventsBeforePingPong = advanceEvents.get();
    for (int i = 0; i < 20; i++) {
      String target = (i % 2 == 0) ? "S1" : "S2";
      var snap = fx.sync.advanceMazeStage(fx.partySerial, target, 0, fx.clockMs.addAndGet(500L));
      check(snap != null, "revisiting valid sector returns snapshot");
      check(snap.currentStageIndex() == 1,
          "ping-pong revisit must keep stageIdx=1, got=" + snap.currentStageIndex());
      check(snap.selectedBuffs().size() == buffsAfterFirstS2,
          "ping-pong revisit must not grant extra buffs, got=" + snap.selectedBuffs().size());
      check(snap.confirmedPoints() == 40, "0-delta revisit must keep points unchanged");
    }
    check(advanceEvents.get() == eventsBeforePingPong,
        "no-op ping-pong revisits should not spam onMazeStageAdvanced");

    // 通过 Buff ID 选项在全部普通扇区已访问后继续刷 Buff 也不得生效
    var buffSpam = fx.sync.advanceMazeStage(fx.partySerial, "BUFF_5", 0, fx.clockMs.addAndGet(500L));
    check(buffSpam != null && buffSpam.currentStageIndex() == 1
            && buffSpam.selectedBuffs().size() == buffsAfterFirstS2,
        "buff option spam after all normal sectors visited must not add buffs or increment stageIdx");

    // 累计积分达到 openingPoints=100 后进入 BossSector（首次），stageIdx 封顶为 2
    var boss = fx.sync.advanceMazeStage(fx.partySerial, "BossSector", 60, fx.clockMs.addAndGet(1_000L));
    check(boss != null && boss.currentStageIndex() == 2 && "BossSector".equals(boss.currentSectorId()),
        "first entry to BossSector must reach capped stageIdx=2");
    check(boss.selectedBuffs().size() <= 3, "buffs after BossSector must remain <= cap 3");
    int buffsAfterBoss = boss.selectedBuffs().size();

    // 重复进入 BossSector 不得突破 stageIdx=2 或继续加 Buff
    var bossAgain = fx.sync.advanceMazeStage(fx.partySerial, "BossSector", 0, fx.clockMs.addAndGet(1_000L));
    check(bossAgain != null && bossAgain.currentStageIndex() == 2
            && bossAgain.selectedBuffs().size() == buffsAfterBoss,
        "re-entering BossSector must not exceed stageIdx=2 or grant extra buffs");
  }

  /** 场景 2：超大积分增量在 advanceMazeStage 与 settleMazeRun 中饱和至上限 / Integer.MAX_VALUE 不回绕。 */
  private static void testSaturatedPointsNoInt32Overflow() {
    // 子用例 A：maximumPoints = Integer.MAX_VALUE，模拟探针 P25 超大增量与结算加分
    StageReferences.Maze maxCapMaze = makeMazeConfig(Integer.MAX_VALUE, 500);
    MazeFixture fxMax = startActiveMazeRun(maxCapMaze);

    var s1 = fxMax.sync.advanceMazeStage(fxMax.partySerial, "S2", 50, fxMax.clockMs.addAndGet(1_000L));
    check(s1 != null && s1.confirmedPoints() == 50, "initial +50 points");

    var overflowAttempt =
        fxMax.sync.advanceMazeStage(fxMax.partySerial, "S1", Integer.MAX_VALUE, fxMax.clockMs.addAndGet(1_000L));
    check(overflowAttempt != null && overflowAttempt.confirmedPoints() == Integer.MAX_VALUE,
        "50 + Integer.MAX_VALUE must saturate at Integer.MAX_VALUE, got="
            + (overflowAttempt == null ? "null" : overflowAttempt.confirmedPoints()));
    check(overflowAttempt.confirmedPoints() > 0, "confirmedPoints must never wrap negative");

    // 结算叠加 clearPoints=500 仍饱和在 Integer.MAX_VALUE，不得回绕为负数
    var settledMax = fxMax.sync.settleMazeRun(fxMax.partySerial, true, fxMax.clockMs.addAndGet(1_000L));
    check(settledMax != null && settledMax.confirmedPoints() == Integer.MAX_VALUE,
        "settleMazeRun clearBonus at Integer.MAX_VALUE must saturate without wrap, got="
            + (settledMax == null ? "null" : settledMax.confirmedPoints()));

    // 子用例 B：有限 maximumPoints = 500，叠加 Integer.MAX_VALUE 也必须夹紧至 500 而非溢出变负
    StageReferences.Maze finiteCapMaze = makeMazeConfig(500, 50);
    MazeFixture fxFinite = startActiveMazeRun(finiteCapMaze);
    var p1 = fxFinite.sync.advanceMazeStage(fxFinite.partySerial, "S2", 100, fxFinite.clockMs.addAndGet(1_000L));
    check(p1 != null && p1.confirmedPoints() == 100, "finite cap +100");
    var p2 = fxFinite.sync.advanceMazeStage(
        fxFinite.partySerial, "S1", Integer.MAX_VALUE, fxFinite.clockMs.addAndGet(1_000L));
    check(p2 != null && p2.confirmedPoints() == 500,
        "100 + Integer.MAX_VALUE with max=500 must clamp to 500 without wrap, got="
            + (p2 == null ? "null" : p2.confirmedPoints()));
  }

  /** 场景 3：数据库瞬时异常返回基线但不毒化缓存，恢复后立即可读真实层数；合法新角色仍缓存基线。 */
  private static void testStoreTransientDbFailureDoesNotPoisonCache() throws Exception {
    StageReferences.Maze maze = makeMazeConfig(500, 50);
    Path tmpDir = Files.createTempDirectory("l139-maze-store-");
    Path dbPath = tmpDir.resolve("maze_progress.db");
    Path backupPath = tmpDir.resolve("maze_progress.db.bak");
    try (Database db = new Database(dbPath.toString())) {
      // 1. 预先写入角色 101 已解锁第 5 层
      PartyMazeProgressStore seeder = new PartyMazeProgressStore(db);
      seeder.ensureSchema();
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "INSERT INTO party_maze_progress(character_id, max_unlocked_step, updated_at) VALUES (?, ?, ?)")) {
        ps.setInt(1, 101);
        ps.setInt(2, 5);
        ps.setLong(3, 1_000_000L);
        ps.executeUpdate();
      }

      // 2. 创建新的 store 实例，在首次读取前制造数据库文件瞬时损坏（触发 SQLException）
      PartyMazeProgressStore store = new PartyMazeProgressStore(db);
      Files.move(dbPath, backupPath, StandardCopyOption.REPLACE_EXISTING);
      Files.writeString(dbPath, "CORRUPTED_TRANSIENT_SQLITE_BYTES", StandardCharsets.UTF_8);

      int degradedStep = store.maxUnlockedStep(101, maze);
      check(degradedStep == 1,
          "during transient DB failure, maxUnlockedStep should degrade to baseline 1, got=" + degradedStep);

      // 3. 恢复数据库文件，同一 store 实例下一次读取必须立刻拉取真实层数 5（证明未缓存故障值 1）
      Files.move(backupPath, dbPath, StandardCopyOption.REPLACE_EXISTING);
      int recoveredStep = store.maxUnlockedStep(101, maze);
      check(recoveredStep == 5,
          "after DB recovery, maxUnlockedStep must read real step 5 instead of poisoned 1, got=" + recoveredStep);

      // 4. 合法新角色（角色 202，库中无记录）首次读取应返回并缓存基线 1，避免反复查库
      int newbieStep = store.maxUnlockedStep(202, maze);
      check(newbieStep == 1, "new character without DB row should get baseline 1");
      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "INSERT INTO party_maze_progress(character_id, max_unlocked_step, updated_at) VALUES (?, ?, ?)")) {
        ps.setInt(1, 202);
        ps.setInt(2, 4);
        ps.setLong(3, 2_000_000L);
        ps.executeUpdate();
      }
      check(store.maxUnlockedStep(202, maze) == 1,
          "legitimate new character baseline 1 must be cached to avoid repeated DB queries");

      // 5. recordClear 单调合并：高层数不得被低层数通关覆盖
      int afterLowClear = store.recordClear(101, maze, 1, true, 3_000_000L);
      check(afterLowClear == 5,
          "clearing lower step 1 must not regress cached/persisted step 5, got=" + afterLowClear);
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(backupPath);
      Files.deleteIfExists(Path.of(dbPath.toString() + "-wal"));
      Files.deleteIfExists(Path.of(dbPath.toString() + "-shm"));
      Files.deleteIfExists(tmpDir);
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }
}
