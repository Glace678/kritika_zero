// 【模块职责】验证阶段 A 破招窗口幂等与有界连击消费契约，以及阶段 B AI 破招桥接与 L023 连击评价同步。
// 【上游入口与下游输出】直接调用 StageCombatCoordinator、MonsterAiCounterWindowBridge、ServerListenerRun 与 GameHandler。
// 【线程模型与不变量】所有调度器与临时目录在 finally 中关闭清理，不依赖外部端口或全局共享状态残留。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 AI 破招桥或连击同步后必须运行本测试全量断言。
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.ServerListenerRun;
import org.jfzr.balance.RunMetrics;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiCounterWindowBridge;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.expansion.l023.L023AuthoritativeStyleTracker;
import org.jfzr.expansion.l023.L023StyleSettlementBridge;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.P12ConditionalS2cCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatCoordinator;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class AiCounterWindowAndComboSyncRegression {
  private static final int FLAG_COUNTER = 1 << 1;
  private static final Set<Integer> ALLOWED_HIT_OPCODES = Set.of(59254, 0xCC65, 8730, 27309, 0x5217);

  public static void main(String[] args) throws Exception {
    verifyTierProfileUntouched();
    verifyPhaseACounterWindowContract();
    verifyPhaseABoundedComboContract();
    verifyPhaseBServerListenerRunBridgeNonNull();
    verifyPhaseBAiCounterWindowBridgeAndIsolation();
    verifyPhaseBGameHandlerComboSyncToL023();
    System.out.println("PASS: AiCounterWindowAndComboSyncRegression");
  }

  private static void verifyTierProfileUntouched() {
    check(
        MonsterAiBrain.TierProfile.forTier(MonsterAiBrain.Tier.BOSS).telegraphMs() == 900L,
        "BOSS telegraphMs 必须保持原版 900ms");
    check(
        MonsterAiBrain.TierProfile.forTier(MonsterAiBrain.Tier.ELITE).telegraphMs() == 700L,
        "ELITE telegraphMs 必须保持原版 700ms");
    check(
        MonsterAiBrain.TierProfile.forTier(MonsterAiBrain.Tier.NORMAL).telegraphMs() == 1200L,
        "NORMAL telegraphMs 必须保持原版 1200ms");
  }

  private static void verifyPhaseACounterWindowContract() {
    StageCombatState room = new StageCombatState();
    int npcSerial = 2001;
    long t0 = 50_000_000_000L;

    // 1. 幂等开启与刷新
    StageCombatCoordinator.syncNpcCounterWindow(room, npcSerial, true, t0, 900_000_000L);
    check(
        StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, t0 + 899_999_999L),
        "syncNpcCounterWindow 开启后在窗口期内应激活");
    StageCombatCoordinator.syncNpcCounterWindow(room, npcSerial, true, t0 + 200_000_000L, 900_000_000L);
    check(
        StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, t0 + 1_000_000_000L),
        "重复调用 syncNpcCounterWindow 应幂等刷新过期时间");

    // 2. 自然过期自动关闭
    check(
        !StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, t0 + 1_100_000_000L),
        "窗口自然过期后应自动关闭");

    // 3. 显式关闭（boolean false / 非正时长）
    StageCombatCoordinator.syncNpcCounterWindow(room, npcSerial, true, t0);
    check(
        StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, t0 + 1_000L),
        "默认时长 syncNpcCounterWindow 应开启窗口");
    StageCombatCoordinator.syncNpcCounterWindow(room, npcSerial, false, t0 + 2_000L);
    check(
        !StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, t0 + 2_000L),
        "显式传入 false 应立即关闭窗口");
    StageCombatCoordinator.syncNpcCounterWindow(room, npcSerial, true, t0, 0L);
    check(
        !StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, t0),
        "传入非正时长应立即关闭窗口");

    // 4. 怪物死亡清零且死亡后无法重新开启
    room.monsterHp(npcSerial, 1000.0);
    StageCombatCoordinator.syncNpcCounterWindow(room, npcSerial, true, t0, 900_000_000L);
    check(
        StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, t0 + 1_000L),
        "存活怪物应可开启破招窗口");
    room.monsterHp(npcSerial, 0.0);
    check(
        !StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, t0 + 1_000L),
        "怪物死亡后既有破招窗口应自动清零");
    StageCombatCoordinator.syncNpcCounterWindow(room, npcSerial, true, t0 + 2_000L, 900_000_000L);
    check(
        !StageCombatCoordinator.isNpcCounterWindowActive(room, npcSerial, t0 + 2_000L),
        "死亡怪物不得重新开启破招窗口");

    // 5. 扇区重置清除残留窗口
    int nextNpc = 2002;
    room.monsterHp(nextNpc, 500.0);
    StageCombatCoordinator.syncNpcCounterWindow(room, nextNpc, true, t0, 900_000_000L);
    room.resetSectorClear();
    check(
        !StageCombatCoordinator.isNpcCounterWindowActive(room, nextNpc, t0 + 1_000L),
        "扇区重置后不得残留旧破招窗口");
  }

  private static void verifyPhaseABoundedComboContract() throws Exception {
    StageCombatState room = new StageCombatState();
    Method recordHit =
        StageCombatCoordinator.class.getDeclaredMethod(
            "recordPlayerHit",
            StageCombatState.class,
            long.class,
            String.class,
            double.class,
            boolean.class,
            boolean.class,
            boolean.class,
            boolean.class,
            boolean.class);
    recordHit.setAccessible(true);

    long baseNow = 80_000_000_000L;
    int totalHits = StageCombatCoordinator.MAX_PENDING_COMBO_EVENTS + 36;
    for (int i = 0; i < totalHits; i++) {
      recordHit.invoke(
          null,
          room,
          baseNow + i * 1_000_000L,
          "skill_" + (i % 4),
          120.0,
          i % 3 == 0,
          false,
          i % 5 == 0,
          false,
          false);
    }
    check(
        StageCombatCoordinator.pendingComboEventCount(room)
            == StageCombatCoordinator.MAX_PENDING_COMBO_EVENTS,
        "未消费时连击事件队列必须严格有界（不超过 MAX_PENDING_COMBO_EVENTS）");
    var snap = StageCombatCoordinator.drainComboUpdate(room, baseNow + totalHits * 1_000_000L);
    check(
        snap != null && snap.comboCount() == totalHits && snap.maxCombo() == totalHits,
        "drainComboUpdate 应合并输出最新权威连击快照");
    check(
        StageCombatCoordinator.drainComboUpdate(room, baseNow + totalHits * 1_000_000L) == null,
        "消费后无新变化时 drainComboUpdate 应返回 null");
    var events = StageCombatCoordinator.drainComboEvents(room);
    check(
        events.size() == StageCombatCoordinator.MAX_PENDING_COMBO_EVENTS
            && events.getLast().comboCount() == totalHits,
        "drainComboEvents 应返回最新有界窗口事件并保留末尾最新命中");
    check(
        StageCombatCoordinator.pendingComboEventCount(room) == 0,
        "消费后待处理事件队列应清零");

    // 扇区重置应同步清空未消费队列
    recordHit.invoke(null, room, baseNow + 200_000_000L, "skill_x", 50.0, true, false, false, false, false);
    check(StageCombatCoordinator.pendingComboEventCount(room) == 1, "写入 1 条事件后计数应为 1");
    room.resetSectorClear();
    check(StageCombatCoordinator.pendingComboEventCount(room) == 0, "扇区重置应清空待消费事件队列");
  }

  private static void verifyPhaseBServerListenerRunBridgeNonNull() throws Exception {
    Path tempDir = Files.createTempDirectory("c15-listener-bridge-");
    Database db = null;
    GameContext ctx = null;
    ServerListenerRun run = null;
    try {
      Path dbFile = tempDir.resolve("test.db");
      db = new Database(dbFile.toString());
      db.applySchema();
      ServerConfig config = ServerConfig.load();
      var ctxCtor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctxCtor.setAccessible(true);
      ctx = ctxCtor.newInstance(config, db);
      var ctor =
          ServerListenerRun.class.getDeclaredConstructor(
              ServerConfig.class, GameContext.class, AutoCloseable.class);
      ctor.setAccessible(true);
      run = ctor.newInstance(config, ctx, null);

      Method startSchedulers =
          ServerListenerRun.class.getDeclaredMethod(
              "startSchedulers", boolean.class, boolean.class, boolean.class, long.class);
      startSchedulers.setAccessible(true);
      startSchedulers.invoke(run, false, true, false, 30L);

      Method aiSchedulerGetter = ServerListenerRun.class.getDeclaredMethod("aiScheduler");
      aiSchedulerGetter.setAccessible(true);
      MonsterAiScheduler scheduler = (MonsterAiScheduler) aiSchedulerGetter.invoke(run);
      check(scheduler != null, "ServerListenerRun 启动 AI 调度后 aiScheduler 必须非空");
      check(
          scheduler.hasEventListener(),
          "ServerListenerRun 初始化的 MonsterAiScheduler 监听桥必须非空");
    } finally {
      if (run != null) {
        run.close();
      }
      if (ctx != null) {
        ctx.close();
      }
      if (db != null) {
        db.close();
      }
      org.jfzr.protocol.NpcClassifier.bindDatabase(null);
      deleteTree(tempDir);
    }
  }

  private static void verifyPhaseBAiCounterWindowBridgeAndIsolation() throws Exception {
    Path formulaRoot = writeMinimalFormulaFixture();
    String prevAllowLegacy = System.getProperty("jfzr.combat.allowLegacy22bProjectileHit");
    try {
      System.setProperty("jfzr.combat.allowLegacy22bProjectileHit", "true");
      int playerSerial = 701;
      int bossSerial = 2101;
      int eliteSerial = 2102;
      int otherRoomNpc = 3101;

      Session sessionA = createCombatSession("room-a", 1001, "run-a", playerSerial);
      StageCombatState roomA = sessionA.stageRoom().combat();
      configureFormulaRoom(roomA, formulaRoot);
      spawnAndBindMonster(roomA, sessionA, bossSerial, "TestBoss", 20000L);
      spawnAndBindMonster(roomA, sessionA, eliteSerial, "TestElite", 15000L);
      observePlayerAtOrigin(roomA, sessionA, playerSerial);

      Session sessionB = createCombatSession("room-b", 1002, "run-b", 702);
      StageCombatState roomB = sessionB.stageRoom().combat();
      configureFormulaRoom(roomB, formulaRoot);
      spawnAndBindMonster(roomB, sessionB, otherRoomNpc, "OtherMob", 10000L);

      MonsterAiCounterWindowBridge bridge =
          new MonsterAiCounterWindowBridge(() -> List.of(sessionA, sessionB));
      try (MonsterAiScheduler scheduler =
          new MonsterAiScheduler(
              () -> new MonsterAiScheduler.TargetSnapshot(playerSerial, 50.0, 0.0, true),
              bridge,
              null)) {
        MonsterAiBrain boss =
            new MonsterAiBrain(
                bossSerial, MonsterAiBrain.Tier.BOSS, 0.0, 0.0, 20000.0, 0L);
        MonsterAiBrain elite =
            new MonsterAiBrain(
                eliteSerial, MonsterAiBrain.Tier.ELITE, 0.0, 0.0, 15000.0, 0L);
        scheduler.register(boss);
        scheduler.register(elite);

        // 推进至 TELEGRAPH 前摇（IDLE -> AGGRO -> APPROACH -> TELEGRAPH）
        scheduler.tickOnce(100L);
        scheduler.tickOnce(400L);
        scheduler.tickOnce(500L);
        check(boss.state() == MonsterAiBrain.State.TELEGRAPH, "Boss 应进入 TELEGRAPH 前摇");
        check(elite.state() == MonsterAiBrain.State.TELEGRAPH, "Elite 应进入 TELEGRAPH 前摇");
        check(
            StageCombatCoordinator.isNpcCounterWindowActive(roomA, bossSerial, System.nanoTime()),
            "Boss 进入前摇 1 tick 内 roomA 破招窗口必须开启");
        check(
            StageCombatCoordinator.isNpcCounterWindowActive(roomA, eliteSerial, System.nanoTime()),
            "Elite 进入前摇 1 tick 内 roomA 破招窗口必须开启");
        check(
            !StageCombatCoordinator.isNpcCounterWindowActive(roomB, bossSerial, System.nanoTime()),
            "roomB 不得受到 roomA Boss 破招窗口串扰");

        // 玩家在 Boss 前摇窗口内命中 -> 必须触发 FLAG_COUNTER
        var counterHit = dispatchAndDecodeHit(roomA, sessionA, bossSerial, playerSerial, null);
        check(
            (counterHit.hitFlags() & FLAG_COUNTER) != 0,
            "前摇破招窗口内命中 Boss 必须稳定标记 FLAG_COUNTER");

        // 打断 Boss 触发 AiEvent.counterWindow() == true -> 窗口仍保持开启
        var interrupted = scheduler.tryInterrupt(bossSerial, 600L);
        check(
            interrupted != null && interrupted.counterWindow(),
            "Boss 被打断应产出 AiEvent.counterWindow() == true");
        check(
            StageCombatCoordinator.isNpcCounterWindowActive(roomA, bossSerial, System.nanoTime()),
            "AiEvent.counterWindow() == true 时破招窗口应保持激活");

        // 推进至 Elite 前摇结束进入 ATTACK（700ms） -> Elite 破招窗口立即关闭
        scheduler.tickOnce(1250L);
        check(elite.state() == MonsterAiBrain.State.ATTACK, "Elite 前摇结束后应进入 ATTACK");
        check(
            !StageCombatCoordinator.isNpcCounterWindowActive(roomA, eliteSerial, System.nanoTime()),
            "Elite 前摇结束后破招窗口应立即关闭");

        // 推进至 Boss RECOVER+500ms 结束（counterWindow -> false） -> Boss 破招窗口关闭
        scheduler.tickOnce(2000L);
        check(!boss.isCounterWindow(), "Boss 恢复结束后 counterWindow 应关闭");
        check(
            !StageCombatCoordinator.isNpcCounterWindowActive(roomA, bossSerial, System.nanoTime()),
            "Boss 破招窗口结束后应立即关闭");

        // Elite 重新进入前摇后击杀 -> 死亡立即关闭破招窗口
        StageCombatCoordinator.syncNpcCounterWindow(
            roomA, eliteSerial, true, System.nanoTime(), 700_000_000L);
        check(
            StageCombatCoordinator.isNpcCounterWindowActive(roomA, eliteSerial, System.nanoTime()),
            "击杀前 Elite 破招窗口处于开启状态");
        var deathEvent = scheduler.applyDamage(eliteSerial, 999_999.0, 2100L);
        check(
            deathEvent != null && deathEvent.toState() == MonsterAiBrain.State.DEAD,
            "致命伤害应触发 DEAD 事件");
        check(
            !StageCombatCoordinator.isNpcCounterWindowActive(roomA, eliteSerial, System.nanoTime()),
            "怪物死亡后破招窗口应立即关闭");
      }
    } finally {
      if (prevAllowLegacy == null) {
        System.clearProperty("jfzr.combat.allowLegacy22bProjectileHit");
      } else {
        System.setProperty("jfzr.combat.allowLegacy22bProjectileHit", prevAllowLegacy);
      }
      deleteTree(formulaRoot);
    }
  }

  private static void verifyPhaseBGameHandlerComboSyncToL023() throws Exception {
    Path formulaRoot = writeMinimalFormulaFixture();
    String prevAllowLegacy = System.getProperty("jfzr.combat.allowLegacy22bProjectileHit");
    try {
      System.setProperty("jfzr.combat.allowLegacy22bProjectileHit", "true");
      int playerSerial = 901;
      int npcSerial = 2901;
      Session session = createCombatSession("combo-sync", 4201, "run-combo-4201", playerSerial);
      StageCombatState room = session.stageRoom().combat();
      configureFormulaRoom(room, formulaRoot);
      spawnAndBindMonster(room, session, npcSerial, "ComboDummy", 50000L);
      observePlayerAtOrigin(room, session, playerSerial);

      L023AuthoritativeStyleTracker tracker = new L023AuthoritativeStyleTracker();
      L023StyleSettlementBridge settlementBridge = new L023StyleSettlementBridge(tracker);
      List<Integer> emittedOpcodes = new ArrayList<>();

      // 连续 3 次玩家权威命中（其中第 2 次处于破招窗口；遵守 100ms 未注册普攻频控间隔）
      dispatchAndDecodeHit(room, session, npcSerial, playerSerial, emittedOpcodes);
      Thread.sleep(110L);
      StageCombatCoordinator.syncNpcCounterWindow(room, npcSerial, true, System.nanoTime(), 2_000_000_000L);
      dispatchAndDecodeHit(room, session, npcSerial, playerSerial, emittedOpcodes);
      Thread.sleep(110L);
      dispatchAndDecodeHit(room, session, npcSerial, playerSerial, emittedOpcodes);

      long now1 = System.nanoTime();
      var styleAfterHits = GameHandler.syncComboUpdate(session, tracker, now1);
      check(styleAfterHits.validRun(), "同步后 L023 评价快照应为有效副本局");
      check(
          styleAfterHits.comboCount() == 3 && styleAfterHits.peakCombo() == 3,
          "3 次权威命中同步后 L023 comboCount/peakCombo 均应为 3，实际="
              + styleAfterHits.comboCount()
              + "/"
              + styleAfterHits.peakCombo());
      check(styleAfterHits.validHits() == 3, "validHits 应为 3");
      check(styleAfterHits.noHitIntact(), "未受击时无伤标记应保持 true");
      check(
          StageCombatCoordinator.drainComboUpdate(room, now1) == null,
          "GameHandler.syncComboUpdate 消费后 drainComboUpdate 应返回 null");
      check(
          StageCombatCoordinator.pendingComboEventCount(room) == 0,
          "GameHandler.syncComboUpdate 消费后无待消费事件积压");

      // 玩家受击 1 次 -> 连击归零，noHitIntact 置 false，peakCombo 保留 3
      dispatchAndDecodeHit(room, session, playerSerial, npcSerial, emittedOpcodes);
      long now2 = System.nanoTime();
      var styleAfterDamaged = GameHandler.syncComboUpdate(session, tracker, now2);
      check(
          styleAfterDamaged.comboCount() == 0 && styleAfterDamaged.peakCombo() == 3,
          "受击后 L023 comboCount 应归零且 peakCombo 保留 3");
      check(!styleAfterDamaged.noHitIntact(), "受击后 noHitIntact 应置为 false");
      check(
          StageCombatCoordinator.pendingComboEventCount(room) == 0,
          "受击同步后无未消费事件积压");

      // 结算桥仲裁快照应体现权威 peakCombo=3
      RunMetrics.Snapshot runMetrics =
          new RunMetrics.Snapshot(12L, 1L, 0L, 100L, "S", "S");
      var verdict = settlementBridge.arbitrate(session, runMetrics, now2);
      check(
          verdict.validRun() && verdict.peakCombo() == 3,
          "结算桥仲裁快照 peakCombo 应与权威连击峰值 3 一致");

      // 验证未向客户端发送任何未核实的私造 opcode
      for (int opcode : emittedOpcodes) {
        check(
            ALLOWED_HIT_OPCODES.contains(opcode),
            "严禁下发未核实 opcode: 0x" + Integer.toHexString(opcode));
      }
    } finally {
      if (prevAllowLegacy == null) {
        System.clearProperty("jfzr.combat.allowLegacy22bProjectileHit");
      } else {
        System.setProperty("jfzr.combat.allowLegacy22bProjectileHit", prevAllowLegacy);
      }
      deleteTree(formulaRoot);
    }
  }

  private static Session createCombatSession(
      String id, int characterId, String runId, int playerSerial) {
    Session session = new Session(id, null, Stage.GAME);
    session.characterId(characterId);
    session.dungeonRunId(runId);
    session.playerSerial(playerSerial);
    session.identityFrameSent(true);
    session.villageEntry(false);
    session.scenePosition(new float[] {0f, 0f, 0f});
    session.sceneDirection(new float[] {1f, 0f, 0f});
    session.actorStatusValues(
        Map.of("MaxHp", 10000.0, "AttackPower", 1000.0, "CriticalBonusRate", -10.0));
    session.combatPlayerHp(10000.0);
    return session;
  }

  private static void configureFormulaRoom(StageCombatState room, Path formulaRoot) throws Exception {
    var tables = FormulaTables.load(formulaRoot);
    var engine = new DamageFormulaEngine(tables);
    Field engineField = StageCombatState.class.getDeclaredField("damageEngine");
    engineField.setAccessible(true);
    engineField.set(room, engine);
    Field levelField = StageCombatState.class.getDeclaredField("roleLevel");
    levelField.setAccessible(true);
    levelField.setInt(room, 1);
  }

  private static void spawnAndBindMonster(
      StageCombatState room, Session session, int npcSerial, String name, long maxHp)
      throws Exception {
    byte[] spawnFrame =
        NpcSpawnCodec.encode(
            NpcSpawnCodec.wave(name, "", npcSerial, 0, 10f, 0f, 1f, 0f, 0f, maxHp, 1f, 1f, 1f));
    room.noteFrame(session, 1, NpcSpawnCodec.CREATE_NPC, spawnFrame);
    Field rosterField = StageCombatState.class.getDeclaredField("roster");
    rosterField.setAccessible(true);
    Object roster = rosterField.get(room);
    Field opponentsField = roster.getClass().getDeclaredField("opponents");
    opponentsField.setAccessible(true);
    @SuppressWarnings("unchecked")
    Map<Integer, Object> opponents = (Map<Integer, Object>) opponentsField.get(roster);
    Class<?> opponentClass = Class.forName("org.jfzr.protocol.StageMonsterRoster$Opponent");
    var opponentCtor =
        opponentClass.getDeclaredConstructor(String.class, NpcCombatStatsResolver.Stats.class);
    opponentCtor.setAccessible(true);
    var actor =
        new DamageFormulaEngine.Actor(1, false, "NORMAL", Map.of("AttackPower", 100.0, "Armor", 0.0));
    var stats = new NpcCombatStatsResolver.Stats(maxHp, actor);
    opponents.put(npcSerial, opponentCtor.newInstance(name, stats));
    room.monsterHp(npcSerial, (double) maxHp);
  }

  private static void observePlayerAtOrigin(
      StageCombatState room, Session session, int playerSerial) {
    room.observeMotion(
        session,
        new Packet(
            P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, 0f, 0f, 0f, 100)));
    room.observeMotion(
        session,
        new Packet(
            P12CombatReports.OP_POSITION_SYNC, positionSyncBody(playerSerial, 5f, 0f, 0f, 150)));
  }

  private static P12ConditionalS2cCodec.HitInfoEntry dispatchAndDecodeHit(
      StageCombatState room,
      Session session,
      int targetSerial,
      int attackerSerial,
      List<Integer> emittedOpcodes) {
    List<byte[]> hitPackets = new ArrayList<>();
    int applied =
        room.onHitReport(
            session,
            buildHitReportPayload(targetSerial, attackerSerial),
            (opcode, body) -> {
              if (emittedOpcodes != null) {
                emittedOpcodes.add(opcode);
              }
              if (opcode == P12ConditionalS2cCodec.OP_PROJECTILE_HIT) {
                hitPackets.add(body);
              }
            });
    check(applied > 0, "权威命中报告应成功结算");
    check(!hitPackets.isEmpty(), "应产出 0xCC65 命中反馈帧以供断言验证");
    var decoded = P12ConditionalS2cCodec.decodeProjectileHit(hitPackets.getLast());
    check(!decoded.hits().isEmpty(), "解码命中列表不应为空");
    return decoded.hits().getFirst();
  }

  private static byte[] buildHitReportPayload(int targetSerial, int attackerSerial) {
    ByteBuffer buf = ByteBuffer.allocate(8 + 109 + 3).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(0, StageCombatState.HIT_MAGIC);
    buf.putInt(4, 1);
    buf.putInt(8 + 8, targetSerial);
    buf.putInt(8 + 12, attackerSerial);
    return buf.array();
  }

  private static byte[] positionSyncBody(
      int serial, float x, float y, float z, int timestampMs) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(serial);
    buf.putFloat(x);
    buf.putFloat(y);
    buf.putFloat(z);
    buf.putInt(timestampMs);
    out.writeBytes(buf.array());
    return out.toByteArray();
  }

  private static Path writeMinimalFormulaFixture() throws Exception {
    Path root = Files.createTempDirectory("c15-formula-");
    Path formulaDir = root.resolve("Common/Script/Formula");
    Path stageDir = root.resolve("Common/Database/Stage");
    Files.createDirectories(formulaDir);
    Files.createDirectories(stageDir);
    Files.writeString(formulaDir.resolve("NpcStatus.lua"), "NpcStatus[\"MaxHp\"][1].Basis = 1000;\n");
    Files.writeString(
        formulaDir.resolve("RequiredValueTable.lua"),
        String.join(
            "\n",
            "RequiredArmorList[1] = 100;",
            "Armor_BaseProbability = 0.0;",
            "Armor_DeltaPerValueDiff = 0.0;",
            "Armor_Min = 0.0;",
            "Armor_Max = 0.75;",
            "RequiredCriticalRatingList[1] = 100;",
            "CriticalRating_BaseProbability = 0.0;",
            "CriticalRating_DeltaPerValueDiff = 0.5;",
            "CriticalRating_Min = 0.0;",
            "CriticalRating_Max = 1.0;",
            "RequiredHitRatingList[1] = 100;",
            "HitRating_BaseProbability = 1.0;",
            "HitRating_DeltaPerValueDiff = 0.0;",
            "HitRating_Min = 0.0;",
            "HitRating_Max = 1.0;",
            "RequiredEvadeRatingList[1] = 100;",
            "EvadeRating_BaseProbability = 0.0;",
            "EvadeRating_DeltaPerValueDiff = 0.0;",
            "EvadeRating_Min = 0.0;",
            "EvadeRating_Max = 1.0;",
            "RequiredEvadeCriticalRatingList[1] = 100;",
            "EvadeCriticalRating_BaseProbability = 0.0;",
            "EvadeCriticalRating_DeltaPerValueDiff = 0.0;",
            "EvadeCriticalRating_Min = 0.0;",
            "EvadeCriticalRating_Max = 1.0;\n"));
    Files.writeString(
        stageDir.resolve("StageDifficultySettings.xml"),
        "<Root><StageDifficultySettings><item><Id value=\"NORMAL\"/>"
            + "<StatusIncreaseRate/></item></StageDifficultySettings></Root>");
    return root;
  }

  private static void deleteTree(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted((a, b) -> b.compareTo(a))
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // Best-effort cleanup of temp test directory.
                }
              });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp test directory.
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
