// 【模块职责】验证 SceneTransitionGate 六阶段单调场景纪元、切图跃迁锁、并发抗竞态与无泄漏回收。
// 【上游入口与下游输出】独立回归入口；直接驱动生产 SceneTransitionGate、SceneOwnership 与 Session。
// 【线程模型与不变量】覆盖单线程六阶段全路径与多线程并发切图夹带双包，零误放行且断线会话可 GC 回收。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增切图阶段或读条白名单时同步补充本回归用例。
package org.jfzr.zenith;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.gateway.SceneOwnership;
import org.jfzr.gateway.SceneTransitionGate;
import org.jfzr.gateway.SceneTransitionGate.DenyReason;
import org.jfzr.gateway.SceneTransitionGate.SceneEpochToken;
import org.jfzr.gateway.SceneTransitionGate.ScenePhase;
import org.jfzr.gateway.SceneTransitionGate.ScenePolicy;
import org.jfzr.gateway.SceneTransitionGate.TransitionDecision;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L047SceneEpochTransitionTest {
  private static final int[] VANILLA_LOADING_ALLOWED = {
    65175, 36188, 36915, 2828, 53775, 37951, 43611, 0x7B9C
  };
  private static final int[] BANNED_LOADING_OPCODES = {
    4761, 0xD102, 0xF707, 46725, 58300, 0x97DB
  };

  private static final int OP_STAGE_CLEAR = 15295;
  private static final int OP_STAGE_REWARD = 0x1B1D;
  private static final int OP_INVENTORY_PICKUP = 0x825B;
  private static final int OP_ECONOMY_SHOP_2878 = 0x2878;
  private static final int OP_ECONOMY_SHOP_BE87 = 0xBE87;
  private static final int OP_ECONOMY_ENHANCE = 0xE61E;
  private static final int OP_TOWN_TRAVEL_EE28 = 0xEE28;
  private static final int OP_DUNGEON_COMBAT_A99E = 0xA99E;
  private static final int OP_ACCOUNT_OPTION_QUERY = 0x80EA;

  private static int checks;

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static byte[] identityFrame(int actorSerial) {
    return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(0).putInt(actorSerial).array();
  }

  private static void testSixStageMonotonicLifecycle() {
    SceneTransitionGate gate = new SceneTransitionGate();
    Session session = new Session("s-lifecycle", null, Stage.GAME);

    // Stage 1: LOGIN (blank account must be denied with UNAUTHENTICATED)
    SceneEpochToken loginToken = gate.snapshotToken(session);
    check(loginToken.isValid(), "login token valid");
    check(loginToken.phase() == ScenePhase.LOGIN, "initial phase is LOGIN");
    TransitionDecision unauthSwitch =
        gate.validateInFlight(session, loginToken.epoch(), ScenePolicy.forOpcode(46725, false));
    check(
        !unauthSwitch.allowed() && unauthSwitch.reason() == DenyReason.UNAUTHENTICATED,
        "blank-account switch-channel rejected as UNAUTHENTICATED");
    TransitionDecision unauthOption =
        gate.validateInFlight(
            session, loginToken.epoch(), ScenePolicy.forOpcode(OP_ACCOUNT_OPTION_QUERY, false));
    check(
        !unauthOption.allowed() && unauthOption.reason() == DenyReason.UNAUTHENTICATED,
        "blank-account 0x80EA rejected as UNAUTHENTICATED");

    // Stage 2: LOGIN -> CHARACTER_SELECT
    SceneEpochToken beginCharSelect = gate.beginTransition(session, ScenePhase.CHARACTER_SELECT);
    check(beginCharSelect.epoch() > loginToken.epoch(), "epoch monotonic on begin CHARACTER_SELECT");
    session.account("tester01");
    SceneEpochToken charSelectToken = gate.commitTransition(session);
    check(charSelectToken.epoch() > beginCharSelect.epoch(), "epoch monotonic on commit CHARACTER_SELECT");
    check(charSelectToken.phase() == ScenePhase.CHARACTER_SELECT, "phase is CHARACTER_SELECT");
    check(
        gate.validateInFlight(session, charSelectToken.epoch(), ScenePolicy.forOpcode(58300, false)).allowed(),
        "list players allowed in CHARACTER_SELECT");

    // Stage 3: CHARACTER_SELECT -> VILLAGE
    SceneEpochToken beginVillage = gate.beginTransition(session, ScenePhase.VILLAGE);
    check(beginVillage.epoch() > charSelectToken.epoch(), "epoch monotonic on begin VILLAGE");
    session.characterId(1001);
    session.villageEntry(true);
    session.currentStage("Village_01");
    session.playerSerial(4096);
    SceneEpochToken villageToken = gate.commitTransition(session);
    check(villageToken.epoch() > beginVillage.epoch(), "epoch monotonic on commit VILLAGE");
    check(villageToken.phase() == ScenePhase.VILLAGE, "phase is VILLAGE");
    check(
        gate.validateInFlight(
                session,
                villageToken.epoch(),
                ScenePolicy.forOpcode(OP_ECONOMY_SHOP_2878, true, ScenePhase.VILLAGE))
            .allowed(),
        "town shop allowed in VILLAGE");

    // Stage 4: VILLAGE -> DUNGEON
    SceneEpochToken beginDungeon = gate.beginTransition(session, ScenePhase.DUNGEON);
    check(beginDungeon.epoch() > villageToken.epoch(), "epoch monotonic on begin DUNGEON");
    session.villageEntry(false);
    session.currentStage("Stage_01_01");
    session.dungeonRunId("run-001");
    session.loadRound(1);
    session.playerSerial(4097);
    SceneEpochToken dungeonToken = gate.commitTransition(session);
    check(dungeonToken.epoch() > beginDungeon.epoch(), "epoch monotonic on commit DUNGEON");
    check(dungeonToken.phase() == ScenePhase.DUNGEON, "phase is DUNGEON");
    check(
        gate.validateInFlight(
                session,
                dungeonToken.epoch(),
                ScenePolicy.forOpcode(OP_INVENTORY_PICKUP, true, ScenePhase.DUNGEON))
            .allowed(),
        "pickup allowed in DUNGEON");

    // Stage 5: DUNGEON -> SETTLEMENT
    SceneEpochToken beginSettlement = gate.beginTransition(session, ScenePhase.SETTLEMENT);
    check(beginSettlement.epoch() > dungeonToken.epoch(), "epoch monotonic on begin SETTLEMENT");
    SceneEpochToken settlementToken = gate.commitTransition(session);
    check(settlementToken.epoch() > beginSettlement.epoch(), "epoch monotonic on commit SETTLEMENT");
    check(settlementToken.phase() == ScenePhase.SETTLEMENT, "phase is SETTLEMENT");
    check(
        gate.validateInFlight(
                session,
                settlementToken.epoch(),
                ScenePolicy.forOpcode(OP_STAGE_CLEAR, true, ScenePhase.SETTLEMENT))
            .allowed(),
        "stage clear allowed in SETTLEMENT");

    // Stage 6: SETTLEMENT -> RETURN_VILLAGE
    SceneEpochToken beginReturn = gate.beginTransition(session, ScenePhase.RETURN_VILLAGE);
    check(beginReturn.epoch() > settlementToken.epoch(), "epoch monotonic on begin RETURN_VILLAGE");
    session.villageEntry(true);
    session.currentStage("Village_01");
    session.dungeonRunId(null);
    session.loadRound(0);
    session.playerSerial(4098);
    SceneEpochToken returnToken = gate.commitTransition(session);
    check(returnToken.epoch() > beginReturn.epoch(), "epoch monotonic on commit RETURN_VILLAGE");
    check(returnToken.phase() == ScenePhase.RETURN_VILLAGE, "phase is RETURN_VILLAGE");
    check(
        gate.validateInFlight(
                session,
                returnToken.epoch(),
                ScenePolicy.forOpcode(OP_ECONOMY_ENHANCE, true))
            .allowed(),
        "enhance allowed after RETURN_VILLAGE commit");

    // All older epochs from stages 1..5 must be rejected as STALE_SCENE_EPOCH.
    for (long oldEpoch :
        new long[] {
          loginToken.epoch(),
          charSelectToken.epoch(),
          villageToken.epoch(),
          dungeonToken.epoch(),
          settlementToken.epoch()
        }) {
      TransitionDecision stale =
          gate.validateInFlight(session, oldEpoch, ScenePolicy.forOpcode(OP_STAGE_CLEAR, true));
      check(!stale.allowed() && stale.reason() == DenyReason.STALE_SCENE_EPOCH, "old epoch rejected");
    }
  }

  private static void testLoadingWindowSmugglingAndVanillaAllowlist() {
    SceneTransitionGate gate = new SceneTransitionGate();
    Session session = new Session("s-loading", null, Stage.GAME);
    session.account("tester02");
    session.characterId(2002);
    session.villageEntry(false);
    session.currentStage("Stage_02_01");
    session.dungeonRunId("run-002");
    session.playerSerial(8801);

    SceneEpochToken beforeLoad = gate.snapshotToken(session);
    SceneEpochToken loadingToken = gate.beginTransition(session, ScenePhase.RETURN_VILLAGE);
    check(loadingToken.transitioning(), "token marks transitioning");
    check(loadingToken.phase() == ScenePhase.LOADING, "phase is LOADING during transition");

    // 1) All 8 authoritative loading-allowed opcodes must pass with current loading epoch.
    check(VANILLA_LOADING_ALLOWED.length == 8, "vanilla loading allowlist has exactly 8 opcodes");
    for (int op : VANILLA_LOADING_ALLOWED) {
      check(SceneTransitionGate.isLoadingAllowedOpcode(op), "vanilla loading opcode recognized: " + op);
      TransitionDecision allowed =
          gate.validateInFlight(session, loadingToken.epoch(), ScenePolicy.forOpcode(op, true));
      check(allowed.allowed(), "vanilla loading opcode must pass during LOADING: " + op);
    }

    // 1b) All 6 previously-drifted gateway opcodes must be rejected during LOADING.
    for (int op : BANNED_LOADING_OPCODES) {
      check(!SceneTransitionGate.isLoadingAllowedOpcode(op), "banned opcode not in loading allowlist: " + op);
      TransitionDecision denied =
          gate.validateInFlight(session, loadingToken.epoch(), ScenePolicy.forOpcode(op, false));
      check(
          !denied.allowed() && denied.reason() == DenyReason.TRANSITION_IN_PROGRESS,
          "banned opcode must fail TRANSITION_IN_PROGRESS during LOADING: " + op);
    }

    // 2) Smuggled dungeon clear, reward, pickup, and town trade/enhance must be 100% rejected.
    int[] smuggledOps = {
      OP_STAGE_CLEAR,
      OP_STAGE_REWARD,
      OP_INVENTORY_PICKUP,
      OP_ECONOMY_SHOP_2878,
      OP_ECONOMY_SHOP_BE87,
      OP_ECONOMY_ENHANCE
    };
    for (int op : smuggledOps) {
      check(!SceneTransitionGate.isLoadingAllowedOpcode(op), "smuggled opcode not in loading allowlist");
      TransitionDecision withCurrentEpoch =
          gate.validateInFlight(session, loadingToken.epoch(), ScenePolicy.forOpcode(op, true));
      check(
          !withCurrentEpoch.allowed() && withCurrentEpoch.reason() == DenyReason.TRANSITION_IN_PROGRESS,
          "smuggled opcode with current loading epoch must fail TRANSITION_IN_PROGRESS: " + op);

      TransitionDecision withStaleEpoch =
          gate.validateInFlight(session, beforeLoad.epoch(), ScenePolicy.forOpcode(op, true));
      check(
          !withStaleEpoch.allowed() && withStaleEpoch.reason() == DenyReason.STALE_SCENE_EPOCH,
          "smuggled opcode with pre-loading epoch must fail STALE_SCENE_EPOCH: " + op);
    }

    // 3) Also verify LoadingGate.open() alone enforces loading transition without explicit beginTransition.
    gate.commitTransition(session, ScenePhase.VILLAGE);
    session.gate().open("enter-dungeon");
    SceneEpochToken gateOpenToken = gate.snapshotToken(session);
    check(gateOpenToken.transitioning(), "LoadingGate.isOpen forces transitioning=true");
    TransitionDecision blockedByGate =
        gate.validateInFlight(session, gateOpenToken.epoch(), ScenePolicy.forOpcode(OP_STAGE_CLEAR, true));
    check(
        !blockedByGate.allowed() && blockedByGate.reason() == DenyReason.TRANSITION_IN_PROGRESS,
        "LoadingGate.open blocks non-loading opcode");
    session.gate().discard("test cleanup");
  }

  private static void testPassiveFingerprintDriftAndCharacterSwitch() {
    SceneTransitionGate gate = new SceneTransitionGate();
    Session session = new Session("s-drift", null, Stage.GAME);
    session.account("tester03");
    session.characterId(3001);
    session.villageEntry(false);
    session.currentStage("Stage_03_01");
    session.dungeonRunId("run-3001");
    session.playerSerial(9001);

    SceneEpochToken tokenA = gate.snapshotToken(session);
    check(
        gate.verifyEpoch(session, tokenA.epoch(), ScenePolicy.forOpcode(OP_INVENTORY_PICKUP, true)).allowed(),
        "initial dungeon packet allowed");

    // Simulate character switch without explicit beginTransition.
    session.characterId(3002);
    TransitionDecision afterCharSwitch =
        gate.validateInFlight(session, tokenA.epoch(), ScenePolicy.forOpcode(OP_INVENTORY_PICKUP, true));
    check(
        !afterCharSwitch.allowed() && afterCharSwitch.reason() == DenyReason.STALE_SCENE_EPOCH,
        "character switch invalidates prior epoch");

    // Simulate dungeonRunId change (re-entry / return to village).
    SceneEpochToken tokenB = gate.snapshotToken(session);
    session.dungeonRunId("run-3002");
    TransitionDecision afterRunChange =
        gate.validateInFlight(session, tokenB.epoch(), ScenePolicy.forOpcode(OP_STAGE_REWARD, true));
    check(
        !afterRunChange.allowed() && afterRunChange.reason() == DenyReason.STALE_SCENE_EPOCH,
        "dungeonRunId change invalidates prior epoch");

    // Simulate stage change + serial change.
    SceneEpochToken tokenC = gate.snapshotToken(session);
    session.currentStage("Village_02");
    session.villageEntry(true);
    session.playerSerial(9002);
    TransitionDecision afterReturn =
        gate.validateInFlight(session, tokenC.epoch(), ScenePolicy.forOpcode(OP_STAGE_CLEAR, true));
    check(
        !afterReturn.allowed() && afterReturn.reason() == DenyReason.STALE_SCENE_EPOCH,
        "return village fingerprint change invalidates prior epoch");
  }

  private static void testFailClosedAndSceneOwnershipIntegration() {
    SceneTransitionGate gate = new SceneTransitionGate();

    // Null session -> NULL_SESSION
    TransitionDecision nullDecision =
        gate.validateInFlight(null, 1L, ScenePolicy.forOpcode(OP_STAGE_CLEAR, true));
    check(!nullDecision.allowed() && nullDecision.reason() == DenyReason.NULL_SESSION, "null session rejected");
    check(!gate.snapshotToken(null).isValid(), "null session snapshot is invalid");

    // Pre-character session -> CHARACTER_REQUIRED
    Session session = new Session("s-failclosed", null, Stage.GAME);
    session.account("tester04");
    SceneEpochToken preCharToken = gate.snapshotToken(session);
    TransitionDecision noChar =
        gate.validateInFlight(session, preCharToken.epoch(), ScenePolicy.forOpcode(OP_STAGE_CLEAR, true));
    check(!noChar.allowed() && noChar.reason() == DenyReason.CHARACTER_REQUIRED, "pre-character rejected");

    // Valid character + SceneOwnership joint verification
    session.characterId(4001);
    session.villageEntry(true);
    session.currentStage("Village_01");
    session.playerSerial(7777);
    SceneEpochToken activeToken = gate.snapshotToken(session);
    byte[] validBody = identityFrame(7777);
    byte[] wrongBody = identityFrame(7778);

    check(
        SceneOwnership.matchesSessionEpoch(
            gate, session, 7777, validBody, activeToken.epoch(), ScenePolicy.forOpcode(OP_ECONOMY_SHOP_2878, true)),
        "matching serial and active epoch allowed");
    TransitionDecision wrongSerial =
        SceneOwnership.verifyWithEpoch(
            gate, session, 7777, wrongBody, activeToken.epoch(), ScenePolicy.forOpcode(OP_ECONOMY_SHOP_2878, true));
    check(
        !wrongSerial.allowed() && wrongSerial.reason() == DenyReason.OWNERSHIP_MISMATCH,
        "mismatched 0x1DD9 serial rejected with OWNERSHIP_MISMATCH");

    // Evict must invalidate previous epoch (global monotonic counter prevents epoch reuse).
    gate.evict(session);
    TransitionDecision afterEvict =
        gate.validateInFlight(session, activeToken.epoch(), ScenePolicy.forOpcode(OP_ECONOMY_SHOP_2878, true));
    check(
        !afterEvict.allowed() && afterEvict.reason() == DenyReason.STALE_SCENE_EPOCH,
        "evicted session old epoch must not collide with fresh epoch");

    // Revoked session -> SESSION_REVOKED
    SceneEpochToken beforeRevoke = gate.snapshotToken(session);
    session.revoke();
    check(!gate.snapshotToken(session).isValid(), "revoked session snapshot invalid");
    TransitionDecision revokedDecision =
        gate.validateInFlight(session, beforeRevoke.epoch(), ScenePolicy.forOpcode(OP_ECONOMY_SHOP_2878, true));
    check(
        !revokedDecision.allowed() && revokedDecision.reason() == DenyReason.SESSION_REVOKED,
        "revoked session rejected with SESSION_REVOKED");
  }

  private static void testConcurrentTransitionsAndLeakSafety() throws Exception {
    SceneTransitionGate gate = new SceneTransitionGate();
    Session session = new Session("s-concurrent", null, Stage.GAME);
    session.account("tester05");
    session.characterId(5001);
    session.villageEntry(false);
    session.currentStage("Stage_05_01");
    session.dungeonRunId("run-5001");
    session.playerSerial(5555);

    SceneEpochToken initialStale = gate.snapshotToken(session);
    AtomicLong latestCommittedEpoch = new AtomicLong(initialStale.epoch());
    AtomicInteger falseAccepts = new AtomicInteger(0);
    CountDownLatch startLatch = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      List<Future<?>> futures = new ArrayList<>();
      // 2 transition workers cycling beginTransition -> commitTransition
      for (int w = 0; w < 2; w++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    startLatch.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  long prev = 0L;
                  for (int i = 0; i < 400; i++) {
                    SceneEpochToken loading = gate.beginTransition(session, ScenePhase.RETURN_VILLAGE);
                    if (loading.epoch() <= prev) {
                      falseAccepts.incrementAndGet();
                    }
                    // Smuggled dungeon clear during loading must ALWAYS fail.
                    if (gate.validateInFlight(
                            session, loading.epoch(), ScenePolicy.forOpcode(OP_STAGE_CLEAR, true))
                        .allowed()) {
                      falseAccepts.incrementAndGet();
                    }
                    prev = loading.epoch();
                    SceneEpochToken committed = gate.commitTransition(session, ScenePhase.VILLAGE);
                    if (committed.epoch() <= prev) {
                      falseAccepts.incrementAndGet();
                    }
                    prev = committed.epoch();
                    latestCommittedEpoch.set(committed.epoch());
                  }
                }));
      }

      // 4 attacker threads hammering with stale pre-transition token
      for (int a = 0; a < 4; a++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    startLatch.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  for (int i = 0; i < 1000; i++) {
                    TransitionDecision staleRes =
                        gate.validateInFlight(
                            session, initialStale.epoch(), ScenePolicy.forOpcode(OP_STAGE_REWARD, true));
                    if (staleRes.allowed() && latestCommittedEpoch.get() > initialStale.epoch()) {
                      falseAccepts.incrementAndGet();
                    }
                  }
                }));
      }

      startLatch.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
      check(falseAccepts.get() == 0, "concurrent transitions had 0 race-condition false accepts");
    } finally {
      pool.shutdownNow();
    }

    // Weak-key memory leak check + explicit eviction check
    SceneTransitionGate leakGate = new SceneTransitionGate();
    for (int i = 0; i < 500; i++) {
      Session transientSession = new Session("transient-" + i, null, Stage.GAME);
      transientSession.account("acc-" + i);
      leakGate.snapshotToken(transientSession);
    }
    int beforeGc = leakGate.trackedSessionCount();
    check(beforeGc > 0, "transient sessions were tracked");
    for (int round = 0; round < 6 && leakGate.trackedSessionCount() > 0; round++) {
      System.gc();
      Thread.sleep(25L);
    }
    int afterGc = leakGate.trackedSessionCount();
    check(afterGc < beforeGc, "WeakHashMap reclaimed disconnected sessions: before=" + beforeGc + " after=" + afterGc);

    Session explicit = new Session("explicit-evict", null, Stage.GAME);
    leakGate.snapshotToken(explicit);
    int withExplicit = leakGate.trackedSessionCount();
    leakGate.clearSession(explicit);
    check(leakGate.trackedSessionCount() == withExplicit - 1, "clearSession immediately evicts entry");
  }

  private static void testNonLoadingPhaseTransitionSync() {
    SceneTransitionGate gate = new SceneTransitionGate();
    Session session = new Session("s-nonloading-sync", null, Stage.GAME);
    session.account("tester06");
    session.characterId(6001);
    session.villageEntry(false);
    session.currentStage("Stage_06_01");
    session.dungeonRunId("run-6001");
    session.playerSerial(6601);

    SceneEpochToken dungeonToken = gate.snapshotToken(session);
    check(dungeonToken.phase() == ScenePhase.DUNGEON, "initial non-loading phase is DUNGEON");

    // Passive DUNGEON -> VILLAGE switch without beginTransition/LOADING.
    session.villageEntry(true);
    session.dungeonRunId(null);
    session.currentStage("Village_01");
    SceneEpochToken villageToken = gate.snapshotToken(session);
    check(villageToken.epoch() > dungeonToken.epoch(), "epoch incremented on passive scene switch");
    check(villageToken.phase() == ScenePhase.VILLAGE, "phase immediately synced to VILLAGE");

    TransitionDecision dungeonDenied =
        gate.validateInFlight(
            session,
            villageToken.epoch(),
            ScenePolicy.forOpcode(OP_DUNGEON_COMBAT_A99E, true, ScenePhase.DUNGEON));
    check(
        !dungeonDenied.allowed() && dungeonDenied.reason() == DenyReason.PHASE_MISMATCH,
        "dungeon packet 0xA99E rejected after passive switch to VILLAGE");

    TransitionDecision townAllowed =
        gate.validateInFlight(
            session,
            villageToken.epoch(),
            ScenePolicy.forOpcode(OP_TOWN_TRAVEL_EE28, true, ScenePhase.VILLAGE));
    check(townAllowed.allowed(), "town packet 0xEE28 allowed after passive switch to VILLAGE");
  }

  private static void testDualFlagDungeonPrecedence() {
    SceneTransitionGate gate = new SceneTransitionGate();
    Session session = new Session("s-dual-flag", null, Stage.GAME);
    session.account("tester07");
    session.characterId(7001);
    session.villageEntry(true);
    session.dungeonRunId("run-stale");

    SceneEpochToken token = gate.snapshotToken(session);
    check(token.phase() == ScenePhase.DUNGEON, "gate inferPhase prioritizes dungeonRunId over villageEntry");
    check(
        SceneOwnership.resolvePhase(session) == SceneOwnership.ScenePhase.DUNGEON,
        "SceneOwnership.resolvePhase prioritizes dungeonRunId over villageEntry");
  }

  private static void testLoadingAllowlistMatchesOpcodeCatalog() throws Exception {
    Class<?> catalog = Class.forName("org.jfzr.handler.OpcodeCatalog");
    Method isAllowed = catalog.getDeclaredMethod("isAllowedDuringLoading", int.class);
    isAllowed.setAccessible(true);
    int allowedCount = 0;
    for (int op = 0; op < (1 << 16); op++) {
      boolean catalogAllowed = (Boolean) isAllowed.invoke(null, op);
      boolean gateAllowed = SceneTransitionGate.isLoadingAllowedOpcode(op);
      check(
          gateAllowed == catalogAllowed,
          String.format(
              "loading allowlist mismatch for op=0x%04X gate=%b catalog=%b",
              op, gateAllowed, catalogAllowed));
      if (gateAllowed) {
        allowedCount++;
      }
    }
    check(allowedCount == 8, "expected exactly 8 loading-allowed opcodes, got " + allowedCount);
  }

  private static void testConcurrentEvictAndValidateInFlight() throws Exception {
    SceneTransitionGate gate = new SceneTransitionGate();
    Session session = new Session("s-evict-race", null, Stage.GAME);
    session.account("tester08");
    session.characterId(8001);
    session.villageEntry(true);
    session.currentStage("Village_01");
    session.playerSerial(8808);

    SceneEpochToken first = gate.snapshotToken(session);
    gate.evict(session);
    AtomicLong evictedEpoch = new AtomicLong(first.epoch());
    AtomicLong liveEpoch = new AtomicLong(gate.snapshotToken(session).epoch());
    AtomicInteger orphanedAccepts = new AtomicInteger(0);
    CountDownLatch startLatch = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(6);
    try {
      List<Future<?>> futures = new ArrayList<>();
      futures.add(
          pool.submit(
              () -> {
                try {
                  startLatch.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                for (int i = 0; i < 2000; i++) {
                  SceneEpochToken current = gate.snapshotToken(session);
                  liveEpoch.set(current.epoch());
                  gate.evict(session);
                  evictedEpoch.set(current.epoch());
                  SceneEpochToken fresh = gate.snapshotToken(session);
                  liveEpoch.set(fresh.epoch());
                }
              }));

      for (int t = 0; t < 4; t++) {
        futures.add(
            pool.submit(
                () -> {
                  try {
                    startLatch.await();
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                  }
                  ScenePolicy policy = ScenePolicy.forOpcode(OP_ECONOMY_SHOP_2878, true);
                  for (int i = 0; i < 3000; i++) {
                    long stale = evictedEpoch.get();
                    TransitionDecision decision = gate.validateInFlight(session, stale, policy);
                    if (decision.allowed()) {
                      orphanedAccepts.incrementAndGet();
                    }
                  }
                }));
      }

      futures.add(
          pool.submit(
              () -> {
                try {
                  startLatch.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                  return;
                }
                ScenePolicy policy = ScenePolicy.forOpcode(OP_ECONOMY_SHOP_2878, true);
                for (int i = 0; i < 3000; i++) {
                  gate.validateInFlight(session, liveEpoch.get(), policy);
                }
              }));

      startLatch.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
      check(orphanedAccepts.get() == 0, "concurrent evict + validateInFlight had 0 orphaned accepts");
    } finally {
      pool.shutdownNow();
    }
  }

  public static void main(String[] args) throws Exception {
    testSixStageMonotonicLifecycle();
    testLoadingWindowSmugglingAndVanillaAllowlist();
    testPassiveFingerprintDriftAndCharacterSwitch();
    testFailClosedAndSceneOwnershipIntegration();
    testConcurrentTransitionsAndLeakSafety();
    testNonLoadingPhaseTransitionSync();
    testDualFlagDungeonPrecedence();
    testLoadingAllowlistMatchesOpcodeCatalog();
    testConcurrentEvictAndValidateInFlight();
    System.out.println("L047SceneEpochTransitionTest PASSED checks=" + checks);
  }
}
