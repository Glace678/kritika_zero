// 【模块职责】执行 100,000 轮实弹浸泡压测，验证会话全生命周期堆内存、线程、FD 与 StageLobby 残余零泄漏。
// 【上游入口与下游输出】支持 LongRunHeapThreadFdLeakSoakTest 与 L100_LongRunHeapThreadFdLeakSoakTest 双入口，输出六维采样与 OLS 斜率。
// 【线程模型与不变量】单主循环确定性驱动真实核心组件，每 5,000 轮强制 GC 采样，收尾断言残余严格为 0 且斜率趋近于 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后重新构建 server.jar 并全量运行 100,000 轮以复核六维门禁阈值。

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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.combat.ai.MonsterAiBrain;
import org.jfzr.combat.ai.MonsterAiScheduler;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.redteam.guards.L100_StageLobbyLeakGuard;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.slf4j.LoggerFactory;

/**
 * 100,000 轮实弹浸泡回归套件：
 * 完整回放 S-box 认证 -> 主城 AOI -> 副本/组队 -> 怪物 AI & Buff 战斗 -> 正常/强断混合下线闭环，
 * 每 5,000 轮强制 GC 并采集六维指标，拟合后 80% 区间 OLS 斜率并执行零泄漏门禁断言。
 */
public final class LongRunHeapThreadFdLeakSoakTest_PR1394 {
  private static final int DEFAULT_ROUNDS = 100_000;
  private static final int DEFAULT_SAMPLE_EVERY = 5_000;
  private static final double MAX_OLD_GEN_SLOPE_KB_PER_1K = 5.0;
  private static final int CHARACTER_ID_BASE = 200_000;
  private static final BuffTickScheduler.BuffSpec SOAK_DOT_BUFF =
      new BuffTickScheduler.BuffSpec(
          "SOAK_BLEED_DOT", "BLEED", 1, 3, 2_000L, 200L, 12.5, 0.0, Map.of("ATK", 5.0), true, false);

  private record SoakConfig(int rounds, int sampleEvery, boolean guarded) {}

  private record MetricSample(
      int round,
      long oldGenBytes,
      long heapUsedBytes,
      int liveThreads,
      long openFds,
      int lobbyResiduals,
      int activeSessions) {}

  private record SoakRig(
      SessionManager sessions,
      SpatialAoiGrid<Session> aoi,
      PartyRuntimeService partyService,
      MonsterAiScheduler aiScheduler,
      BuffTickScheduler buffScheduler) {}

  private LongRunHeapThreadFdLeakSoakTest_PR1394() {}

