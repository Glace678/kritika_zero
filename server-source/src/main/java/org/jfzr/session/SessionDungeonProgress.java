// 【模块职责】维护副本、许可、波次确认、门与加载状态。
// 【上游入口与下游输出】Session 向本次角色的关卡处理器提供已有状态。
// 【线程模型与不变量】跟随单会话生命周期，换房时沿原规则重置。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证连续进房与重复确认，不改变关卡玩法。
// Dungeon run, stage license, wave acknowledgement, door and loading state.
// Updated on the owning game session event loop; field visibility semantics are unchanged.
package org.jfzr.session;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.protocol.LoadingGate;

public final class SessionDungeonProgress {
  private record RunStartNanos(String runId, long startedAtNanos) {}

  private static final Map<StageRoom, RunStartNanos> RUN_START_NANOS =
      Collections.synchronizedMap(new WeakHashMap<>());

  public static void recordRunStartNanos(StageRoom room, String runId, long startedAtNanos) {
    if (room == null) {
      return;
    }
    if (runId == null || runId.isBlank()) {
      RUN_START_NANOS.remove(room);
      return;
    }
    RUN_START_NANOS.put(room, new RunStartNanos(runId, startedAtNanos));
  }

  public static Long runStartNanos(StageRoom room, String runId) {
    if (room == null || runId == null || runId.isBlank()) {
      return null;
    }
    RunStartNanos entry = RUN_START_NANOS.get(room);
    if (entry == null || !runId.equals(entry.runId())) {
      return null;
    }
    return entry.startedAtNanos();
  }

  public static long elapsedMillis(StageRoom room, String runId, long fallbackStartedAtMillis) {
    Long startedAtNanos = runStartNanos(room, runId);
    if (startedAtNanos != null) {
      return Math.max(0L, System.nanoTime() - startedAtNanos) / 1_000_000L;
    }
    if (fallbackStartedAtMillis > 0L) {
      return Math.max(0L, System.currentTimeMillis() - fallbackStartedAtMillis);
    }
    return 0L;
  }

  public static float elapsedSeconds(StageRoom room, String runId, long fallbackStartedAtMillis) {
    Long startedAtNanos = runStartNanos(room, runId);
    if (startedAtNanos != null) {
      return Math.max(0L, System.nanoTime() - startedAtNanos) / 1_000_000_000.0F;
    }
    if (fallbackStartedAtMillis > 0L) {
      return Math.max(0L, System.currentTimeMillis() - fallbackStartedAtMillis) / 1000.0F;
    }
    return 0.0F;
  }

  private static void clearMismatchedRunStartNanos(StageRoom room, String nextRunId) {
    if (room == null) {
      return;
    }
    if (nextRunId == null || nextRunId.isBlank()) {
      RUN_START_NANOS.remove(room);
      return;
    }
    synchronized (RUN_START_NANOS) {
      RunStartNanos existing = RUN_START_NANOS.get(room);
      if (existing != null && !nextRunId.equals(existing.runId())) {
        RUN_START_NANOS.remove(room);
      }
    }
  }
  private final SessionEncounterActors actors;
  private volatile boolean tutorialASent;
  private volatile String currentStage;
  private volatile int dungeonDifficulty = 1;
  private volatile String dungeonRunId;
  private volatile long dungeonRunStartedAtMillis;
  private volatile long stageLicenseCharacterId = -1L;
  private volatile Map<String, Integer> stageLicenseWires = Map.of();
  private volatile boolean nextStageEntry;
  private volatile int loadRound;
  private volatile boolean postEnterSent;
  private volatile boolean round1TailSent;
  private volatile byte[] pendingLoadEndBody;
  private volatile String pendingSectorName;
  private volatile String entrySector;
  private volatile List<byte[]> pendingSpawnBodies;
  private volatile int[] pendingSectorTail;
  private final Set<String> clearedSectors = ConcurrentHashMap.newKeySet();
  private volatile String pendingReopenGate;
  private final LoadingGate gate = new LoadingGate();
  private volatile boolean changeSectorLoadEndSent;
  private final Map<Integer, Integer> waveAckCounts = new ConcurrentHashMap<>();
  private volatile String sectorResetStage;
  private volatile boolean availableAllScanned;
  private volatile boolean monsterDeathOpenedDoor;
  private volatile String combatSector;
  private volatile boolean combatBossSector;

