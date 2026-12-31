// 【模块职责】维护副本、许可、波次确认、门与加载状态。
// 【上游入口与下游输出】Session 向本次角色的关卡处理器提供已有状态。
// 【线程模型与不变量】跟随单会话生命周期，换房时沿原规则重置。
// 【安全修改指南（供人类与轻量 AI 阅读）】验证连续进房与重复确认，不改变关卡玩法。
// Dungeon run, stage license, wave acknowledgement, door and loading state.
// Updated on the owning game session event loop; field visibility semantics are unchanged.
package org.jfzr.session;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.game.DungeonEntry;
import org.jfzr.protocol.LoadingGate;

public final class SessionDungeonProgress {
  private static final Map<LoadingGate, WeakReference<SessionDungeonProgress>> BY_GATE =
      Collections.synchronizedMap(new WeakHashMap<>());

  private record RunStartNanos(String runId, long startedAtNanos) {}

  public record LoadedMark(
      int characterId, String runId, String stage, String sector, long sectorEntryGeneration) {}

  private record EntryReceipt(
      int characterId, String stageId, DungeonEntry.Consumption consumption) {}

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
  private final AtomicBoolean entryInProgress = new AtomicBoolean(false);
  private volatile RunStartNanos runStartNanos;
  private volatile LoadedMark loadedMark;
  private volatile EntryReceipt entryReceipt;

  SessionDungeonProgress(SessionEncounterActors actors) {
    this.actors = actors;
    BY_GATE.put(this.gate, new WeakReference<>(this));
  }

  public static SessionDungeonProgress of(Session session) {
    if (session == null || session.gate() == null) {
      return null;
    }
    WeakReference<SessionDungeonProgress> ref = BY_GATE.get(session.gate());
    return ref == null ? null : ref.get();
  }

  public boolean tryAcquireEntryInProgress() {
    return this.entryInProgress.compareAndSet(false, true);
  }

  public void clearEntryInProgress() {
    this.entryInProgress.set(false);
  }

  public boolean isEntryInProgress() {
    return this.entryInProgress.get();
  }

  public Long runStartNanos(String runId) {
    if (runId == null || runId.isBlank()) {
      return null;
    }
    RunStartNanos entry = this.runStartNanos;
    if (entry == null || !runId.equals(entry.runId())) {
      return null;
    }
    return entry.startedAtNanos();
  }

  public void recordRunStartNanos(String runId, long startedAtNanos) {
    if (runId == null || runId.isBlank()) {
      this.runStartNanos = null;
      return;
    }
    this.runStartNanos = new RunStartNanos(runId, startedAtNanos);
  }

  public synchronized boolean recordLoadedMarkIfNew(
      int characterId, String runId, String stage, String sector, long sectorEntryGeneration) {
    LoadedMark current =
        new LoadedMark(characterId, runId, stage, sector, sectorEntryGeneration);
    if (current.equals(this.loadedMark)) {
      return false;
    }
    this.loadedMark = current;
    return true;
  }

  public synchronized void clearLoadedMark() {
    this.loadedMark = null;
  }

  public LoadedMark loadedMark() {
    return this.loadedMark;
  }

  public void recordEntryReceipt(
      int characterId, String stageId, DungeonEntry.Consumption consumption) {
    if (stageId == null || consumption == null) {
      this.entryReceipt = null;
      return;
    }
    this.entryReceipt = new EntryReceipt(characterId, stageId, consumption);
  }

  public DungeonEntry.Consumption latestEntryConsumption(int characterId, String stageId) {
    if (characterId <= 0 || stageId == null) {
      return null;
    }
    EntryReceipt receipt = this.entryReceipt;
    if (receipt == null
        || receipt.characterId() != characterId
        || !stageId.equals(receipt.stageId())) {
      return null;
    }
    return receipt.consumption();
  }

  public boolean hasEntryReceipt() {
    return this.entryReceipt != null;
  }

  public void clearEntryReceipt() {
    this.entryReceipt = null;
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
    this.entryInProgress.set(false);
    this.runStartNanos = null;
    this.clearLoadedMark();
    this.entryReceipt = null;
  }
}
