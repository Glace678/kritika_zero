// 【模块职责】执行 100,000 轮断线生命周期全链路浸泡压测，校验全局 Map 零残留、Old Gen 斜率收敛与线程/FD 无泄漏。
// 【上游入口与下游输出】独立压测入口（支持默认防御态与 --baseline 基线对比态），输出结构化指标并断言通过阈值。
// 【线程模型与不变量】单主线程按轮次驱动五类服务并在每 10,000 轮后触发 GC 采样 Old Gen，确保回归斜率可复现。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更采样间隔或阈值前须同步更新 L100_exploit_dossier.md 中的实测基线数据。
package org.jfzr.loadlab;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.feature.zenith.EndlessRiftSessionService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.redteam.guards.L100_DisconnectLifecycleGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class LongRunHeapThreadFdLeakSoakTest_PR1383 {
  private static final int TOTAL_ROUNDS = 100_000;
  private static final int SAMPLE_INTERVAL = 10_000;
  private static final int DUNGEON_EVERY = 20; // 5,000 runs over 100k rounds
  private static final int RIFT_EVERY = 10; // 10,000 rift sessions over 100k rounds
  private static final int ROOM_EVERY = 50; // 2,000 rooms over 100k rounds
  private static final double MAX_OLD_GEN_SLOPE_KB_PER_1K = 5.0;
  private static final int MAX_THREAD_DELTA = 4;
  private static final long MAX_FD_DELTA = 16L;

  private record SamplePoint(int round, long oldGenBytes) {}

  public static void main(String[] args) throws Exception {
    quietLoadingGateLogger();
    boolean baselineMode = args.length > 0 && "--baseline".equals(args[0]);
    runSoak(baselineMode);
  }

  private static void quietLoadingGateLogger() {
    org.slf4j.Logger gateLog = org.slf4j.LoggerFactory.getLogger("org.jfzr.protocol.LoadingGate");
    if (gateLog instanceof ch.qos.logback.classic.Logger logbackLogger) {
      logbackLogger.setLevel(ch.qos.logback.classic.Level.WARN);
    }
  }

  private static void runSoak(boolean baselineMode) throws Exception {
    BuffTickScheduler buffScheduler = new BuffTickScheduler(pkt -> {}, eff -> {});
    PartyDungeonSync dungeonSync = new PartyDungeonSync();
    EndlessRiftSessionService endlessRift = new EndlessRiftSessionService();
    RoomInviteLobbyService roomLobby = new RoomInviteLobbyService();
    BuffTickScheduler.BuffSpec buffSpec =
        new BuffTickScheduler.BuffSpec(
            "BUFF_SOAK_BLEED", "DOT", 1, 3, 30_000L, 1_000L, 5.0, 0.0, Map.of(), true, false);

    ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();
    forceGcAndSettle();
    int initialThreads = threadBean.getThreadCount();
    long initialFds = openFileDescriptorCount();
    long startNs = System.nanoTime();

    List<SamplePoint> samples = new ArrayList<>();
    long baseTimeMs = 1_700_000_000_000L;

    for (int round = 1; round <= TOTAL_ROUNDS; round++) {
      int charId = round;
      int playerSerial = 1_000_000 + round;
      int partySerial = 0;
      long nowMs = baseTimeMs + round;

      Session session = new Session("soak-" + round, null, Stage.GAME);
      session.characterId(charId);
      session.playerSerial(playerSerial);

      StageLobbyStateStore.observeSession(session);
      buffScheduler.setActorHp(playerSerial, 1000.0, 1000.0);
      buffScheduler.applyBuff(playerSerial, playerSerial, buffSpec, nowMs);

      if (round % DUNGEON_EVERY == 0) {
        partySerial = round / DUNGEON_EVERY;
        dungeonSync.beginRun(
            buildParty(partySerial, charId, playerSerial), "S_SOAK", "SEC1", 1, 0);
        dungeonSync.completeRun(partySerial);
      }

      if (round % RIFT_EVERY == 0) {
        endlessRift.startRun(charId, 7919L * round);
      }

      if (round % ROOM_EVERY == 0) {
        roomLobby.act(charId, "/room create S_SOAK", s -> true, nowMs);
      }

      if (!baselineMode) {
        L100_DisconnectLifecycleGuard.CleanupReport report =
            L100_DisconnectLifecycleGuard.cleanupOnDisconnect(
                session, buffScheduler, dungeonSync, partySerial, endlessRift, roomLobby, nowMs + 1L);
        if (report.hasErrors()) {
          throw new AssertionError("Guard reported errors at round " + round + ": " + report.errors());
        }
      }

      if (round % SAMPLE_INTERVAL == 0) {
        forceGcAndSettle();
        samples.add(new SamplePoint(round, readOldGenUsedBytes()));
      }
    }

    long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
    int finalThreads = threadBean.getThreadCount();
    long finalFds = openFileDescriptorCount();
    int threadDelta = finalThreads - initialThreads;
    long fdDelta = (initialFds >= 0L && finalFds >= 0L) ? (finalFds - initialFds) : 0L;

    int stageLobbyResidual = staticMapSize(StageLobbyStateStore.class, "TRACKED_HOST_SESSIONS");
    int spectatorRoomResidual = staticMapSize(StageLobbyStateStore.class, "SPECTATOR_ROOM");
    int spectatorSessionsResidual = staticMapSize(StageLobbyStateStore.class, "SPECTATOR_SESSIONS");
    int roomSpectatorsResidual = staticMapSize(StageLobbyStateStore.class, "ROOM_SPECTATORS");
    int actorBuffsResidual = mapSize(buffScheduler, "actorBuffs");
    int actorHpsResidual = mapSize(buffScheduler, "actorHps");
    int floorsResidual = mapSize(buffScheduler, "floors");
    int dungeonRunsResidual = mapSize(dungeonSync, "runs");
    int endlessRiftResidual = mapSize(endlessRift, "sessions");
    int roomLobbyRoomsResidual = mapSize(roomLobby, "rooms");
    int roomLobbyMembershipResidual = mapSize(roomLobby, "membership");

    double last80SlopeKbPer1k = computeLast80PercentSlopeKbPer1k(samples);

    System.out.printf(
        Locale.ROOT,
        "[SOAK mode=%s] rounds=%d elapsedMs=%d oldGenSlopeLast80=%.4f KB/1kRounds "
            + "threadDelta=%d fdDelta=%d%n",
        baselineMode ? "BASELINE" : "GUARDED",
        TOTAL_ROUNDS,
        elapsedMs,
        last80SlopeKbPer1k,
        threadDelta,
        fdDelta);
    System.out.printf(
        Locale.ROOT,
        "[RESIDUALS] stageLobby=%d spectatorRoom=%d spectatorSessions=%d roomSpectators=%d "
            + "actorBuffs=%d actorHps=%d floors=%d dungeonRuns=%d endlessRift=%d "
            + "roomLobbyRooms=%d roomLobbyMembership=%d%n",
        stageLobbyResidual,
        spectatorRoomResidual,
        spectatorSessionsResidual,
        roomSpectatorsResidual,
        actorBuffsResidual,
        actorHpsResidual,
        floorsResidual,
        dungeonRunsResidual,
        endlessRiftResidual,
        roomLobbyRoomsResidual,
        roomLobbyMembershipResidual);

    buffScheduler.close();

    if (baselineMode) {
      // Clear static StageLobbyStateStore entries created during baseline measurement.
      for (int round = 1; round <= TOTAL_ROUNDS; round++) {
        StageLobbyStateStore.forgetSession(round);
      }
      return;
    }

    int totalResiduals =
        stageLobbyResidual
            + spectatorRoomResidual
            + spectatorSessionsResidual
            + roomSpectatorsResidual
            + actorBuffsResidual
            + actorHpsResidual
            + floorsResidual
            + dungeonRunsResidual
            + endlessRiftResidual
            + roomLobbyRoomsResidual
            + roomLobbyMembershipResidual;
    assertTrue(totalResiduals == 0, "Expected 0 total residual entries, got " + totalResiduals);
    assertTrue(
        last80SlopeKbPer1k < MAX_OLD_GEN_SLOPE_KB_PER_1K,
        String.format(
            Locale.ROOT,
            "Old Gen last-80%% slope %.4f KB/1kRounds exceeded limit %.2f",
            last80SlopeKbPer1k,
            MAX_OLD_GEN_SLOPE_KB_PER_1K));
    assertTrue(
        threadDelta <= MAX_THREAD_DELTA,
        "Thread count grew by " + threadDelta + " (limit " + MAX_THREAD_DELTA + ")");
    assertTrue(
        fdDelta <= MAX_FD_DELTA,
        "Open FD count grew by " + fdDelta + " (limit " + MAX_FD_DELTA + ")");
    System.out.println("LongRunHeapThreadFdLeakSoakTest: ALL PASSED");
  }

  private static PartyModels.PartySnapshot buildParty(int partySerial, int charId, int serial) {
    PartyModels.MemberSnapshot member =
        new PartyModels.MemberSnapshot(
            charId, serial, "P" + charId, 1, 70, 1000L, 1000L, 500, 500, "V_HOME", true, false,
            "", 100L, 0, 100);
    return new PartyModels.PartySnapshot(
        partySerial, "SOAK01", "SoakParty", "KR", 1, "S_SOAK", 1, 4, false, true,
        PartyModels.LootRule.FREE_FOR_ALL, charId, "P" + charId, false, 0, List.of(member), "");
  }

  private static double computeLast80PercentSlopeKbPer1k(List<SamplePoint> samples) {
    int startIdx = Math.max(0, samples.size() / 5);
    int n = samples.size() - startIdx;
    if (n < 2) {
      return 0.0;
    }
    double sumX = 0.0;
    double sumY = 0.0;
    for (int i = startIdx; i < samples.size(); i++) {
      SamplePoint p = samples.get(i);
      sumX += p.round() / 1000.0;
      sumY += p.oldGenBytes() / 1024.0;
    }
    double meanX = sumX / n;
    double meanY = sumY / n;
    double num = 0.0;
    double den = 0.0;
    for (int i = startIdx; i < samples.size(); i++) {
      SamplePoint p = samples.get(i);
      double dx = (p.round() / 1000.0) - meanX;
      double dy = (p.oldGenBytes() / 1024.0) - meanY;
      num += dx * dy;
      den += dx * dx;
    }
    return den == 0.0 ? 0.0 : num / den;
  }

  private static long readOldGenUsedBytes() {
    for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      if (pool.getType() != MemoryType.HEAP) {
        continue;
      }
      String name = pool.getName();
      if (name != null && (name.contains("Old") || name.contains("Tenured") || name.contains("ZHeap"))) {
        return pool.getUsage().getUsed();
      }
    }
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  private static void forceGcAndSettle() throws InterruptedException {
    System.gc();
    Thread.sleep(30L);
    System.gc();
  }

  private static long openFileDescriptorCount() {
    OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
    if (os instanceof com.sun.management.UnixOperatingSystemMXBean unixOs) {
      return unixOs.getOpenFileDescriptorCount();
    }
    return -1L;
  }

  private static int mapSize(Object target, String fieldName) throws Exception {
    Field field = target.getClass().getDeclaredField(fieldName);
    field.setAccessible(true);
    return ((Map<?, ?>) field.get(target)).size();
  }

  private static int staticMapSize(Class<?> clazz, String fieldName) throws Exception {
    Field field = clazz.getDeclaredField(fieldName);
    field.setAccessible(true);
    return ((Map<?, ?>) field.get(null)).size();
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