  SessionDungeonProgress(SessionEncounterActors actors) {
    this.actors = actors;
  }

  boolean nextStageEntry() {
    return this.nextStageEntry;
  }

  void nextStageEntry(boolean inputNextStageEntry) {
    this.nextStageEntry = inputNextStageEntry;
  }

  String currentStage() {
    return this.currentStage;
  }

  int dungeonDifficulty() {
    return this.dungeonDifficulty;
  }

  void dungeonDifficulty(int inputDungeonDifficulty) {
    this.dungeonDifficulty = inputDungeonDifficulty;
  }

  String dungeonRunId() {
    return this.dungeonRunId;
  }

  void dungeonRunId(String inputDungeonRunId) {
    if (inputDungeonRunId == null
        || inputDungeonRunId.isBlank()
        || !Objects.equals(this.dungeonRunId, inputDungeonRunId)) {
      clearMismatchedRunStartNanos(actors.stageRoom(), inputDungeonRunId);
    }
    if (!Objects.equals(this.dungeonRunId, inputDungeonRunId)) {
      actors.stageRoom().metrics().reset();
      this.clearedSectors.clear();
      this.waveAckCounts.clear();
      this.pendingLoadEndBody = null;
      this.pendingReopenGate = null;
      this.pendingSectorName = null;
      this.pendingSectorTail = null;
      this.pendingSpawnBodies = null;
      this.monsterDeathOpenedDoor = false;
      this.changeSectorLoadEndSent = false;
      this.availableAllScanned = false;
      this.loadRound = 0;
      this.gate.discard("dungeon run change");
    }

    this.dungeonRunId = inputDungeonRunId;
  }

  long dungeonRunStartedAtMillis() {
    return this.dungeonRunStartedAtMillis;
  }

  void dungeonRunStartedAtMillis(long inputDungeonRunStartedAtMillis) {
    this.dungeonRunStartedAtMillis = inputDungeonRunStartedAtMillis;
  }

  long stageLicenseCharacterId() {
    return this.stageLicenseCharacterId;
  }

  Map<String, Integer> stageLicenseWires() {
    return this.stageLicenseWires;
  }

  void stageLicenseWires(long inputStageLicenseCharacterId, Map<String, Integer> lookup) {
    this.stageLicenseCharacterId = inputStageLicenseCharacterId;
    this.stageLicenseWires = Map.copyOf(lookup);
  }

  void beginVillageTravel(String stage, String sector) {
    actors.resetQuestActors();
    currentStage = stage;
    combatSector = sector;
    combatBossSector = false;
  }

  void currentStage(String inputCurrentStage) {
    if (!Objects.equals(this.currentStage, inputCurrentStage)) {
      actors.resetQuestActors();
    }

    this.currentStage = inputCurrentStage;
  }

  boolean tutorialASent() {
    return this.tutorialASent;
  }

  void tutorialASent(boolean inputTutorialASent) {
    this.tutorialASent = inputTutorialASent;
  }

  int loadRound() {
    return this.loadRound;
  }

  void loadRound(int inputLoadRound) {
    this.loadRound = inputLoadRound;
  }

  int nextLoadRound() {
    return ++this.loadRound;
  }

  boolean postEnterSent() {
    return this.postEnterSent;
  }

  void postEnterSent(boolean inputPostEnterSent) {
    this.postEnterSent = inputPostEnterSent;
  }

  boolean round1TailSent() {
    return this.round1TailSent;
  }

  void round1TailSent(boolean inputRound1TailSent) {
    this.round1TailSent = inputRound1TailSent;
  }

  byte[] pendingLoadEndBody() {
    return this.pendingLoadEndBody;
  }

  void pendingLoadEndBody(byte[] inputPendingLoadEndBody) {
    this.pendingLoadEndBody = inputPendingLoadEndBody;
  }

