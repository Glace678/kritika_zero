/* 【模块职责】实弹复现 L096 波次 NO_CAPACITY 卡死与结算 SQLITE_BUSY 丢奖场景，并验证防线胶囊生效。
 * 【上游入口与下游输出】独立运行 main 入口，使用真实 StageWaveEngine/StageCombatState 验证重评估与令牌归还。
 * 【线程模型与不变量】本地嵌入式频道与内存状态验证，不写磁盘数据库、不连外服、不修改既有波次配置。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 L096_WaveAndSettlementGuard 行为时同步扩充失败边界与幂等断言。
 */

package org.jfzr.loadlab;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.redteam.guards.L096_WaveAndSettlementGuard;
import org.jfzr.redteam.guards.L096_WaveAndSettlementGuard.SettlementOutcome;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageGraph.Condition;
import org.jfzr.world.stage.StageGraph.Key;
import org.jfzr.world.stage.StageGraph.Pool;
import org.jfzr.world.stage.StageGraph.Population;
import org.jfzr.world.stage.StageGraph.Trigger;
import org.jfzr.world.stage.StageWaveEngine;
import org.jfzr.world.stage.StageWaveEngine.Facts;
import org.jfzr.world.stage.StageWaveEngine.Reason;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.jfzr.world.stage.WaveDependencies;

public final class L096_WaveAndSettlementGuardTest {
  private static final long SECOND = 1_000_000_000L;
  private static final Key WAVE_KEY = new Key(0, 0);

