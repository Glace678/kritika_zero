// 【模块职责】实弹压测 L060_BuffAuthorityGuard 的 0xBB4E 门控、白名单校验、并发容量封顶及基线复现。
// 【上游入口与下游输出】独立 Java 21 main 入口，验证 L060_BuffAuthorityGuard 与隔离 BuffTickScheduler 行为。
// 【线程模型与不变量】8 线程并发压测验证全局 4096 与 actorHps 8192 封顶不越界；使用隔离实例不触碰数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 build.py，使用 javac --release 21 编译后直接运行 main。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.jfzr.balance.SoloBalance;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.data.Database;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L060_BuffAuthorityGuard;
import org.jfzr.redteam.guards.L060_BuffAuthorityGuard.BuffDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * L060 实弹渗透与压测套件（无 JUnit 依赖）。
 */
public final class L060_BuffAddAndSchedulerFuzzTest {
  private static final int PLAYER_SERIAL = 10_001;
  private static final int VICTIM_SERIAL = 20_002;
  private static final int THREAD_COUNT = 8;

  private L060_BuffAddAndSchedulerFuzzTest() {}

  public static void main(String[] args) throws Exception {
    L060_BuffAuthorityGuard.runSelfTest();
    System.out.println("L060_BuffAuthorityGuard.runSelfTest() PASS");

    runCaseA_ClientBuffEchoGate();
    runCaseB_SpecValidationAndPermanentRejection();
    runCaseC_FloodAndConcurrentCapacityCaps();
    runCaseD_RefreshConsistencyAndSaturation();
    runCaseE_BaselineReproductionAndNegativeControl();
    runCaseF_WiredProcessBadgeEchoSuppression();

    System.out.println("ALL L060 FUZZ AND STRESS CASES PASS");
  }

