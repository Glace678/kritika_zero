// 【模块职责】执行 100,000 轮全生命周期六维浸泡验收测试，验证跨模块静态表断线清理胶囊的零泄漏收敛能力。
// 【上游入口与下游输出】驱动认证登录、主城 AOI、组队副本、怪物 AI/Buff、交易托管与混合断线，每 5,000 轮输出六维稳态快照与后 80% 斜率。
// 【线程模型与不变量】单主循环确定性驱动真实核心组件，静默窗口强制 GC 采样；清理模式下残余、线程、定时任务与 FD 增量均须为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后运行 main（支持 --mode=guarded 与 --mode=baseline）；变更采样逻辑后同步更新 L100_exploit_dossier.md。

package org.jfzr.loadlab;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.sun.management.UnixOperatingSystemMXBean;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.economy.zenith.TradeWire;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.PartyAndRankActivity;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L100_BuffSchedulerLeakGuard;
import org.jfzr.redteam.guards.L100_MonsterAiPruneGuard;
import org.jfzr.redteam.guards.L100_StaticCharacterMapLeakGuard;
import org.jfzr.redteam.guards.L100_StaticCharacterMapLeakGuard.CleanupReport;
import org.jfzr.redteam.guards.L100_StaticCharacterMapLeakGuard.ResidualSnapshot;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

public final class LongRunHeapThreadFdLeakSoakTest {
  private static final int DEFAULT_ROUNDS = 100_000;
  private static final int DEFAULT_SAMPLE_EVERY = 5_000;
  private static final double MAX_OLD_GEN_SLOPE_KB_PER_1K = 5.0;
  private static final int CHAR_ID_BASE = 200_000;
  private static final long ACCOUNT_ID_BASE = 600_000L;
  private static final int DUNGEON_STRIDE = 20;
  private static final int AUX_STATIC_MAP_STRIDE = 50;
  private static final BuffTickScheduler.BuffSpec SOAK_DOT_BUFF =
      new BuffTickScheduler.BuffSpec(
          "L100_SOAK_BLEED", "BLEED", 1, 3, 2_000L, 200L, 12.5, 0.0, Map.of("ATK", 5.0), true, false);

  private static final Field F_RECHALLENGE_LOCKS =
      resolveField(StageLobbyStateStore.class, "RECHALLENGE_LOCKS");
  private static final Field F_PARTY_ROSTERS =
      resolveField(PartyAndRankActivity.class, "PARTY_ROSTERS");
  private static final Field F_AI_EXECUTOR = resolveField(MonsterAiScheduler.class, "executor");
  private static final Field F_BUFF_EXECUTOR = resolveField(BuffTickScheduler.class, "executor");
  private static final Method M_HANDLE_ALIVE = resolveHandleAlive();

  private record SoakConfig(int rounds, int sampleEvery, boolean guarded) {}

  private record SixDimSample(
      int round,
      long oldGenBytes,
      long heapUsedBytes,
      int liveThreads,
      int pendingScheduledTasks,
      long openFds,
      int globalMapResiduals,
      int activeSessions) {}

  private record SoakRig(
      SessionManager sessions,
      SpatialAoiGrid<Session> aoi,
      PartyRuntimeService partyService,
      PartyDungeonSync dungeonSync,
      MonsterAiScheduler aiScheduler,
      BuffTickScheduler buffScheduler) {}

  private LongRunHeapThreadFdLeakSoakTest() {}

  public static void main(String[] args) throws Exception {
    quietSoakLoggers();
    SoakConfig config = parseConfig(args);
    SoakRig rig = createRig();
    try {
      runSoak(config, rig);
    } finally {
      rig.aiScheduler().close();
      rig.buffScheduler().close();
      if (!config.guarded()) {
        L100_StaticCharacterMapLeakGuard.trimBounded(0, rig.dungeonSync());
      }
    }
  }

  private static void quietSoakLoggers() {
    if (LoggerFactory.getLogger("org.jfzr") instanceof Logger logbackLogger) {
      logbackLogger.setLevel(Level.WARN);
    }
  }

