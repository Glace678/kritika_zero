/* 【模块职责】为关卡战斗兼容调用提供包体构造和房间状态委托。
 * 【上游入口与下游输出】GameHandler、GameContext 与 StageBusinessFrames 使用；实际命中及扣血由 StageCombatState 管理。
 * 【线程模型与不变量】按会话进入对应战斗状态；不要把诊断序号当作当前房间角色身份。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改边界先跑 StageRoomIntegrationRegression 与 ToughnessRegression；不要混淆包体与权威结算。
 */

package org.jfzr.protocol;

import org.jfzr.feature.Phase8GameplayRouter;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.jfzr.session.Session;

/**
 * Binary facade for offline probes. Production state is always supplied explicitly from Session; a
 * no-session caller can never observe a live room.
 */
public final class CombatHandler {
  static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CombatHandler.class);
  public static final int HIT_MAGIC = StageCombatState.HIT_MAGIC;
  public static final int WARP_GATE_RESULT = StageCombatState.WARP_GATE_RESULT;

  private CombatHandler() {}

  private static final class Standalone {
    static final ThreadLocal<StageCombatState> STATE =
        ThreadLocal.withInitial(StageCombatState::new);
  }

  private static StageCombatState state(Session session) {
    return session == null ? Standalone.STATE.get() : session.stageRoom().combat();
  }

  public static int playerSerial() {
    return state(null).playerSerial();
  }

  public static Map<Integer, String> monsterSerials() {
    return state(null).monsterSerials();
  }

  public static void noteFrame(
      Session clientSession, int noteFrameIndex, int inputNoteFrameIndex, byte[] payload) {
    state(clientSession).noteFrame(clientSession, noteFrameIndex, inputNoteFrameIndex, payload);
  }

  public static int flushPendingAlive(Session clientSession) {
    return state(clientSession).flushPendingAlive(clientSession);
  }

  public static Map<String, Integer> sectorKindCount() {
    return state(null).sectorKindCount();
  }

  public static int sectorClassified() {
    return state(null).sectorClassified();
  }

  public static int sectorAliveCount() {
    return state(null).sectorAliveCount();
  }

  public static int pendingAliveCount() {
    return state(null).pendingAliveCount();
  }

  public static double[] npcHp(String npcHpKey) {
    return StageCombatState.npcHp(npcHpKey);
  }

  public static int onHitReport(
      Session clientSession, byte[] payload, BiConsumer<Integer, byte[]> emit) {
    StageCombatState combat = state(clientSession);
    int appliedHits;
    synchronized (combat) {
    int playerSerial = clientSession != null ? clientSession.playerSerial() : 0;
    long exBefore = combat.casts.exContactsTaken();
    int[] playerAttackHits = new int[1];
    try {
    BiConsumer<Integer, byte[]> trackingEmit =
        (opcode, body) -> {
          if (isPlayerAttackHpFrame(playerSerial, opcode, body)) {
            playerAttackHits[0]++;
          }
          if (emit != null) {
            emit.accept(opcode, body);
          }
        };
    appliedHits = combat.onHitReport(clientSession, payload, trackingEmit);
    } catch (ArithmeticException ex) {
      long characterId = clientSession == null ? 0L : clientSession.characterId();
      int payloadLength = payload == null ? -1 : payload.length;
      log.warn("[combat] 0xA6B8 onHitReport arithmetic failure isolated: characterId={} payloadLen={} error={}",
          characterId, payloadLength, ex.getMessage(), ex);
      return 0;
    }
    if (appliedHits > 0 && clientSession != null && clientSession.characterId() > 0) {
      int settledPlayerHits = Math.min(appliedHits, playerAttackHits[0]);
      long exHits = Math.max(0L, combat.casts.exContactsTaken() - exBefore);
      int nonExHits = (int) Math.max(0L, settledPlayerHits - exHits);
      if (nonExHits > 0) {
        combat.casts.recordAuthoritativeHits(clientSession.characterId(), nonExHits);
        Phase8GameplayRouter.chargeServerAwakeningGauge(
            clientSession.characterId(), nonExHits * 10L);
      }
      }
    }
    return appliedHits;
  }

  public static double exGauge(Session clientSession) {
    if (clientSession == null || clientSession.characterId() <= 0) {
      return 0.0;
    }
    StageCombatState combat = state(clientSession);
    synchronized (combat) {
      return combat.casts.exGauge(clientSession.characterId());
    }
  }

  static boolean isPlayerAttackHpFrame(int playerSerial, Integer opcode, byte[] body) {
    if (playerSerial == 0 || opcode == null || opcode != 59254 || body == null || body.length < 18) {
      return false;
    }
    if (StageCombatState.OUTPUT.showUi() && body[13] == 0) {
      return false;
    }
    int actorSerial = StageCombatWire.readU32(body, 0);
    int sourceSerial = StageCombatWire.readU32(body, 14);
    return sourceSerial == playerSerial && actorSerial != playerSerial;
  }

  public static int onPlayerStatusDelta(
      Session clientSession, String onPlayerStatusDeltaKey, BiConsumer<Integer, byte[]> emit) {
    return state(clientSession).onPlayerStatusDelta(clientSession, onPlayerStatusDeltaKey, emit);
  }

  public static double monsterMaxHp(int monsterMaxHpIndex) {
    return state(null).monsterMaxHp(monsterMaxHpIndex);
  }

  public static byte[] buildChangeHpResult(
      int changeHpResultIndex,
      double amount,
      boolean enabled,
      boolean inputEnabled,
      int inputChangeHpResultIndex) {
    return StageCombatState.buildChangeHpResult(
        changeHpResultIndex, amount, enabled, inputEnabled, inputChangeHpResultIndex);
  }

  public static int readU32Static(byte[] payload, int offset) {
    return StageCombatState.readU32Static(payload, offset);
  }

  public static int readI32(byte[] payload, int offset) {
    return StageCombatState.readI32(payload, offset);
  }

  public static byte[] buildDestroyActorsFrame(int... numbers) {
    return StageCombatState.buildDestroyActorsFrame(numbers);
  }

  public static int[] aliveSerials() {
    return state(null).aliveSerials();
  }

  public static void markDestroyed(int[] numbers) {
    state(null).markDestroyed(numbers);
  }

  public static byte[] buildDestroyActorsReply(byte[] payload) {
    return StageCombatState.buildDestroyActorsReply(payload);
  }

  public static byte[] buildDestroyActorsReply(byte[] payload, int[] numbers) {
    return StageCombatState.buildDestroyActorsReply(payload, numbers);
  }

  public static void setBossSerial(int setBossSerialIndex) {
    state(null).setBossSerial(setBossSerialIndex);
  }

  public static int bossSerial() {
    return state(null).bossSerial();
  }

  public static boolean settlementDone() {
    return state(null).settlementDone();
  }

  public static boolean takeSettlementRequested() {
    return state(null).takeSettlementRequested();
  }

  public static void setCurrentSector(Session clientSession, String setCurrentSectorKey) {
    state(clientSession).setCurrentSector(clientSession, setCurrentSectorKey);
  }

  public static void setCurrentSectorQuiet(Session clientSession, String setCurrentSectorQuietKey) {
    state(clientSession).setCurrentSectorQuiet(clientSession, setCurrentSectorQuietKey);
  }

  public static String currentSector() {
    return state(null).currentSector();
  }

  public static boolean isBossSector() {
    return state(null).isBossSector();
  }

  public static boolean isBossSector(Session clientSession) {
    return state(clientSession).isBossSector(clientSession);
  }

  public static boolean onMonsterDeath(Session clientSession, int onMonsterDeathIndex) {
    return state(clientSession).onMonsterDeath(clientSession, onMonsterDeathIndex);
  }

  public static int[] sectorTailWithoutSpawn(
      int sectorTailWithoutSpawnIndex,
      int inputSectorTailWithoutSpawnIndex,
      int localSectorTailWithoutSpawnIndex,
      int sectorTailWithoutSpawnIndex2) {
    return StageCombatState.sectorTailWithoutSpawn(
        sectorTailWithoutSpawnIndex,
        inputSectorTailWithoutSpawnIndex,
        localSectorTailWithoutSpawnIndex,
        sectorTailWithoutSpawnIndex2);
  }

  public static boolean onActorDestroyed(Session clientSession, int onActorDestroyedIndex) {
    return state(clientSession).onActorDestroyed(clientSession, onActorDestroyedIndex);
  }

  public static boolean sendSectorClearProbe(
      Session clientSession, String sendSectorClearProbeKey) {
    return state(clientSession).sendSectorClearProbe(clientSession, sendSectorClearProbeKey);
  }

  public static void resetSectorClear() {
    state(null).resetSectorClear();
  }

  public static byte[] buildSectorClear(
      int sectorClearIndex, String sectorClearKey, boolean enabled) {
    return StageCombatState.buildSectorClear(sectorClearIndex, sectorClearKey, enabled);
  }

  public static byte[] buildEnableWarpGate(int enableWarpGateIndex) {
    return StageCombatState.buildEnableWarpGate(enableWarpGateIndex);
  }

  public static byte[] buildChangeSectorLoadEnd(
      int changeSectorLoadEndIndex, float amount, float inputAmount, float localAmount) {
    return StageCombatState.buildChangeSectorLoadEnd(
        changeSectorLoadEndIndex, amount, inputAmount, localAmount);
  }

  public static byte[] buildChangeSectorLoadEnd(
      int changeSectorLoadEndIndex,
      float amount,
      float inputAmount,
      float localAmount,
      float amount2,
      float amount3,
      float amount4) {
    return StageCombatState.buildChangeSectorLoadEnd(
        changeSectorLoadEndIndex, amount, inputAmount, localAmount, amount2, amount3, amount4);
  }

  public static List<int[]> planAdditionalNpcPop(
      byte[] payload, List<SdbSectorReader.WaveGroup> waveGroupList) {
    return state(null).planAdditionalNpcPop(payload, waveGroupList);
  }

  public static List<int[]> planAdditionalNpcPop(byte[] payload) {
    return state(null).planAdditionalNpcPop(payload);
  }

  public static int nextWaveSerial() {
    return state(null).nextWaveSerial();
  }

  public static void noteWaveSerial(int noteWaveSerialIndex) {
    state(null).noteWaveSerial(noteWaveSerialIndex);
  }

  public static int waveSpawnedCount() {
    return state(null).waveSpawnedCount();
  }

  public static void resetWaveSerials() {
    state(null).resetWaveSerials();
  }

  public static Map<Integer, byte[]> takeWaveBodies() {
    return state(null).takeWaveBodies();
  }

  public static byte[] takeF8ec() {
    return state(null).takeF8ec();
  }

  public static void setWavePlayer(int setWavePlayerIndex) {
    state(null).setWavePlayer(setWavePlayerIndex);
  }

  public static int wavePlayerSerial() {
    return state(null).wavePlayerSerial();
  }

  public static byte[] buildCreatePopInfoNpc(
      int createPopInfoNpcIndex,
      int inputCreatePopInfoNpcIndex,
      int localCreatePopInfoNpcIndex,
      long createPopInfoNpcId,
      long inputCreatePopInfoNpcId) {
    return StageCombatState.buildCreatePopInfoNpc(
        createPopInfoNpcIndex,
        inputCreatePopInfoNpcIndex,
        localCreatePopInfoNpcIndex,
        createPopInfoNpcId,
        inputCreatePopInfoNpcId);
  }
}
