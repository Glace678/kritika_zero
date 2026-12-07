package org.jfzr.protocol;

import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import org.jfzr.session.Session;

/**
 * Binary facade for offline probes. Production state is always supplied explicitly
 * from Session; a no-session caller can never observe a live room.
 */
public final class CombatHandler {
  public static final int HIT_MAGIC = StageCombatState.HIT_MAGIC;
  public static final int WARP_GATE_RESULT = StageCombatState.WARP_GATE_RESULT;
  private CombatHandler() {}

  private static final class Standalone {
    static final ThreadLocal<StageCombatState> STATE = ThreadLocal.withInitial(StageCombatState::new);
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

  public static void noteFrame(Session var0, int var1, int var2, byte[] var3) {
    state(var0).noteFrame(var0, var1, var2, var3);
  }

  public static int flushPendingAlive(Session var0) {
    return state(var0).flushPendingAlive(var0);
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

  public static double[] npcHp(String var0) {
    return StageCombatState.npcHp(var0);
  }

  public static int onHitReport(Session var0, byte[] var1, BiConsumer<Integer, byte[]> var2) {
    return state(var0).onHitReport(var0, var1, var2);
  }

  public static int onPlayerStatusDelta(Session var0, String var1, BiConsumer<Integer, byte[]> var2) {
    return state(var0).onPlayerStatusDelta(var0, var1, var2);
  }

  public static double monsterMaxHp(int var0) {
    return state(null).monsterMaxHp(var0);
  }

  public static byte[] buildChangeHpResult(int var0, double var1, boolean var3, boolean var4, int var5) {
    return StageCombatState.buildChangeHpResult(var0, var1, var3, var4, var5);
  }

  public static int readU32Static(byte[] var0, int var1) {
    return StageCombatState.readU32Static(var0, var1);
  }

  public static int readI32(byte[] var0, int var1) {
    return StageCombatState.readI32(var0, var1);
  }

  public static byte[] buildDestroyActorsFrame(int... var0) {
    return StageCombatState.buildDestroyActorsFrame(var0);
  }

  public static int[] aliveSerials() {
    return state(null).aliveSerials();
  }

  public static void markDestroyed(int[] var0) {
    state(null).markDestroyed(var0);
  }

  public static byte[] buildDestroyActorsReply(byte[] var0) {
    return StageCombatState.buildDestroyActorsReply(var0);
  }

  public static byte[] buildDestroyActorsReply(byte[] var0, int[] var1) {
    return StageCombatState.buildDestroyActorsReply(var0, var1);
  }

  public static void setBossSerial(int var0) {
    state(null).setBossSerial(var0);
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

  public static void setCurrentSector(Session var0, String var1) {
    state(var0).setCurrentSector(var0, var1);
  }

  public static void setCurrentSectorQuiet(Session var0, String var1) {
    state(var0).setCurrentSectorQuiet(var0, var1);
  }

  public static String currentSector() {
    return state(null).currentSector();
  }

  public static boolean isBossSector() {
    return state(null).isBossSector();
  }

  public static boolean isBossSector(Session var0) {
    return state(var0).isBossSector(var0);
  }

  public static boolean onMonsterDeath(Session var0, int var1) {
    return state(var0).onMonsterDeath(var0, var1);
  }

  public static int[] sectorTailWithoutSpawn(int var0, int var1, int var2, int var3) {
    return StageCombatState.sectorTailWithoutSpawn(var0, var1, var2, var3);
  }

  public static boolean onActorDestroyed(Session var0, int var1) {
    return state(var0).onActorDestroyed(var0, var1);
  }

  public static boolean sendSectorClearProbe(Session var0, String var1) {
    return state(var0).sendSectorClearProbe(var0, var1);
  }

  public static void resetSectorClear() {
    state(null).resetSectorClear();
  }

  public static byte[] buildSectorClear(int var0, String var1, boolean var2) {
    return StageCombatState.buildSectorClear(var0, var1, var2);
  }

  public static byte[] buildEnableWarpGate(int var0) {
    return StageCombatState.buildEnableWarpGate(var0);
  }

  public static byte[] buildChangeSectorLoadEnd(int var0, float var1, float var2, float var3) {
    return StageCombatState.buildChangeSectorLoadEnd(var0, var1, var2, var3);
  }

  public static byte[] buildChangeSectorLoadEnd(int var0, float var1, float var2, float var3, float var4, float var5, float var6) {
    return StageCombatState.buildChangeSectorLoadEnd(var0, var1, var2, var3, var4, var5, var6);
  }

  public static List<int[]> planAdditionalNpcPop(byte[] var0, List<SdbSectorReader.WaveGroup> var1) {
    return state(null).planAdditionalNpcPop(var0, var1);
  }

  public static List<int[]> planAdditionalNpcPop(byte[] var0) {
    return state(null).planAdditionalNpcPop(var0);
  }

  public static int nextWaveSerial() {
    return state(null).nextWaveSerial();
  }

  public static void noteWaveSerial(int var0) {
    state(null).noteWaveSerial(var0);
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

  public static void setWavePlayer(int var0) {
    state(null).setWavePlayer(var0);
  }

  public static int wavePlayerSerial() {
    return state(null).wavePlayerSerial();
  }

  public static byte[] buildCreatePopInfoNpc(int var0, int var1, int var2, long var3, long var5) {
    return StageCombatState.buildCreatePopInfoNpc(var0, var1, var2, var3, var5);
  }
}