  private static SoakConfig parseConfig(String[] args) {
    int rounds = Integer.getInteger("jfzr.soak.rounds", DEFAULT_ROUNDS);
    int sampleEvery = Integer.getInteger("jfzr.soak.sampleEvery", DEFAULT_SAMPLE_EVERY);
    boolean guarded = !"baseline".equalsIgnoreCase(System.getProperty("jfzr.soak.mode", "guarded"));
    for (String arg : args) {
      if (arg.startsWith("--rounds=")) {
        rounds = Integer.parseInt(arg.substring("--rounds=".length()));
      } else if (arg.startsWith("--sample-every=")) {
        sampleEvery = Integer.parseInt(arg.substring("--sample-every=".length()));
      } else if ("--mode=baseline".equalsIgnoreCase(arg) || "--baseline".equalsIgnoreCase(arg)) {
        guarded = false;
      } else if ("--mode=guarded".equalsIgnoreCase(arg)) {
        guarded = true;
      }
    }
    if (rounds < 100 || sampleEvery < 10 || sampleEvery > rounds) {
      throw new IllegalArgumentException(
          "非法浸泡参数: rounds=" + rounds + ", sampleEvery=" + sampleEvery);
    }
    return new SoakConfig(rounds, sampleEvery, guarded);
  }

  private static SoakRig createRig() {
    SessionManager sessions = new SessionManager();
    SpatialAoiGrid<Session> aoi = new SpatialAoiGrid<>(64.0);
    RoomInviteLobbyService roomInvites = new RoomInviteLobbyService();
    PartyRuntimeService partyService =
        new PartyRuntimeService(sessions, roomInvites, stage -> true, (session, pkt) -> {});
    PartyDungeonSync dungeonSync = partyService.dungeonSync();
    MonsterAiScheduler aiScheduler =
        new MonsterAiScheduler(
            100L,
            1,
            () -> new MonsterAiScheduler.TargetSnapshot(1, 12.0, 8.0, true),
            event -> {},
            pkt -> {});
    BuffTickScheduler buffScheduler = new BuffTickScheduler(200L, pkt -> {}, effect -> {});
    return new SoakRig(sessions, aoi, partyService, dungeonSync, aiScheduler, buffScheduler);
  }

  private static void runSoak(SoakConfig config, SoakRig rig) throws Exception {
    List<SixDimSample> samples = new ArrayList<>(config.rounds() / config.sampleEvery() + 2);
    System.out.printf(
        Locale.ROOT,
        "[L100-SOAK] mode=%s rounds=%d sampleEvery=%d%n",
        config.guarded() ? "GUARDED" : "BASELINE",
        config.rounds(),
        config.sampleEvery());
    System.out.println(
        "round,oldGenMB,heapUsedMB,liveThreads,pendingTasks,openFds,globalResiduals,activeSessions");

    long startNs = System.nanoTime();
    for (int round = 1; round <= config.rounds(); round++) {
      executeSingleRound(round, config.guarded(), rig);
      if (round % config.sampleEvery() == 0) {
        SixDimSample sample = collectSample(round, rig);
        samples.add(sample);
        printSample(sample);
      }
    }
    double elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0;
    evaluateSamples(config, samples, rig, elapsedSec);
  }