  int waveAckCount(int groupIndex) {
    Integer storedCount = this.waveAckCounts.get(groupIndex);
    return storedCount == null ? 0 : storedCount;
  }

  void waveAckCount(int groupIndex, int ackCount) {
    this.waveAckCounts.put(groupIndex, ackCount);
  }

  void clearWaveAckCounts() {
    this.waveAckCounts.clear();
  }

  String sectorResetStage() {
    return this.sectorResetStage;
  }

  void sectorResetStage(String inputSectorResetStage) {
    this.sectorResetStage = inputSectorResetStage;
  }

  boolean availableAllScanned() {
    return this.availableAllScanned;
  }

  void availableAllScanned(boolean inputAvailableAllScanned) {
    this.availableAllScanned = inputAvailableAllScanned;
  }

  boolean monsterDeathOpenedDoor() {
    return this.monsterDeathOpenedDoor;
  }

  void monsterDeathOpenedDoor(boolean inputMonsterDeathOpenedDoor) {
    this.monsterDeathOpenedDoor = inputMonsterDeathOpenedDoor;
  }

  boolean changeSectorLoadEndSent() {
    return this.changeSectorLoadEndSent;
  }

  void changeSectorLoadEndSent(boolean inputChangeSectorLoadEndSent) {
    this.changeSectorLoadEndSent = inputChangeSectorLoadEndSent;
  }

  int[] pendingSectorTail() {
    return this.pendingSectorTail;
  }

  void pendingSectorTail(int[] inputPendingSectorTail) {
    this.pendingSectorTail = inputPendingSectorTail;
  }

  Set<String> clearedSectors() {
    return this.clearedSectors;
  }

  String pendingReopenGate() {
    return this.pendingReopenGate;
  }

  void pendingReopenGate(String inputPendingReopenGate) {
    this.pendingReopenGate = inputPendingReopenGate;
  }

  LoadingGate gate() {
    return this.gate;
  }

  List<byte[]> pendingSpawnBodies() {
    return this.pendingSpawnBodies;
  }

  void pendingSpawnBodies(List<byte[]> inputPendingSpawnBodies) {
    this.pendingSpawnBodies = inputPendingSpawnBodies;
  }

  String pendingSectorName() {
    return this.pendingSectorName;
  }

  void pendingSectorName(String inputPendingSectorName) {
    this.pendingSectorName = inputPendingSectorName;
  }

  String entrySector() {
    return this.entrySector;
  }

  void entrySector(String inputEntrySector) {
    this.entrySector = inputEntrySector;
  }

  boolean combatBossSector() {
    return this.combatBossSector;
  }

  void combatBossSector(boolean inputCombatBossSector) {
    this.combatBossSector = inputCombatBossSector;
  }

  String combatSector() {
    return this.combatSector;
  }

  void combatSector(String inputCombatSector) {
    if (!Objects.equals(this.combatSector, inputCombatSector)) {
      actors.resetQuestActors();
      this.combatBossSector = false;
    }

    this.combatSector = inputCombatSector;
  }

  void resetForCharacterSwitch() {
    this.gate.discard("character switch");
    this.dungeonRunId(null);
    this.dungeonRunStartedAtMillis = 0L;
    this.currentStage = null;
    this.combatSector = null;
    this.entrySector = null;
    this.sectorResetStage = null;
    this.pendingSectorName = null;
    this.pendingSectorTail = null;
    this.pendingLoadEndBody = null;
    this.pendingReopenGate = null;
    this.pendingSpawnBodies = null;
    this.clearedSectors.clear();
    this.waveAckCounts.clear();
    this.stageLicenseCharacterId = -1L;
    this.stageLicenseWires = Map.of();
    this.loadRound = 0;
    this.dungeonDifficulty = 1;
    this.tutorialASent = false;
    this.nextStageEntry = false;
    this.postEnterSent = false;
    this.round1TailSent = false;
    this.availableAllScanned = false;
    this.monsterDeathOpenedDoor = false;
    this.changeSectorLoadEndSent = false;
    this.combatBossSector = false;
  }
}