  public static void main(String[] args) throws Exception {
    quietSoakLoggers();
    SoakConfig config = parseConfig(args);
    verifyGuardEdgeCases();
    SoakRig rig = createRig();
    try {
      runSoak(config, rig);
    } finally {
      rig.aiScheduler().close();
      rig.buffScheduler().close();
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
      } else if ("--mode=baseline".equalsIgnoreCase(arg)) {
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

  private static void verifyGuardEdgeCases() {
    L100_StageLobbyLeakGuard.onSessionDetach(null);
    EmbeddedChannel invalidCh = new EmbeddedChannel();
    try {
      Session unauthed = new Session("guard-invalid", invalidCh, Stage.GAME);
      L100_StageLobbyLeakGuard.onSessionDetach(unauthed);
      unauthed.characterId(0);
      L100_StageLobbyLeakGuard.onSessionDetach(unauthed);

      int probeCharId = 99_999;
      unauthed.characterId(probeCharId);
      StageLobbyStateStore.observeSession(unauthed);
      assertCondition(
          L100_StageLobbyLeakGuard.snapshotResidualCount() >= 1,
          "observeSession 后残余计数应 >= 1");
      L100_StageLobbyLeakGuard.onSessionDetach(unauthed);
      L100_StageLobbyLeakGuard.onSessionDetach(unauthed);
      assertCondition(
          L100_StageLobbyLeakGuard.snapshotResidualCount() == 0,
          "重复调用 onSessionDetach 后残余计数必须为 0");
    } finally {
      invalidCh.finishAndReleaseAll();
    }
  }

  private static SoakRig createRig() {
    SessionManager sessions = new SessionManager();
    SpatialAoiGrid<Session> aoi = new SpatialAoiGrid<>(64.0);
    RoomInviteLobbyService roomInvites = new RoomInviteLobbyService();
    PartyRuntimeService partyService =
        new PartyRuntimeService(sessions, roomInvites, stage -> true, (session, pkt) -> {});
    MonsterAiScheduler aiScheduler =
        new MonsterAiScheduler(
            100L,
            1,
            () -> new MonsterAiScheduler.TargetSnapshot(1, 12.0, 8.0, true),
            event -> {},
            pkt -> {});
    BuffTickScheduler buffScheduler = new BuffTickScheduler(200L, pkt -> {}, effect -> {});
    return new SoakRig(sessions, aoi, partyService, aiScheduler, buffScheduler);
  }

  private static void runSoak(SoakConfig config, SoakRig rig) throws Exception {
    List<MetricSample> samples = new ArrayList<>(config.rounds() / config.sampleEvery() + 2);
    System.out.printf(
        Locale.ROOT,
        "[L100-SOAK] mode=%s rounds=%d sampleEvery=%d%n",
        config.guarded() ? "GUARDED" : "BASELINE",
        config.rounds(),
        config.sampleEvery());
    System.out.println(
        "round,oldGenMB,heapUsedMB,liveThreads,openFds,lobbyResiduals,activeSessions");

    long startNs = System.nanoTime();
    for (int round = 1; round <= config.rounds(); round++) {
      executeSingleRound(round, config.guarded(), rig);
      if (round % config.sampleEvery() == 0) {
        MetricSample sample = collectSample(round, rig.sessions());
        samples.add(sample);
        printSample(sample);
      }
    }
    double elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0;
    evaluateSamples(config, samples, elapsedSec);
  }

  private static void executeSingleRound(int round, boolean guarded, SoakRig rig) {
    EmbeddedChannel channel = new EmbeddedChannel();
    int charId = CHARACTER_ID_BASE + round;
    Session session = new Session("soak-" + round, channel, Stage.GAME);
    try {
      runSboxAuthentication(round, charId, session, rig.sessions());
      runVillageAoiPhase(round, session, rig.aoi());
      runPartyAndLobbyPhase(round, session, rig.partyService());
      runCombatAiAndBuffPhase(round, charId, rig.aiScheduler(), rig.buffScheduler());
      runDisconnectPhase(round, guarded, session, channel, rig);
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void runSboxAuthentication(
      int round, int charId, Session session, SessionManager sessions) {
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
      throw new IllegalStateException("S-box 往返校验失败 round=" + round);
    }
    session.accountId(round);
    session.account("soak_acct_" + (round % 4096));
    session.characterId(charId);
    session.playerSerial(charId);
    sessions.add(session);
    sessions.claimAccountOwnership(session);
  }

  private static void runVillageAoiPhase(int round, Session session, SpatialAoiGrid<Session> aoi) {
    double x1 = (round % 200) * 1.5;
    double z1 = ((round / 200) % 200) * 1.5;
    aoi.put(session, "TOWN_CENTRAL", 1, x1, z1);
    aoi.put(session, "TOWN_CENTRAL", 1, x1 + 8.0, z1 + 4.0);
    aoi.nearby(session, 1);
  }

  private static void runPartyAndLobbyPhase(
      int round, Session session, PartyRuntimeService partyService) {
    partyService.createParty(
        session, "SoakParty-" + (round % 64), "TOWN_CENTRAL", 101, "STG_0101", 1, 4, "", true);
    StageLobbyStateStore.observeSession(session);
  }

  private static void runCombatAiAndBuffPhase(
      int round, int charId, MonsterAiScheduler aiScheduler, BuffTickScheduler buffScheduler) {
    long nowMs = 1_000L + (round * 10L);
    int monsterSerial = 900_000 + (round % 1024);
    MonsterAiBrain brain =
        new MonsterAiBrain(monsterSerial, MonsterAiBrain.Tier.NORMAL, 10.0, 8.0, 500.0, nowMs);
    aiScheduler.register(brain);
    aiScheduler.tickOnce(nowMs + 100L);
    aiScheduler.applyDamage(monsterSerial, 500.0, nowMs + 150L);
    aiScheduler.unregister(monsterSerial);

    buffScheduler.setActorHp(charId, 1000.0, 1000.0);
    buffScheduler.applyBuff(charId, monsterSerial, SOAK_DOT_BUFF, nowMs);
    buffScheduler.tickOnce(nowMs + 250L);
    buffScheduler.removeActor(charId);
  }

  private static void runDisconnectPhase(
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
      L100_StageLobbyLeakGuard.onSessionDetach(session);
      if (round % 100 == 0) {
        L100_StageLobbyLeakGuard.onSessionDetach(session);
      }
    }
  }

  private static MetricSample collectSample(int round, SessionManager sessions)
      throws InterruptedException {
    forceGc();
    MemoryMXBean memoryBean = ManagementFactory.getMemoryMXBean();
    ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();
    long oldGenBytes = readOldGenUsedBytes();
    long heapUsedBytes = memoryBean.getHeapMemoryUsage().getUsed();
    int liveThreads = threadBean.getThreadCount();
    long openFds = readOpenFdCount();
    int residuals = L100_StageLobbyLeakGuard.snapshotResidualCount();
    return new MetricSample(
        round, oldGenBytes, heapUsedBytes, liveThreads, openFds, residuals, sessions.size());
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

  private static void printSample(MetricSample sample) {
    System.out.printf(
        Locale.ROOT,
        "%d,%.2f,%.2f,%d,%d,%d,%d%n",
        sample.round(),
        sample.oldGenBytes() / (1024.0 * 1024.0),
        sample.heapUsedBytes() / (1024.0 * 1024.0),
        sample.liveThreads(),
        sample.openFds(),
        sample.lobbyResiduals(),
        sample.activeSessions());
  }

  private static void evaluateSamples(
      SoakConfig config, List<MetricSample> samples, double elapsedSec) {
    assertCondition(samples.size() >= 2, "采样点不足，至少需要 2 个采样点");
    int tailStartIdx = Math.max(0, (int) Math.floor(samples.size() * 0.20));
    List<MetricSample> tailWindow = samples.subList(tailStartIdx, samples.size());
    double oldGenSlopeKbPer1k = fitOldGenOlsSlopeKbPer1k(tailWindow);

    MetricSample baseline = tailWindow.get(0);
    MetricSample finalSample = samples.get(samples.size() - 1);
    int threadDelta = finalSample.liveThreads() - baseline.liveThreads();
    long fdDelta = finalSample.openFds() - baseline.openFds();

    System.out.printf(
        Locale.ROOT,
        "[L100-SUMMARY] mode=%s elapsedSec=%.2f finalOldGenMB=%.2f tail80OldGenSlopeKBPer1k=%.4f"
            + " threadDelta=%d fdDelta=%d lobbyResiduals=%d activeSessions=%d%n",
        config.guarded() ? "GUARDED" : "BASELINE",
        elapsedSec,
        finalSample.oldGenBytes() / (1024.0 * 1024.0),
        oldGenSlopeKbPer1k,
        threadDelta,
        fdDelta,
        finalSample.lobbyResiduals(),
        finalSample.activeSessions());

    if (!config.guarded()) {
      return;
    }
    assertCondition(
        finalSample.lobbyResiduals() == 0,
        "StageLobbyStateStore 残余必须严格为 0，实际=" + finalSample.lobbyResiduals());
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
    assertCondition(
        threadDelta == 0,
        "线程净增量必须为 0，实际=" + threadDelta);
    assertCondition(
        fdDelta == 0L,
        "FD 净增量必须为 0，实际=" + fdDelta);
    System.out.println("PASS LongRunHeapThreadFdLeakSoakTest");
  }

  private static double fitOldGenOlsSlopeKbPer1k(List<MetricSample> window) {
    int n = window.size();
    double sumX = 0.0;
    double sumY = 0.0;
    for (MetricSample s : window) {
      sumX += s.round() / 1_000.0;
      sumY += s.oldGenBytes() / 1024.0;
    }
    double meanX = sumX / n;
    double meanY = sumY / n;
    double num = 0.0;
    double den = 0.0;
    for (MetricSample s : window) {
      double dx = (s.round() / 1_000.0) - meanX;
      double dy = (s.oldGenBytes() / 1024.0) - meanY;
      num += dx * dy;
      den += dx * dx;
    }
    return den == 0.0 ? 0.0 : num / den;
  }

  private static void assertCondition(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("L100 浸泡断言失败: " + message);
    }
  }
}

final class L100_LongRunHeapThreadFdLeakSoakTest {
  private L100_LongRunHeapThreadFdLeakSoakTest() {}

  public static void main(String[] args) throws Exception {
    LongRunHeapThreadFdLeakSoakTest_PR1394.main(args);
  }
}