  private static void executeSingleRound(int round, boolean guarded, SoakRig rig) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    int charId = CHAR_ID_BASE + round;
    long accountId = ACCOUNT_ID_BASE + round;
    Session session = new Session("soak-" + round, channel, Stage.GAME);
    try {
      runAuthLoginPhase(round, charId, accountId, session, rig.sessions());
      runTownAoiPhase(round, session, rig.aoi());
      runDungeonAndStaticMapsPhase(round, charId, accountId, session, rig);
      runMonsterAiAndBuffCombatPhase(round, charId, session, rig.aiScheduler(), rig.buffScheduler());
      runTradeEscrowPhase(round, charId, session);
      runMixedDisconnectPhase(round, guarded, session, channel, rig);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void runAuthLoginPhase(
      int round, int charId, long accountId, Session session, SessionManager sessions) {
    int key = 0x10203040 ^ (round * 0x9E3779B1);
    SboxCryptor enc = SboxCryptor.forServerDownlink(key);
    SboxCryptor dec = SboxCryptor.forClientUplink(key);
    byte[] authFrame = new byte[32];
    authFrame[0] = (byte) (round & 0xFF);
    authFrame[1] = (byte) ((round >>> 8) & 0xFF);
    authFrame[2] = (byte) (charId & 0xFF);
    authFrame[3] = 0x5A;
    byte[] cipher = enc.encode(authFrame, 0, authFrame.length);
    byte[] plain = dec.decode(cipher, 0, cipher.length);
    if (!Arrays.equals(authFrame, plain)) {
      throw new IllegalStateException("S-box 认证加解密往返失败 round=" + round);
    }
    session.accountId(accountId);
    session.account("soak_acct_" + round);
    session.characterId(charId);
    session.playerSerial(charId);
    sessions.add(session);
    sessions.claimAccountOwnership(session);
  }

  private static void runTownAoiPhase(int round, Session session, SpatialAoiGrid<Session> aoi) {
    double x = (round % 200) * 1.5;
    double z = ((round / 200) % 200) * 1.5;
    aoi.put(session, "TOWN_CENTRAL", 1, x, z);
    aoi.put(session, "TOWN_CENTRAL", 1, x + 8.0, z + 4.0);
    aoi.nearby(session, 1);
  }

  @SuppressWarnings("unchecked")
  private static void runDungeonAndStaticMapsPhase(
      int round, int charId, long accountId, Session session, SoakRig rig) throws Exception {
    rig.partyService()
        .createParty(
            session, "SoakParty-" + (round % 64), "TOWN_CENTRAL", 101, "STG_0101", 1, 4, "", true);
    StageLobbyStateStore.observeSession(session);

    if (round % DUNGEON_STRIDE == 0) {
      int partySerial = round / DUNGEON_STRIDE;
      rig.dungeonSync().beginRun(buildParty(partySerial, charId), "STG_0101", "SEC1", 1, 0);
      rig.dungeonSync().completeRun(partySerial);
    }

    if (round % AUX_STATIC_MAP_STRIDE == 0) {
      Map<Integer, ReentrantLock> locks =
          (Map<Integer, ReentrantLock>) F_RECHALLENGE_LOCKS.get(null);
      locks.computeIfAbsent(charId, ignored -> new ReentrantLock());

      M_HANDLE_ALIVE.invoke(
          null, charId, new Packet(P12EventSessionService.OP_ALIVE, new byte[0]));

      CollectionPassiveService.invalidateAccount(accountId);

      Map<Integer, P12SocialService.PartyRosterState> rosters =
          (Map<Integer, P12SocialService.PartyRosterState>) F_PARTY_ROSTERS.get(null);
      rosters.put(
          charId,
          new P12SocialService.PartyRosterState(
              "party-" + charId, charId, "PartySystem", 0, "ACTIVE"));
    }
  }

  private static void runMonsterAiAndBuffCombatPhase(
      int round,
      int charId,
      Session session,
      MonsterAiScheduler aiScheduler,
      BuffTickScheduler buffScheduler) {
    long nowMs = 1_000L + (round * 10L);
    int monsterSerial = 900_000 + (round % 1024);
    MonsterAiBrain brain =
        new MonsterAiBrain(monsterSerial, MonsterAiBrain.Tier.NORMAL, 10.0, 8.0, 500.0, nowMs);
    aiScheduler.register(brain);
    aiScheduler.tickOnce(nowMs + 100L);
    aiScheduler.applyDamage(monsterSerial, 500.0, nowMs + 150L);
    L100_MonsterAiPruneGuard.unregisterIfDead(aiScheduler, monsterSerial);

    buffScheduler.setActorHp(charId, 1000.0, 1000.0);
    buffScheduler.applyBuff(charId, monsterSerial, SOAK_DOT_BUFF, nowMs);
    buffScheduler.tickOnce(nowMs + 250L);
    L100_BuffSchedulerLeakGuard.onSessionDetach(buffScheduler, session);
  }

  private static void runTradeEscrowPhase(int round, int charId, Session session) {
    Packet tradeProbe = new Packet(0x0001, new byte[] {(byte) (round & 0xFF), 0, 0, 0});
    TradeWire.decode(session, tradeProbe);
    P12SocialService.currentTrade(charId);
  }

  private static void runMixedDisconnectPhase(
      int round, boolean guarded, Session session, EmbeddedChannel channel, SoakRig rig) {
    boolean abruptDisconnect = (round & 1) == 1;
    if (abruptDisconnect) {
      session.revoke();
      rig.partyService().onDisconnect(session);
      channel.close();
    } else {
      rig.partyService().leave(session);
    }
    session.leaveStageRoom();
    rig.aoi().remove(session);
    rig.sessions().releaseAccountOwnership(session);
    rig.sessions().remove(session);
    if (guarded) {
      CleanupReport report =
          L100_StaticCharacterMapLeakGuard.onSessionDisconnect(
              session, rig.sessions(), rig.dungeonSync());
      assertCondition(!report.hasErrors(), "断线清理出现异常 round=" + round + " errors=" + report.errors());
      if (round % 100 == 0) {
        L100_StaticCharacterMapLeakGuard.onSessionDisconnect(
            session, rig.sessions(), rig.dungeonSync());
      }
    }
  }

  private static SixDimSample collectSample(int round, SoakRig rig) throws Exception {
    forceGc();
    MemoryMXBean memoryBean = ManagementFactory.getMemoryMXBean();
    ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();
    long oldGenBytes = readOldGenUsedBytes();
    long heapUsedBytes = memoryBean.getHeapMemoryUsage().getUsed();
    int liveThreads = threadBean.getThreadCount();
    int pendingTasks = countPendingScheduledTasks(rig);
    long openFds = readOpenFdCount();
    int residuals = L100_StaticCharacterMapLeakGuard.snapshotResiduals(rig.dungeonSync()).total();
    return new SixDimSample(
        round,
        oldGenBytes,
        heapUsedBytes,
        liveThreads,
        pendingTasks,
        openFds,
        residuals,
        rig.sessions().size());
  }

  private static int countPendingScheduledTasks(SoakRig rig) throws IllegalAccessException {
    return pendingQueueSize(F_AI_EXECUTOR.get(rig.aiScheduler()))
        + pendingQueueSize(F_BUFF_EXECUTOR.get(rig.buffScheduler()));
  }

  private static int pendingQueueSize(Object executor) {
    if (executor instanceof ScheduledThreadPoolExecutor stpe) {
      return stpe.getQueue().size();
    }
    if (executor instanceof ScheduledExecutorService) {
      return 0;
    }
    return 0;
  }

  private static void forceGc() throws InterruptedException {
    System.gc();
    Thread.sleep(20L);
    System.gc();
    Thread.sleep(10L);
  }

  private static long readOldGenUsedBytes() {
    long total = 0L;
    for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      if (pool.getType() != MemoryType.HEAP) {
        continue;
      }
      String name = pool.getName().toLowerCase(Locale.ROOT);
      if (name.contains("old") || name.contains("tenured")) {
        total += pool.getUsage().getUsed();
      }
    }
    return total > 0L ? total : ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  private static long readOpenFdCount() {
    OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
    if (osBean instanceof UnixOperatingSystemMXBean unixBean) {
      return unixBean.getOpenFileDescriptorCount();
    }
    Path procFd = Path.of("/proc/self/fd");
    if (!Files.isDirectory(procFd)) {
      return -1L;
    }
    try (Stream<Path> entries = Files.list(procFd)) {
      return entries.count();
    } catch (Exception failure) {
      throw new IllegalStateException("读取 /proc/self/fd 失败", failure);
    }
  }

  private static void printSample(SixDimSample s) {
    System.out.printf(
        Locale.ROOT,
        "%d,%.2f,%.2f,%d,%d,%d,%d,%d%n",
        s.round(),
        s.oldGenBytes() / (1024.0 * 1024.0),
        s.heapUsedBytes() / (1024.0 * 1024.0),
        s.liveThreads(),
        s.pendingScheduledTasks(),
        s.openFds(),
        s.globalMapResiduals(),
        s.activeSessions());
  }

  private static void evaluateSamples(
      SoakConfig config, List<SixDimSample> samples, SoakRig rig, double elapsedSec) {
    assertCondition(samples.size() >= 2, "采样点不足，至少需要 2 个采样点");
    int tailStartIdx = Math.max(0, (int) Math.floor(samples.size() * 0.20));
    List<SixDimSample> tailWindow = samples.subList(tailStartIdx, samples.size());
    double oldGenSlopeKbPer1k = fitOldGenOlsSlopeKbPer1k(tailWindow);

    SixDimSample baseline = tailWindow.get(0);
    SixDimSample finalSample = samples.get(samples.size() - 1);
    int threadDelta = finalSample.liveThreads() - baseline.liveThreads();
    int pendingTaskDelta = finalSample.pendingScheduledTasks() - baseline.pendingScheduledTasks();
    long fdDelta = finalSample.openFds() - baseline.openFds();
    ResidualSnapshot breakdown =
        L100_StaticCharacterMapLeakGuard.snapshotResiduals(rig.dungeonSync());

    System.out.printf(
        Locale.ROOT,
        "[L100-SUMMARY] mode=%s elapsedSec=%.2f finalOldGenMB=%.2f tail80OldGenSlopeKBPer1k=%.4f"
            + " threadDelta=%d pendingTaskDelta=%d fdDelta=%d globalResiduals=%d activeSessions=%d%n",
        config.guarded() ? "GUARDED" : "BASELINE",
        elapsedSec,
        finalSample.oldGenBytes() / (1024.0 * 1024.0),
        oldGenSlopeKbPer1k,
        threadDelta,
        pendingTaskDelta,
        fdDelta,
        finalSample.globalMapResiduals(),
        finalSample.activeSessions());
    System.out.printf(
        Locale.ROOT,
        "[L100-BREAKDOWN] hostSessions=%d rechallengeLocks=%d heartbeats=%d collectionCache=%d"
            + " collectionEpochs=%d partyRosters=%d dungeonRuns=%d%n",
        breakdown.trackedHostSessions(),
        breakdown.rechallengeLocks(),
        breakdown.sessionHeartbeats(),
        breakdown.collectionCache(),
        breakdown.collectionAccountEpochs(),
        breakdown.partyRosters(),
        breakdown.dungeonRuns());

    if (!config.guarded()) {
      return;
    }
    assertCondition(
        finalSample.globalMapResiduals() == 0,
        "全局静态映射残余必须严格为 0，实际=" + finalSample.globalMapResiduals());
    assertCondition(
        finalSample.activeSessions() == 0,
        "SessionManager 活跃会话必须严格为 0，实际=" + finalSample.activeSessions());
    assertCondition(
        oldGenSlopeKbPer1k < MAX_OLD_GEN_SLOPE_KB_PER_1K,
        String.format(
            Locale.ROOT,
            "Old Gen 后 80%% OLS 斜率超限: %.4f KB/1k轮 >= %.2f KB/1k轮",
            oldGenSlopeKbPer1k,
            MAX_OLD_GEN_SLOPE_KB_PER_1K));
    assertCondition(threadDelta == 0, "活跃线程净增量必须为 0，实际=" + threadDelta);
    assertCondition(pendingTaskDelta == 0, "挂起定时任务净增量必须为 0，实际=" + pendingTaskDelta);
    assertCondition(fdDelta == 0L, "FD 净增量必须为 0，实际=" + fdDelta);
    System.out.println("PASS LongRunHeapThreadFdLeakSoakTest");
  }

  private static double fitOldGenOlsSlopeKbPer1k(List<SixDimSample> window) {
    int n = window.size();
    double sumX = 0.0;
    double sumY = 0.0;
    for (SixDimSample s : window) {
      sumX += s.round() / 1_000.0;
      sumY += s.oldGenBytes() / 1024.0;
    }
    double meanX = sumX / n;
    double meanY = sumY / n;
    double num = 0.0;
    double den = 0.0;
    for (SixDimSample s : window) {
      double dx = (s.round() / 1_000.0) - meanX;
      double dy = (s.oldGenBytes() / 1024.0) - meanY;
      num += dx * dy;
      den += dx * dx;
    }
    return den == 0.0 ? 0.0 : num / den;
  }

  private static PartyModels.PartySnapshot buildParty(int partySerial, int charId) {
    PartyModels.MemberSnapshot member =
        new PartyModels.MemberSnapshot(
            charId, charId, "P" + charId, 1, 70, 1000L, 1000L, 500, 500, "V_HOME", true, false,
            "", 100L, 0, 100);
    return new PartyModels.PartySnapshot(
        partySerial, "SOAK01", "SoakParty", "KR", 1, "STG_0101", 1, 4, false, true,
        PartyModels.LootRule.FREE_FOR_ALL, charId, "P" + charId, false, 0, List.of(member), "");
  }

  private static Field resolveField(Class<?> owner, String fieldName) {
    try {
      Field field = owner.getDeclaredField(fieldName);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("无法定位字段: " + owner.getName() + "." + fieldName, failure);
    }
  }

  private static Method resolveHandleAlive() {
    try {
      Method m =
          P12EventSessionService.class.getDeclaredMethod("handleAlive", int.class, Packet.class);
      m.setAccessible(true);
      return m;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException("无法定位 P12EventSessionService.handleAlive", failure);
    }
  }

  private static void assertCondition(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("L100 浸泡断言失败: " + message);
    }
  }
}
