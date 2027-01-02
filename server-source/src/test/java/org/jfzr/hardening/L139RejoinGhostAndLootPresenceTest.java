// 【模块职责】验证断线超期重连即时驱逐、队长顺延、副本在场与存活门禁及迷宫通关资格过滤（探针 P20/P21）。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService、PartyDungeonSync 与 PartyMazeProgressStore；断言全量门禁与并发不变量。
// 【线程模型与不变量】注入确定性纳秒/毫秒时钟控制宽限与维护周期；临时 SQLite 数据库落在系统临时目录并在 finally 清理。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 PartyState、PartyRuntimeService 或 PartyDungeonSync 门禁逻辑后须回归本测试与全量 L139*Test。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyMazeProgressStore;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class L139RejoinGhostAndLootPresenceTest {
  private static final long GRACE_MS = PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }

  private static Session makeSession(
      SessionManager sm, int charId, int playerSerial, String name, String stage) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId + "-" + playerSerial, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(playerSerial);
    s.villageEntry(true);
    s.currentStage(stage);
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        playerSerial, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void dropSession(SessionManager sm, Session s) {
    s.revoke();
    if (s.channel().isOpen()) {
      s.channel().close().syncUninterruptibly();
    }
    sm.remove(s);
  }

  private static void enterDungeon(Session s, String runId, String stageId) {
    s.dungeonRunId(runId);
    s.villageEntry(false);
    s.currentStage(stageId);
    s.combatPlayerHp(1000.0);
  }

  private static void returnToTown(Session s, String townStage) {
    s.dungeonRunId(null);
    s.villageEntry(true);
    s.currentStage(townStage);
  }

  private static void verifyLockFreeRead(PartyRuntimeService parties, int serial) {
    try {
      CompletableFuture.supplyAsync(() -> parties.getPartyInfo(serial))
          .get(2, TimeUnit.SECONDS);
    } catch (Exception ex) {
      throw new AssertionError("PartyState lock held during callback", ex);
    }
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

  private record DuoFixture(
      SessionManager sessions,
      PartyRuntimeService parties,
      Map<Integer, List<Integer>> rxOps,
      AtomicLong clockNs,
      AtomicLong clockMs,
      Session alice,
      Session bob,
      int serial,
      String runId) {
    void advanceMs(long deltaMs) {
      clockMs.addAndGet(deltaMs);
      clockNs.addAndGet(deltaMs * 1_000_000L);
    }
  }

  private static DuoFixture createDuoActiveRun(LootRule lootRule) {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Integer>> rxOps = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(10_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rxOps.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt.opcode()),
        null,
        Map.of(),
        null,
        null,
        null,
        GRACE_MS,
        clockNs::get,
        clockMs::get);
    Session alice = makeSession(sm, 1, 101, "Alice", "TownA");
    Session bob = makeSession(sm, 2, 102, "Bob", "TownA");
    var created = parties.createParty(alice, "P20P21", "TownA", 101, "DungeonA", 1, 4, "", false);
    check(created.status() == Status.OK, "createParty ok");
    check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob ok");
    check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept ok");
    check(parties.setLootRule(alice, lootRule).status() == Status.OK, "setLootRule ok");
    check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
    check(parties.startEnterWaiting(alice, 0).status() == Status.OK, "startEnterWaiting ok");
    int serial = created.party().partySerial();
    PartyDungeonSync.RunSnapshot snap = parties.dungeonSync().snapshot(serial);
    check(snap != null && parties.dungeonSync().hasActiveRun(serial), "active run started");
    enterDungeon(alice, snap.runId(), "DungeonA");
    enterDungeon(bob, snap.runId(), "DungeonA");
    rxOps.values().forEach(List::clear);
    return new DuoFixture(sm, parties, rxOps, clockNs, clockMs, alice, bob, serial, snap.runId());
  }

  /** 场景 1（P20）：超期重连即时驱逐，杜绝幽灵占位、白嫖掉落与副本回收卡死。 */
  private static void testP20ExpiredRejoinEvictsGhostAndUnblocksRunCompletion() {
    DuoFixture f = createDuoActiveRun(LootRule.ROUND_ROBIN);
    List<String> completedRuns = new CopyOnWriteArrayList<>();
    f.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        verifyLockFreeRead(f.parties, f.serial);
        completedRuns.add(run.runId());
      }
    });

    dropSession(f.sessions, f.bob);
    f.parties.onDisconnect(f.bob);
    f.advanceMs(GRACE_MS + 5_000L);

    Session bobLate = makeSession(f.sessions, 2, 202, "Bob", "TownA");
    var rejoin = f.parties.tryRejoinActiveRun(bobLate);
    check(!rejoin.rejoined() && "REJOIN_EXPIRED_OR_UNAVAILABLE".equals(rejoin.message()),
        "expired tryRejoinActiveRun rejected");
    PartySnapshot partyAfter = f.parties.getPartyInfo(f.serial);
    check(partyAfter != null && partyAfter.members().size() == 1
        && partyAfter.members().get(0).characterId() == 1,
        "bobStillInParty must be false: Bob immediately evicted from party.members");
    check(f.parties.getMyPartyInfo(2) == null, "Bob removed from byMember mapping");
    check(f.parties.dungeonSync().disconnectedMembers(f.serial).isEmpty(),
        "disconnectedMembers cleared");
    check(f.rxOps.getOrDefault(1, List.of()).contains(PartyModels.OP_S2C_LEAVE),
        "Alice notified with OP_S2C_LEAVE on Bob expired eviction");

    for (int i = 0; i < 4; i++) {
      var drop = f.parties.dungeonSync().assignDrop(f.serial, "p20-drop-" + i, "Gem", 1, 1);
      check(drop != null && drop.ownerCharId() == 1,
          "bobWonDrop must be false: evicted Bob never wins drops");
    }
    check(f.parties.dungeonSync().assignDrop(f.serial, "p20-bob-kill", "Gem", 1, 2) == null,
        "evicted Bob cannot trigger assignDrop");

    returnToTown(f.alice, "TownA");
    f.parties.notifyMemberStageChanged(f.alice, "TownA", true);
    check(!f.parties.dungeonSync().hasActiveRun(f.serial),
        "runStuckAfterAliceReturn must be false: run completes immediately when Alice returns");
    check(completedRuns.size() == 1 && f.runId.equals(completedRuns.get(0)),
        "onRunCompleted fired once after Alice returned");

    // 子场景：Alice 先回城，随后 Bob 超期重连触发驱逐并立即回收活跃副本。
    DuoFixture f2 = createDuoActiveRun(LootRule.ROUND_ROBIN);
    List<String> completedRuns2 = new CopyOnWriteArrayList<>();
    f2.parties.setDungeonEventListener(new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        verifyLockFreeRead(f2.parties, f2.serial);
        completedRuns2.add(run.runId());
      }
    });
    dropSession(f2.sessions, f2.bob);
    f2.parties.onDisconnect(f2.bob);
    returnToTown(f2.alice, "TownA");
    f2.parties.notifyMemberStageChanged(f2.alice, "TownA", true);
    check(f2.parties.dungeonSync().hasActiveRun(f2.serial),
        "run stays active during Bob grace window before expiry");
    f2.advanceMs(GRACE_MS + 5_000L);
    Session bobLate2 = makeSession(f2.sessions, 2, 203, "Bob", "TownA");
    check(!f2.parties.tryRejoinActiveRun(bobLate2).rejoined(), "late Bob2 rejected");
    check(!f2.parties.dungeonSync().hasActiveRun(f2.serial),
        "run reclaimed immediately once last in-dungeon expired member is evicted");
    check(completedRuns2.size() == 1 && f2.runId.equals(completedRuns2.get(0)),
        "onRunCompleted fired outside lock upon expired member eviction");
  }

  /** 场景 2（P20）：队长超期重连自动顺延给在线成员，全员失活时安全解散；宽限期内正常重连不受影响。 */
  private static void testP20ExpiredLeaderRejoinHandsOverAndGraceRejoinPreserved() {
    DuoFixture f = createDuoActiveRun(LootRule.ROUND_ROBIN);
    dropSession(f.sessions, f.alice);
    f.parties.onDisconnect(f.alice);
    f.advanceMs(GRACE_MS + 2_000L);

    Session aliceLate = makeSession(f.sessions, 1, 301, "Alice", "TownA");
    var lateRes = f.parties.tryRejoinActiveRun(aliceLate);
    check(!lateRes.rejoined(), "expired leader Alice rejected");
    PartySnapshot after = f.parties.getPartyInfo(f.serial);
    check(after != null && after.members().size() == 1 && after.leaderCharId() == 2,
        "expired leader Alice evicted and Bob promoted to leader");
    check(f.parties.getMyPartyInfo(1) == null, "expired leader Alice removed from byMember");
    check(f.rxOps.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_LEAVE)
        && f.rxOps.getOrDefault(2, List.of()).contains(PartyModels.OP_S2C_SET_LEADER),
        "Bob received OP_S2C_LEAVE and OP_S2C_SET_LEADER");

    // 宽限期内正常重连保持原样。
    DuoFixture fGrace = createDuoActiveRun(LootRule.ROUND_ROBIN);
    dropSession(fGrace.sessions, fGrace.bob);
    fGrace.parties.onDisconnect(fGrace.bob);
    fGrace.advanceMs(30_000L);
    Session bobInGrace = makeSession(fGrace.sessions, 2, 302, "Bob", "DungeonA");
    enterDungeon(bobInGrace, fGrace.runId, "DungeonA");
    var okRes = fGrace.parties.tryRejoinActiveRun(bobInGrace);
    check(okRes.rejoined() && okRes.party() != null && okRes.party().members().size() == 2,
        "normal within-grace tryRejoinActiveRun preserved");
  }

  /** 场景 3（P21）：城镇/离线/非匹配关卡队员不参与轮询或队长掉落，无合格成员时按无归属安全处理。 */
  private static void testP21TownAndOfflineMembersExcludedFromDrops() {
    DuoFixture rr = createDuoActiveRun(LootRule.ROUND_ROBIN);
    // 队长 Alice 返回城镇，仅 Bob 在副本内。
    returnToTown(rr.alice, "TownA");
    rr.parties.notifyMemberStageChanged(rr.alice, "TownA", true);
    for (int i = 0; i < 6; i++) {
      var d = rr.parties.dungeonSync().assignDrop(rr.serial, "p21-rr-" + i, "Ruby", 1, 2);
      check(d != null && d.ownerCharId() == 2,
          "townLeaderStoleDrop must be false (ROUND_ROBIN): only in-dungeon Bob receives drop");
    }

    // 即使未调用 notifyMemberStageChanged，仅凭会话停留在城镇关卡也不得抢占 LEADER_MASTER 掉落。
    DuoFixture lm = createDuoActiveRun(LootRule.LEADER_MASTER);
    returnToTown(lm.alice, "TownA");
    for (int i = 0; i < 4; i++) {
      var d = lm.parties.dungeonSync().assignDrop(lm.serial, "p21-lm-" + i, "Crown", 1, 2);
      check(d != null && d.ownerCharId() == 2,
          "townLeaderStoleDrop must be false (LEADER_MASTER): town leader skipped in favor of Bob");
    }

    // 全员均在城镇（无合格在场成员）时按无归属（ownerCharId == 0）安全处理，不崩溃且不白嫖。
    returnToTown(lm.bob, "TownA");
    var unowned = lm.parties.dungeonSync().assignDrop(lm.serial, "p21-none", "Relic", 1, 2);
    check(unowned != null && unowned.ownerCharId() == 0 && unowned.freeForAll(),
        "no eligible in-dungeon member falls back safely to unowned (ownerCharId=0)");

    // 正向：在线且在场的双人队伍仍按原版 ROUND_ROBIN 轮询分配。
    DuoFixture normal = createDuoActiveRun(LootRule.ROUND_ROBIN);
    var n1 = normal.parties.dungeonSync().assignDrop(normal.serial, "norm-1", "Sword", 1, 1);
    var n2 = normal.parties.dungeonSync().assignDrop(normal.serial, "norm-2", "Ring", 1, 2);
    check(n1 != null && n1.ownerCharId() == 1 && n2 != null && n2.ownerCharId() == 2,
        "normal online in-dungeon ROUND_ROBIN cycles [1, 2]");
  }

  /** 场景 4（P21）：死亡与非在场角色伤害拦截、复活恢复参战，以及拦截过期 Boss 通关绕过。 */
  private static void testP21DeadDamageBlockedReviveWorksAndStaleBossBlocked() throws Exception {
    DuoFixture f = createDuoActiveRun(LootRule.FREE_FOR_ALL);
    PartyDungeonSync ds = f.parties.dungeonSync();
    ds.advanceWave(f.serial, 1, Map.of(9001, 1000L));

    // Bob 死亡（vitals hp=0）-> 无法造成伤害。
    ds.syncMemberVitals(f.serial, 2, 0L, 1000L, 0, 500);
    f.bob.combatPlayerHp(0.0);
    check(ds.applyMonsterDamage(f.serial, 9001, 250L, 2) == null,
        "deadDealtDmg must be false: dead Bob cannot deal monster damage");
    check(ds.snapshot(f.serial).monsters().get(9001).hp() == 1000L,
        "monster HP unchanged after dead attacker attempt");

    // Bob 复活后恢复正常参战。
    ds.syncMemberVitals(f.serial, 2, 800L, 1000L, 300, 500);
    f.bob.combatPlayerHp(800.0);
    var hit = ds.applyMonsterDamage(f.serial, 9001, 250L, 2);
    check(hit != null && hit.hp() == 750L, "revived in-dungeon Bob deals damage normally");

    // Alice 回到城镇后无法对副本怪物造成伤害。
    returnToTown(f.alice, "TownA");
    f.parties.notifyMemberStageChanged(f.alice, "TownA", true);
    check(ds.applyMonsterDamage(f.serial, 9001, 200L, 1) == null,
        "town member Alice cannot deal monster damage");
    check(ds.snapshot(f.serial).monsters().get(9001).hp() == 750L,
        "monster HP unchanged after town attacker attempt");

    // 迷宫过期 Boss 通关绕过拦截（staleBossBypass == false）。
    StageReferences.Maze maze = makeMazeConfig();
    Path tmpDir = Files.createTempDirectory("l139-stale-boss-");
    Path dbPath = tmpDir.resolve("stale_boss.db");
    try (Database db = new Database(dbPath.toString())) {
      PartyMazeProgressStore store = new PartyMazeProgressStore(db);
      SessionManager sm = new SessionManager();
      AtomicLong clockNs = new AtomicLong(50_000_000_000L);
      AtomicLong clockMs = new AtomicLong(5_000_000L);
      PartyRuntimeService parties = new PartyRuntimeService(
          sm,
          new RoomInviteLobbyService(),
          st -> true,
          (peer, pkt) -> {},
          null,
          Map.of(30001, "ParallelMaze_Stage", 30002, "MazeSourceStage"),
          maze,
          null,
          s -> new PartyRuntimeService.MemberMazeEligibility(
              50_000L, store.maxUnlockedStep(s.characterId(), maze)),
          null,
          GRACE_MS,
          clockNs::get,
          clockMs::get,
          s -> new PartyModels.MemberProfile(
              s.account(), 1, 70, 1000L, 1000L, 500, 500, 50_000L, 0, 0, 0, 0, false),
          store,
          false);
      Session alice = makeSession(sm, 101, 1101, "Alice", "TownA");
      int serial = parties
          .createParty(alice, "MazeStale", "TownA", 30001, "ParallelMaze_Stage", 1, 4, "", false)
          .party().partySerial();

      // 预置上一轮遗留的 BossSector 通关记录，再开启新一轮迷宫但不重新击杀 Boss。
      alice.clearedSectors().add("BossSector");
      check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
      check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "start maze step 1");
      enterDungeon(alice, "maze-stale-1", "ParallelMaze_Stage");
      clockNs.addAndGet(2_000_000_000L);
      clockMs.addAndGet(2_000L);
      parties.tickMaintenance();

      returnToTown(alice, "TownA");
      clockNs.addAndGet(2_000_000_000L);
      clockMs.addAndGet(2_000L);
      parties.tickMaintenance();
      var settled = parties.dungeonSync().getMazeRunSnapshot(serial);
      check(settled != null && !settled.cleared(),
          "staleBossBypass must be false: pre-existing BossSector cannot clear new maze run");
      check(store.maxUnlockedStep(101, maze) == 1,
          "stale boss clear must not advance unlocked maze step");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath.toString() + "-wal"));
      Files.deleteIfExists(Path.of(dbPath.toString() + "-shm"));
      Files.deleteIfExists(tmpDir);
    }
  }

  /** 场景 5（P21）：离线与纯城镇队员在迷宫通关结算时不获得层数推进。 */
  private static void testP21DisconnectedAndTownMembersSkipMazeClearProgress() throws Exception {
    StageReferences.Maze maze = makeMazeConfig();
    Path tmpDir = Files.createTempDirectory("l139-maze-clear-");
    Path dbPath = tmpDir.resolve("maze_clear.db");
    try (Database db = new Database(dbPath.toString())) {
      PartyMazeProgressStore store = new PartyMazeProgressStore(db);
      SessionManager sm = new SessionManager();
      AtomicLong clockNs = new AtomicLong(60_000_000_000L);
      AtomicLong clockMs = new AtomicLong(6_000_000L);
      PartyRuntimeService parties = new PartyRuntimeService(
          sm,
          new RoomInviteLobbyService(),
          st -> true,
          (peer, pkt) -> {},
          null,
          Map.of(30001, "ParallelMaze_Stage", 30002, "MazeSourceStage"),
          maze,
          null,
          s -> new PartyRuntimeService.MemberMazeEligibility(
              50_000L, store.maxUnlockedStep(s.characterId(), maze)),
          null,
          GRACE_MS,
          clockNs::get,
          clockMs::get,
          s -> new PartyModels.MemberProfile(
              s.account(), 1, 70, 1000L, 1000L, 500, 500, 50_000L, 0, 0, 0, 0, false),
          store,
          false);

      Session alice = makeSession(sm, 101, 1101, "Alice", "TownA");
      Session bob = makeSession(sm, 102, 1102, "Bob", "TownA");
      Session carol = makeSession(sm, 103, 1103, "Carol", "TownA");
      int serial = parties
          .createParty(alice, "Maze3", "TownA", 30001, "ParallelMaze_Stage", 1, 4, "", false)
          .party().partySerial();
      check(parties.invite(alice, "Bob").status() == Status.OK, "invite Bob");
      check(parties.respondInvite(bob, 0).status() == Status.OK, "Bob accept");
      check(parties.invite(alice, "Carol").status() == Status.OK, "invite Carol");
      check(parties.respondInvite(carol, 0).status() == Status.OK, "Carol accept");
      check(parties.setReady(alice, true).status() == Status.OK, "Alice ready");
      check(parties.setReady(bob, true).status() == Status.OK, "Bob ready");
      check(parties.setReady(carol, true).status() == Status.OK, "Carol ready");
      check(parties.startEnterWaiting(alice, 1).status() == Status.OK, "maze step 1 started");

      // 仅 Alice 实际入本参战；Bob 断线处于宽限期；Carol 始终停留在城镇。
      enterDungeon(alice, "maze-run-real", "ParallelMaze_Stage");
      dropSession(sm, bob);
      parties.onDisconnect(bob);

      clockNs.addAndGet(2_000_000_000L);
      clockMs.addAndGet(2_000L);
      parties.tickMaintenance();

      alice.clearedSectors().add("BossSector");
      clockNs.addAndGet(5_000_000_000L);
      clockMs.addAndGet(5_000L);
      parties.tickMaintenance();

      returnToTown(alice, "TownA");
      clockNs.addAndGet(2_000_000_000L);
      clockMs.addAndGet(2_000L);
      check(parties.tickMaintenance() == 1, "maze run settled on Alice return");
      var settled = parties.dungeonSync().getMazeRunSnapshot(serial);
      check(settled != null && settled.cleared(), "maze run settled as cleared");

      check(store.maxUnlockedStep(101, maze) == 2,
          "online participating Alice unlocked maze step 2");
      check(store.maxUnlockedStep(102, maze) == 1,
          "discGotMazeClear must be false: disconnected Bob stays at step 1");
      check(store.maxUnlockedStep(103, maze) == 1,
          "town-only Carol must not advance maze step");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(Path.of(dbPath.toString() + "-wal"));
      Files.deleteIfExists(Path.of(dbPath.toString() + "-shm"));
      Files.deleteIfExists(tmpDir);
    }
  }

  /** 1000 次并发入队/退队/掉线/超期重连演练：幽灵队员与双队重叠计数严格为 0。 */
  private static void testConcurrent1000OpsZeroGhostsZeroOverlaps() throws Exception {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> {},
        null,
        Map.of(),
        null,
        null,
        null,
        2_000L,
        clockNs::get,
        clockMs::get);

    int playerCount = 12;
    Session[] activeSessions = new Session[playerCount];
    AtomicInteger serialGen = new AtomicInteger(2000);
    for (int i = 0; i < playerCount; i++) {
      activeSessions[i] = makeSession(sm, i + 1, serialGen.incrementAndGet(), "P" + (i + 1), "TownA");
    }

    int threads = 8;
    int opsPerThread = 125; // 8 * 125 = 1000 ops
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);
    List<Throwable> errors = new CopyOnWriteArrayList<>();

    for (int t = 0; t < threads; t++) {
      pool.submit(() -> {
        try {
          start.await();
          ThreadLocalRandom rng = ThreadLocalRandom.current();
          for (int k = 0; k < opsPerThread; k++) {
            int idx = rng.nextInt(playerCount);
            int peerIdx = rng.nextInt(playerCount);
            Session s = activeSessions[idx];
            Session peer = activeSessions[peerIdx];
            switch (rng.nextInt(8)) {
              case 0 -> parties.createParty(s, "S" + idx, "TownA", 1, "DungeonA", 1, 4, "", true);
              case 1 -> parties.requestJoinParty(s, peer.account(), "");
              case 2 -> {
                parties.setReady(s, true);
                parties.startEnterWaiting(s, 0);
              }
              case 3 -> parties.leave(s);
              case 4 -> {
                int charId = idx + 1;
                Session old = activeSessions[idx];
                dropSession(sm, old);
                parties.onDisconnect(old);
                activeSessions[idx] = makeSession(
                    sm, charId, serialGen.incrementAndGet(), "P" + charId, "TownA");
              }
              case 5 -> parties.tryRejoinActiveRun(activeSessions[idx]);
              case 6 -> {
                clockMs.addAndGet(500L);
                clockNs.addAndGet(500_000_000L);
                parties.tickMaintenance();
              }
              default -> parties.disbandParty(s);
            }
          }
        } catch (Throwable ex) {
          errors.add(ex);
        }
      });
    }
    start.countDown();
    pool.shutdown();
    check(pool.awaitTermination(30, TimeUnit.SECONDS), "concurrent stress pool terminated");
    check(errors.isEmpty(), "0 uncaught exceptions during 1000 concurrent ops: " + errors);

    clockMs.addAndGet(10_000L);
    clockNs.addAndGet(10_000_000_000L);
    parties.tickMaintenance();

    Set<Integer> seenChars = new HashSet<>();
    Set<Integer> checkedParties = new HashSet<>();
    int ghostCount = 0;
    int overlapCount = 0;
    for (int charId = 1; charId <= playerCount; charId++) {
      PartySnapshot snap = parties.getMyPartyInfo(charId);
      if (snap == null || !checkedParties.add(snap.partySerial())) {
        continue;
      }
      for (MemberSnapshot m : snap.members()) {
        if (!seenChars.add(m.characterId())) {
          overlapCount++;
        }
        PartySnapshot reverse = parties.getMyPartyInfo(m.characterId());
        if (reverse == null || reverse.partySerial() != snap.partySerial()) {
          ghostCount++;
        }
      }
    }
    check(ghostCount == 0, "ghostCount must be 0, got " + ghostCount);
    check(overlapCount == 0, "overlapCount must be 0, got " + overlapCount);
  }

  public static void main(String[] args) throws Exception {
    testP20ExpiredRejoinEvictsGhostAndUnblocksRunCompletion();
    testP20ExpiredLeaderRejoinHandsOverAndGraceRejoinPreserved();
    testP21TownAndOfflineMembersExcludedFromDrops();
    testP21DeadDamageBlockedReviveWorksAndStaleBossBlocked();
    testP21DisconnectedAndTownMembersSkipMazeClearProgress();
    testConcurrent1000OpsZeroGhostsZeroOverlaps();
    System.out.println("PASS: L139RejoinGhostAndLootPresenceTest (all 6 suites)");
  }
}