  /** 用例 A：非单人在线 0xBB4E 伪造载荷与跨角色 targetSerial 100% 抑制，离线编解码放行。 */
  private static void runCaseA_ClientBuffEchoGate() {
    int gmGodHash = ItemHash.of("GM_GOD_MODE");
    int legitimateHash = ItemHash.of("BUFF_SOLO_BLESSING_01");
    Set<Integer> allowedHashes = Set.of(legitimateHash);

    byte[] forgedPayload = buildBuffAddWirePayload(9001, VICTIM_SERIAL, gmGodHash, 99, 999_999.0F);
    require(
        forgedPayload.length == L060_BuffAuthorityGuard.BUFF_ADD_WIRE_SIZE,
        "0xBB4E payload length must be 30 bytes");

    ByteBuffer reader = ByteBuffer.wrap(forgedPayload).order(ByteOrder.LITTLE_ENDIAN);
    reader.getInt(); // Serial
    int decodedTargetSerial = reader.getInt();
    reader.getInt(); // CasterSerial
    reader.getInt(); // CasterOwnerSerial
    int decodedHash = reader.getInt();

    require(
        L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
            true, false, decodedTargetSerial, PLAYER_SERIAL, decodedHash, allowedHashes),
        "forged cross-actor GM_GOD_MODE must be suppressed when soloRebalanceEnabled=false");
    require(
        L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
            true, false, PLAYER_SERIAL, PLAYER_SERIAL, gmGodHash, allowedHashes),
        "forged self GM_GOD_MODE must be suppressed");
    require(
        L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
            true, false, VICTIM_SERIAL, PLAYER_SERIAL, legitimateHash, allowedHashes),
        "cross-actor legitimate buff hash must still be suppressed");
    require(
        !L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
            false, false, decodedTargetSerial, PLAYER_SERIAL, decodedHash, Set.of()),
        "offline channel (isOnlineChannel=false) must pass through for codec tests");
    require(
        !L060_BuffAuthorityGuard.shouldSuppressClientBuffEcho(
            true, false, PLAYER_SERIAL, PLAYER_SERIAL, legitimateHash, allowedHashes),
        "whitelisted self buff must be allowed");

    System.out.println("Case A (0xBB4E echo gate & offline passthrough) PASS");
  }

  /** 用例 B：0 时长永久化与超大叠层/超时长拦截。 */
  private static void runCaseB_SpecValidationAndPermanentRejection() {
    Set<String> whitelist = Set.of("BUFF_ATTACK_UP", "BUFF_PERM_AURA");

    BuffDecision zeroAndHugeStacks =
        L060_BuffAuthorityGuard.validateAndSanitizeBuffSpec(
            "BUFF_ATTACK_UP", 1, 999_999, 0L, false, whitelist);
    require(
        !zeroAndHugeStacks.allowed()
            && "PERMANENT_BUFF_DISALLOWED".equals(zeroAndHugeStacks.reasonCode()),
        "durationMs=0 with allowPermanent=false must be rejected");

    BuffDecision overDuration =
        L060_BuffAuthorityGuard.validateAndSanitizeBuffSpec(
            "BUFF_ATTACK_UP", 1, 5, 600_001L, false, whitelist);
    require(
        !overDuration.allowed() && "DURATION_EXCEEDS_LIMIT".equals(overDuration.reasonCode()),
        "durationMs=600_001L must be rejected");

    BuffDecision hugeStacks =
        L060_BuffAuthorityGuard.validateAndSanitizeBuffSpec(
            "BUFF_ATTACK_UP", 1, 999_999, 30_000L, false, whitelist);
    require(
        !hugeStacks.allowed() && "MAX_STACKS_OUT_OF_RANGE".equals(hugeStacks.reasonCode()),
        "maxStacks=999999 must be rejected");

    BuffDecision badLevel =
        L060_BuffAuthorityGuard.validateAndSanitizeBuffSpec(
            "BUFF_ATTACK_UP", 101, 5, 30_000L, false, whitelist);
    require(
        !badLevel.allowed() && "LEVEL_OUT_OF_RANGE".equals(badLevel.reasonCode()),
        "level=101 must be rejected");

    BuffDecision valid =
        L060_BuffAuthorityGuard.validateAndSanitizeBuffSpec(
            "BUFF_ATTACK_UP", 10, 5, 600_000L, false, whitelist);
    require(valid.allowed() && valid.sanitizedSpec() != null, "valid spec must be accepted");

    System.out.println("Case B (zero-duration & bounds validation) PASS");
  }

  /** 用例 C：单角色 500 条洪泛在第 65 条封顶 + 8 线程并发 5000 条全局 4096 封顶 + actorHps 8192 封顶。 */
  private static void runCaseC_FloodAndConcurrentCapacityCaps() throws Exception {
    int acceptedSingle = 0;
    int rejectedSingle = 0;
    for (int i = 0; i < 500; i++) {
      BuffDecision d =
          L060_BuffAuthorityGuard.checkSchedulerCapacity(acceptedSingle, acceptedSingle, 1, false);
      if (d.allowed()) {
        acceptedSingle++;
      } else {
        rejectedSingle++;
      }
    }
    require(acceptedSingle == 64 && rejectedSingle == 436, "single-actor 500 flood must cap at 64");
    require(
        L060_BuffAuthorityGuard.checkSchedulerCapacity(acceptedSingle, 4096, 8192, true).allowed(),
        "refresh of existing buff must bypass new-entry cap");

    int globalAccepted = runConcurrentGlobalBuffFlood(5000);
    require(
        globalAccepted == L060_BuffAuthorityGuard.MAX_GLOBAL_BUFFS,
        "global 5000 concurrent flood must cap at 4096, got " + globalAccepted);

    int hpAccepted = runConcurrentActorHpFlood(9000);
    require(
        hpAccepted == L060_BuffAuthorityGuard.MAX_GLOBAL_ACTOR_HPS,
        "actorHps 9000 concurrent flood must cap at 8192, got " + hpAccepted);

    System.out.println(
        "Case C (single=64/500, global=" + globalAccepted + "/5000, actorHps=" + hpAccepted
            + "/9000) PASS");
  }

  private static int runConcurrentGlobalBuffFlood(int totalAttempts) throws Exception {
    return runConcurrentCapacityFlood(totalAttempts, true);
  }

  private static int runConcurrentActorHpFlood(int totalAttempts) throws Exception {
    return runConcurrentCapacityFlood(totalAttempts, false);
  }

  private static int runConcurrentCapacityFlood(int totalAttempts, boolean checkGlobalBuff)
      throws Exception {
    Object lock = new Object();
    AtomicInteger acceptedCount = new AtomicInteger(0);
    AtomicReference<Throwable> error = new AtomicReference<>();
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch doneGate = new CountDownLatch(THREAD_COUNT);
    ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT);

    int perThread = totalAttempts / THREAD_COUNT;
    try {
      for (int t = 0; t < THREAD_COUNT; t++) {
        int attempts = perThread + (t == 0 ? totalAttempts % THREAD_COUNT : 0);
        pool.execute(
            () ->
                executeFloodWorker(
                    attempts, checkGlobalBuff, lock, acceptedCount, error, startGate, doneGate));
      }
      startGate.countDown();
      require(doneGate.await(15, TimeUnit.SECONDS), "concurrent flood threads timed out");
    } finally {
      pool.shutdownNow();
    }
    require(error.get() == null, "unexpected error in concurrent flood: " + error.get());
    return acceptedCount.get();
  }

  private static void executeFloodWorker(
      int attempts,
      boolean checkGlobalBuff,
      Object lock,
      AtomicInteger acceptedCount,
      AtomicReference<Throwable> error,
      CountDownLatch startGate,
      CountDownLatch doneGate) {
    try {
      startGate.await();
      for (int i = 0; i < attempts; i++) {
        tryAcquireCapacitySlot(checkGlobalBuff, lock, acceptedCount);
      }
    } catch (Throwable ex) {
      error.compareAndSet(null, ex);
    } finally {
      doneGate.countDown();
    }
  }

  private static void tryAcquireCapacitySlot(
      boolean checkGlobalBuff, Object lock, AtomicInteger acceptedCount) {
    synchronized (lock) {
      int current = acceptedCount.get();
      BuffDecision decision =
          checkGlobalBuff
              ? L060_BuffAuthorityGuard.checkSchedulerCapacity(0, current, 0, false)
              : L060_BuffAuthorityGuard.checkSchedulerCapacity(0, 0, current, false);
      if (decision.allowed()) {
        acceptedCount.incrementAndGet();
      }
    }
  }

  /** 用例 D：叠层刷新统一使用 existing.spec.durationMs() 且在 Long.MAX_VALUE - 100 饱和不溢出。 */
  private static void runCaseD_RefreshConsistencyAndSaturation() {
    long nowMs = 1_700_000_000_000L;
    long existingDurationMs = 15_000L;
    long refreshed =
        L060_BuffAuthorityGuard.resolveRefreshEndTimeMs(nowMs, existingDurationMs, true);
    require(
        refreshed == nowMs + existingDurationMs,
        "refresh must use existing spec durationMs");

    long nearMaxNow = Long.MAX_VALUE - 100L;
    long saturated =
        L060_BuffAuthorityGuard.resolveRefreshEndTimeMs(nearMaxNow, 5_000L, true);
    require(
        saturated == Long.MAX_VALUE && saturated > 0L,
        "refresh near Long.MAX_VALUE must saturate to Long.MAX_VALUE without wraparound");

    long noRefresh =
        L060_BuffAuthorityGuard.resolveRefreshEndTimeMs(nowMs, existingDurationMs, false);
    require(noRefresh == -1L, "refreshOnStack=false must return -1L");

    System.out.println("Case D (refresh consistency & saturating addition) PASS");
  }

  /** 用例 E：隔离 BuffTickScheduler 验证接线后 C5 拒绝契约（0 时长拒收、500 条洪泛封顶 64、HP 8192 封顶、白名单拒收、刷新一致）与 Case 8 地板阴性对照。 */
  private static void runCaseE_BaselineReproductionAndNegativeControl() {
    long nowMs = 1_000_000L;
    try (BuffTickScheduler scheduler = new BuffTickScheduler(null, null)) {
      BuffTickScheduler.BuffSpec permSpec =
          new BuffTickScheduler.BuffSpec(
              "C5_PERM_ZERO", "debug", 1, 1, 0L, 0L, 0.0, 0.0, Map.of(), true, false);
      boolean permZeroRejected = false;
      try {
        scheduler.applyBuff(PLAYER_SERIAL, PLAYER_SERIAL, permSpec, nowMs);
      } catch (IllegalArgumentException expected) {
        permZeroRejected = expected.getMessage() != null
            && expected.getMessage().contains("PERMANENT_BUFF_DISALLOWED");
      }
      require(permZeroRejected, "wired C5 must reject durationMs=0 when global=false");

      int floodAccepted = 0;
      int floodRejected = 0;
      for (int i = 0; i < 500; i++) {
        BuffTickScheduler.BuffSpec floodSpec =
            new BuffTickScheduler.BuffSpec(
                "C5_FLOOD_" + i, "debug", 1, 1, 60_000L, 0L, 0.0, 0.0, Map.of(), false, false);
        try {
          scheduler.applyBuff(PLAYER_SERIAL, PLAYER_SERIAL, floodSpec, nowMs);
          floodAccepted++;
        } catch (IllegalStateException expected) {
          floodRejected++;
        }
      }
      List<BuffTickScheduler.BuffSnapshot> active = scheduler.activeBuffs(PLAYER_SERIAL, nowMs);
      int activeCount = active.size();
      require(
          floodAccepted == L060_BuffAuthorityGuard.MAX_BUFFS_PER_ACTOR
              && floodRejected == 500 - L060_BuffAuthorityGuard.MAX_BUFFS_PER_ACTOR
              && activeCount <= L060_BuffAuthorityGuard.MAX_BUFFS_PER_ACTOR
              && activeCount == L060_BuffAuthorityGuard.MAX_BUFFS_PER_ACTOR,
          "wired C5 500-buff flood must cap at 64, got active=" + activeCount);

      // 叠层刷新必须对齐 existing.spec.durationMs()，而非新入参的短时长
      BuffTickScheduler.BuffSpec initialRefresh =
          new BuffTickScheduler.BuffSpec(
              "C5_REFRESH_SPEC", "buff", 1, 5, 20_000L, 0L, 0.0, 0.0, Map.of(), true, false);
      BuffTickScheduler.BuffSpec mismatchedReapply =
          new BuffTickScheduler.BuffSpec(
              "C5_REFRESH_SPEC", "buff", 1, 5, 1_000L, 0L, 0.0, 0.0, Map.of(), true, false);
      scheduler.applyBuff(VICTIM_SERIAL, PLAYER_SERIAL, initialRefresh, nowMs);
      BuffTickScheduler.BuffSnapshot refreshed =
          scheduler.applyBuff(VICTIM_SERIAL, PLAYER_SERIAL, mismatchedReapply, nowMs + 5_000L);
      require(
          refreshed.endTimeMs() == nowMs + 5_000L + 20_000L,
          "refresh must align with existing.spec.durationMs()");

      // actorHps 全局容量 8192 封顶，已有角色更新不受影响
      for (int i = 1; i <= L060_BuffAuthorityGuard.MAX_GLOBAL_ACTOR_HPS + 200; i++) {
        scheduler.setActorHp(i, 100.0, 100.0);
      }
      require(
          scheduler.actorHp(L060_BuffAuthorityGuard.MAX_GLOBAL_ACTOR_HPS) == 100.0,
          "actorHps entry 8192 must be accepted");
      require(
          scheduler.actorHp(L060_BuffAuthorityGuard.MAX_GLOBAL_ACTOR_HPS + 1) == -1.0,
          "actorHps entry 8193 must be rejected at cap");
      scheduler.setActorHp(1, 50.0, 100.0);
      require(scheduler.actorHp(1) == 50.0, "updating existing actorHp at cap must remain allowed");

      // Case 8 阴性对照：BuffTickScheduler.addFloor 既有 Long.MAX_VALUE 与 NaN 防护必须保持有效
      scheduler.addFloor(
          new BuffTickScheduler.FloorEffect(
              PLAYER_SERIAL, 1, "C8_MAX_END", 0F, 0F, 0F, 0F, 0F, 1F, Long.MAX_VALUE, true));
      scheduler.addFloor(
          new BuffTickScheduler.FloorEffect(
              PLAYER_SERIAL, 2, "C8_NAN_POS", Float.NaN, 0F, 0F, 0F, 0F, 1F, nowMs + 5000L, true));
      int acceptedFloors = scheduler.activeFloors(nowMs).size();
      require(acceptedFloors == 0, "Case 8 negative control addFloor must reject invalid floors");

      System.out.println(
          "Case E [wired C5] perm(dur=0)_rejected=" + permZeroRejected
              + ", flood_500_activeBuffs=" + activeCount
              + " | [negative C8] accepted=" + acceptedFloors + " PASS");
    }

    // 白名单模式校验：显式注入 allowedBuffIds 时拒绝非白名单 buffId
    try (BuffTickScheduler whitelisted =
        new BuffTickScheduler(200L, null, null, Set.of("ALLOWED_BUFF_1"))) {
      BuffTickScheduler.BuffSpec allowed =
          new BuffTickScheduler.BuffSpec(
              "ALLOWED_BUFF_1", "buff", 1, 1, 10_000L, 0L, 0.0, 0.0, Map.of(), true, false);
      BuffTickScheduler.BuffSpec denied =
          new BuffTickScheduler.BuffSpec(
              "UNLISTED_BUFF", "buff", 1, 1, 10_000L, 0L, 0.0, 0.0, Map.of(), true, false);
      require(
          whitelisted.applyBuff(PLAYER_SERIAL, PLAYER_SERIAL, allowed, nowMs).stacks() == 1,
          "whitelisted buffId must be accepted");
      boolean rejectedUnlisted = false;
      try {
        whitelisted.applyBuff(PLAYER_SERIAL, PLAYER_SERIAL, denied, nowMs);
      } catch (IllegalArgumentException expected) {
        rejectedUnlisted = expected.getMessage() != null
            && expected.getMessage().contains("BUFF_ID_NOT_WHITELISTED");
      }
      require(rejectedUnlisted, "non-whitelisted buffId must be rejected when whitelist is configured");
    }
  }

  /** 用例 F：直调 P12WaveRouter 验证非单人在线 0xBB4E 回显抑制与离线编解码透传。 */
  private static void runCaseF_WiredProcessBadgeEchoSuppression() throws Exception {
    Path dbFile = Files.createTempFile("l060-badge-", ".db");
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      require(!db.solo().enabled(), "Case F requires solo().enabled() == false");
      byte[] raw30 = buildBuffAddWirePayload(9001, PLAYER_SERIAL, ItemHash.of("GM_GOD_MODE"), 10, 60.0F);

      Session online = new Session("l060-online", channel, Stage.GAME);
      online.characterId(1);
      online.playerSerial(PLAYER_SERIAL);
      List<Packet> onlineSink = new ArrayList<>();
      byte[] framed33 = wrapNativeRequest(P12CombatStageService.OP_BUFF_ADD, raw30);
      boolean onlineHandled = P12WaveRouter.dispatch(
          db, online, new Packet(P12CombatStageService.OP_BUFF_ADD, framed33), onlineSink::add);
      require(onlineHandled && onlineSink.isEmpty(),
          "online 0xBB4E echo must be handled and suppressed when solo disabled");

      Session offline = new Session("l060-offline", null, Stage.GAME);
      offline.characterId(1);
      List<Packet> offlineSink = new ArrayList<>();
      boolean offlineHandled = P12WaveRouter.dispatch(
          db, offline, new Packet(P12CombatStageService.OP_BUFF_ADD, raw30), offlineSink::add);
      require(offlineHandled && offlineSink.size() == 1,
          "offline 0xBB4E codec test must still pass through");
      Map<String, Object> decoded =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12CombatStageService.OP_BUFF_ADD),
              offlineSink.get(0).body());
      require(((Number) decoded.get("RandomSeed")).intValue() == 0x13572468,
          "offline 0xBB4E RandomSeed must round-trip intact");
      System.out.println("Case F (wired P12CombatStageService 0xBB4E online suppression & offline passthrough) PASS");
      var engine = P12WaveRouter.batchEngineFor(db);
      if (engine != null) {
        engine.close();
      }
    } finally {
      channel.finishAndReleaseAll();
      Files.deleteIfExists(dbFile);
    }
  }

  private static byte[] wrapNativeRequest(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 1; // seq byte
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crc16Step(crc, total);
    crc = crc16Step(crc, total >>> 8);
    crc = crc16Step(crc, stream);
    crc = crc16Step(crc, stream >>> 8);
    crc = crc16Step(crc, opcode);
    crc = crc16Step(crc, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crc16Step(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return body;
  }

  private static int crc16Step(int value, int input) {
    int cur = ((value >>> 8) ^ (input & 0xFF)) << 8;
    for (int bit = 0; bit < 8; bit++) {
      cur = ((cur << 1) ^ ((cur & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return ((value << 8) & 0xFFFF) ^ cur;
  }

  private static byte[] buildBuffAddWirePayload(
      int serial, int targetSerial, int buffHash, int level, float durationSec) {
    ByteBuffer buf =
        ByteBuffer.allocate(L060_BuffAuthorityGuard.BUFF_ADD_WIRE_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN);
    buf.putInt(serial);
    buf.putInt(targetSerial);
    buf.putInt(PLAYER_SERIAL);
    buf.putInt(PLAYER_SERIAL);
    buf.putInt(buffHash);
    buf.putShort((short) level);
    buf.putFloat(durationSec);
    buf.putInt(0x13572468);
    return buf.array();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L060_BuffAddAndSchedulerFuzzTest failed: " + message);
    }
  }
}