  private L096_WaveAndSettlementGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifyNoCapacityRecoveryReleasesClearGate();
    verifyWaveQueueDeduplicationLimitsAndReentrancy();
    verifySettlementRetryOnTransientSqliteBusy();
    verifySettlementExhaustionAndConfigExceptionNonRetryable();
    System.out.println("L096_WAVE_AND_SETTLEMENT_GUARD_TEST all scenarios passed");
  }

  private static void verifyNoCapacityRecoveryReleasesClearGate() {
    var guard = new L096_WaveAndSettlementGuard();
    var engine = buildCapacityLimitedEngine(2);
    String roomId = "run-l096/Sector01";
    int[] activeMonsters = {2};
    Map<String, Integer> deaths = new LinkedHashMap<>();

    // 1. 活怪达到 maxActive=2，波次计划返回 NO_CAPACITY 且 retryAfterNanos=0
    var rejected = engine.plan(WAVE_KEY, new Facts(SECOND, activeMonsters[0], 0, deaths, false, Map.of()), () -> 0.0);
    require(rejected.reason() == Reason.NO_CAPACITY, "expected NO_CAPACITY when active==maxActive");
    require(rejected.retryAfterNanos() == 0L, "NO_CAPACITY must have retryAfterNanos==0");
    require(engine.completed(WAVE_KEY) == 0, "rejected wave must not advance completion");

    // 无防线时该前沿波次一直未完成（等价于 blocksClear 持续为 true）
    require(isFrontWaveBlockingClear(engine, WAVE_KEY), "uncommitted wave must keep blocksClear=true");

    // 2. 接入防线记录非 TIME 挂起键
    require(guard.recordDeferredWave(roomId, WAVE_KEY, rejected.reason()), "guard must record NO_CAPACITY key");
    require(guard.pendingCount(roomId) == 1, "pending queue must hold 1 deferred key");

    // 3. 模拟击杀清怪：活怪数下降至 0，怪物死亡回调触发事件循环重评估
    activeMonsters[0] = 0;
    deaths.put("TestMob", 2);
    int reevaluated = guard.reevaluateDeferredWaves(roomId, key -> {
      var retryPlan = engine.plan(key, new Facts(2 * SECOND, activeMonsters[0], 0, deaths, false, Map.of()), () -> 0.0);
      if (retryPlan.ready()) {
        engine.commit(retryPlan);
      } else {
        guard.recordDeferredWave(roomId, key, retryPlan.reason());
      }
    });
    require(reevaluated == 1, "expected 1 deferred wave key to be reevaluated");
    require(engine.completed(WAVE_KEY) == 1, "deferred wave must commit after active drops");
    require(!isFrontWaveBlockingClear(engine, WAVE_KEY), "committed wave must release blocksClear");
    require(guard.pendingCount(roomId) == 0, "pending queue must be empty after recovery");
  }

  private static void verifyWaveQueueDeduplicationLimitsAndReentrancy() {
    var guard = new L096_WaveAndSettlementGuard(2, 2, 40L, 400L, 10L, () -> 5L);
    String roomId = "run-cap/Sector02";

    // 非事件可重试原因（如 TIME、EXHAUSTED、READY）不得入队
    require(!guard.recordDeferredWave(roomId, new Key(0, 0), Reason.TIME), "TIME must not enqueue");
    require(!guard.recordDeferredWave(roomId, new Key(0, 0), Reason.EXHAUSTED), "EXHAUSTED must not enqueue");
    require(!guard.recordDeferredWave(roomId, new Key(0, 0), Reason.READY), "READY must not enqueue");

    // 去重与容量上限（上限=2）
    require(guard.recordDeferredWave(roomId, new Key(0, 0), Reason.ABOVE_THRESHOLD), "first key should enqueue");
    require(!guard.recordDeferredWave(roomId, new Key(0, 0), Reason.KILLS), "duplicate key must be ignored");
    require(guard.recordDeferredWave(roomId, new Key(1, 0), Reason.DESTROYED), "second key should enqueue");
    require(!guard.recordDeferredWave(roomId, new Key(2, 0), Reason.EVENT), "third key must hit room cap");
    require(guard.pendingCount(roomId) == 2, "room queue must stay capped at 2");

    // 重入风暴防护：回调内再次触发 reevaluateDeferredWaves 必须被阻断并返回 0
    AtomicInteger nestedDrains = new AtomicInteger();
    int outer = guard.reevaluateDeferredWaves(roomId, key -> {
      guard.recordDeferredWave(roomId, key, Reason.NO_CAPACITY);
      nestedDrains.addAndGet(guard.reevaluateDeferredWaves(roomId, ignored -> {
        throw new AssertionError("re-entrant drain must be blocked");
      }));
    });
    require(outer == 2, "outer drain must process 2 keys");
    require(nestedDrains.get() == 0, "nested re-entrant drain must return 0");
    require(guard.pendingCount(roomId) == 2, "still-blocked keys must remain queued for next kill event");

    // drainRetryKeys 与 clearRoom 行为验证
    List<Key> drained = guard.drainRetryKeys(roomId);
    require(drained.size() == 2, "drainRetryKeys must return queued keys");
    require(guard.pendingCount(roomId) == 0, "drainRetryKeys must empty room bucket");
    guard.recordDeferredWave(roomId, new Key(3, 0), Reason.EVENT);
    guard.clearRoom(roomId);
    require(guard.pendingCount(roomId) == 0, "clearRoom must purge pending keys");
  }

  private static void verifySettlementRetryOnTransientSqliteBusy() throws Exception {
    var guard = new L096_WaveAndSettlementGuard(64, 16, 40L, 400L, 20L, () -> 7L);
    Path root = Files.createTempDirectory("l096-boss-stage-");
    var channel = new EmbeddedChannel();
    try {
      UniversalStageCatalog catalog = loadMinimalBossCatalog(root);
      var session = createBossSession(channel);
      session.stageRoom().waves().bind(session, catalog, System.nanoTime());
      require(!session.stageRoom().waves().blocksClear(session, Map.of()),
          "bound boss sector without pending waves must not block clear");
      StageCombatState combat = session.stageRoom().combat();
      combat.setBossSerial(9901);
      require(combat.onMonsterDeath(session, 9901), "boss death must publish settlement");
      require(combat.settlementDone(), "settlementDone must be true after boss death");
      runBossSettlementBusyRecovery(guard, session, combat);
    } finally {
      channel.finishAndReleaseAll();
      deleteRecursively(root);
    }
  }

  private static void runBossSettlementBusyRecovery(
      L096_WaveAndSettlementGuard guard, Session session, StageCombatState combat) {
    String settlementKey = session.characterId() + ":" + session.dungeonRunId();
    AtomicInteger openCalls = new AtomicInteger();
    AtomicInteger rewardsIssued = new AtomicInteger();
    List<Long> observedBackoffs = new ArrayList<>();
    List<Runnable> scheduledRetries = new ArrayList<>();
    Runnable[] runner = new Runnable[1];
    long[] nextEpoch = {combat.settlementEpoch()};
    runner[0] = () -> attemptTransientBusyOpen(
        guard, combat, settlementKey, openCalls, rewardsIssued, observedBackoffs, scheduledRetries, runner, nextEpoch);

    // 执行初始尝试 + 2 次事件循环重试（前 2 次 SQLITE_BUSY，第 3 次成功）
    runner[0].run();
    require(scheduledRetries.size() == 1, "attempt 1 busy must schedule retry 1");
    scheduledRetries.remove(0).run();
    require(scheduledRetries.size() == 1, "attempt 2 busy must schedule retry 2");
    scheduledRetries.remove(0).run();

    require(openCalls.get() == 3, "expected exactly 3 open attempts");
    require(rewardsIssued.get() == 1, "reward must be issued exactly once");
    require(scheduledRetries.isEmpty(), "no extra retry may be scheduled after success");
    require(observedBackoffs.equals(List.of(47L, 87L)), "expected exponential backoff with jitter: " + observedBackoffs);
    require(guard.settlementRetryCount(settlementKey) == 0, "retry counter must clear on success");
    require(combat.reserveSettlement(combat.settlementEpoch()) < 0, "completed settlement must reject duplicate reserve");
  }

  private static void attemptTransientBusyOpen(
      L096_WaveAndSettlementGuard guard,
      StageCombatState combat,
      String settlementKey,
      AtomicInteger openCalls,
      AtomicInteger rewardsIssued,
      List<Long> observedBackoffs,
      List<Runnable> scheduledRetries,
      Runnable[] runner,
      long[] nextEpoch) {
    long claim = combat.reserveSettlement(nextEpoch[0]);
    if (claim < 0) {
      return;
    }
    SettlementOutcome outcome = guard.executeSettlementWithRetry(
        settlementKey,
        () -> {
          int call = openCalls.incrementAndGet();
          if (call <= 2) {
            throw new IllegalStateException(
                "atomic open failed",
                new SQLException("[SQLITE_BUSY] The database file is locked", "HY000", 5));
          }
          rewardsIssued.incrementAndGet();
          return true;
        },
        () -> combat.retrySettlement(claim),
        delayMs -> {
          observedBackoffs.add(delayMs);
          nextEpoch[0] = claim;
          scheduledRetries.add(runner[0]);
        },
        3);
    SettlementOutcome expected = openCalls.get() <= 2 ? SettlementOutcome.RETRY_SCHEDULED : SettlementOutcome.SUCCEEDED;
    require(outcome == expected, "unexpected settlement outcome: " + outcome);
  }

  private static void verifySettlementExhaustionAndConfigExceptionNonRetryable() {
    var guard = new L096_WaveAndSettlementGuard(64, 16, 40L, 400L, 10L, () -> 0L);

    // 1. RewardConfigurationException 严格不可重试、不得归还令牌
    AtomicInteger configReleaseCalls = new AtomicInteger();
    AtomicInteger configScheduleCalls = new AtomicInteger();
    SettlementOutcome configOutcome = guard.executeSettlementWithRetry(
        () -> {
          throw new StageSettlementDao.RewardConfigurationException("missing reward row", null);
        },
        configReleaseCalls::incrementAndGet,
        configScheduleCalls::incrementAndGet,
        3);
    require(configOutcome == SettlementOutcome.NON_RETRYABLE_CONFIG_ERROR,
        "RewardConfigurationException must return NON_RETRYABLE_CONFIG_ERROR");
    require(configReleaseCalls.get() == 0 && configScheduleCalls.get() == 0,
        "RewardConfigurationException must not release claim or schedule retry");

    // 2. 连续瞬态失败超过 maxRetries=2 后必须停止重试并返回 EXHAUSTED
    String exhaustedKey = "role-7:run-exhaust";
    AtomicInteger releases = new AtomicInteger();
    AtomicInteger schedules = new AtomicInteger();
    SettlementOutcome r1 = guard.executeSettlementWithRetry(
        exhaustedKey, () -> false, releases::incrementAndGet, ignored -> schedules.incrementAndGet(), 2);
    SettlementOutcome r2 = guard.executeSettlementWithRetry(
        exhaustedKey, () -> false, releases::incrementAndGet, ignored -> schedules.incrementAndGet(), 2);
    SettlementOutcome r3 = guard.executeSettlementWithRetry(
        exhaustedKey, () -> false, releases::incrementAndGet, ignored -> schedules.incrementAndGet(), 2);
    require(r1 == SettlementOutcome.RETRY_SCHEDULED && r2 == SettlementOutcome.RETRY_SCHEDULED,
        "first two failures within maxRetries must schedule retry");
    require(r3 == SettlementOutcome.EXHAUSTED, "failure beyond maxRetries must return EXHAUSTED");
    require(releases.get() == 2 && schedules.get() == 2, "must release and schedule exactly maxRetries times");
    require(guard.settlementRetryCount(exhaustedKey) == 0, "exhausted key must be cleaned up");
  }

  private static StageWaveEngine buildCapacityLimitedEngine(int maxActive) {
    var actor = new Population(
        0, "TestMob", "", "NPC", "", "(1,2)", "(0,0,1)",
        new StageGraph.Point(1, 2), new StageGraph.Vector(0, 0, 1), false);
    var free = new Condition(0, 0, -1, "", "", "", "", 0, Set.of(), false, false);
    var trigger = new Trigger(WAVE_KEY, 1, 0, false, false, false, free, List.of(new Pool(1.0, List.of(actor))));
    Map<Key, Trigger> triggers = new LinkedHashMap<>();
    triggers.put(WAVE_KEY, trigger);
    var sector = new StageGraph.Sector(
        "Sector01", "scene", false, 0.0, null, Map.of(),
        List.of(), triggers,
        new WaveDependencies(List.of(List.of(WAVE_KEY)), List.of(), Set.of(), Set.of(), Set.of()));
    var stage = new StageGraph(
        "fixture", "StageL096", "STAGE", "", 1, sector.id(), 0,
        maxActive, 0, 0.0, 0, Set.of(), Map.of(), Map.of(),
        Set.of("normal"), Map.of(sector.id(), sector), List.of());
    return new StageWaveEngine(stage, sector.id());
  }

  private static boolean isFrontWaveBlockingClear(StageWaveEngine engine, Key key) {
    return engine.completed(key) == 0;
  }

  private static UniversalStageCatalog loadMinimalBossCatalog(Path root) throws Exception {
    Path dbDir = root.resolve("Common/Database");
    Files.createDirectories(dbDir.resolve("Stage"));
    Files.createDirectories(dbDir.resolve("NpcList"));
    Files.writeString(
        dbDir.resolve("Stage/StageL096.xml"),
        """
        <allm><Stage><item type="Apple::Sdb::StageInfo">
        <Id value="StageL096"/><StageType value="Normal"/><StartingSectorId value="SectorBoss"/>
        <StartingPosition value="(0,0)"/><Level value="1"/>
        <Sectors>
          <item type="Apple::Sdb::Sector">
            <Id value="SectorBoss"/><SectorPath value="/Test/Boss"/><SectorCenterPosition value="(0,0,0)"/>
            <IsBossSector value="true"/>
          </item>
        </Sectors></item></Stage></allm>
        """);
    Files.writeString(
        dbDir.resolve("StageList.xml"),
        "<allm><StageList><item type=\"resource\" value=\"/Database/Stage/StageL096.xml\"/></StageList></allm>");
    Files.writeString(
        dbDir.resolve("NpcList/TestBoss.xml"),
        "<allm><Npc><item><Id value=\"TestBoss\"/><RaceId value=\"MONSTER\"/><Rank value=\"BOSS\"/></item></Npc></allm>");
    NpcClassifier.bindResourceRoot(root.toString());
    return UniversalStageCatalog.load(root);
  }

  private static void deleteRecursively(Path root) throws Exception {
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static Session createBossSession(EmbeddedChannel channel) {
    var session = new Session("l096-boss-test", channel, Stage.GAME);
    session.characterId(1001);
    session.playerSerial(7001);
    session.dungeonRunId("run-l096-boss");
    session.currentStage("StageL096");
    session.combatSector("SectorBoss");
    session.combatBossSector(true);
    session.villageEntry(false);
    return session;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L096 verification failed: " + message);
    }
  }
}
