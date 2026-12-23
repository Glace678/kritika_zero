// Dungeon run, stage license, wave acknowledgement, door and loading state.
// Updated on the owning game session event loop; field visibility semantics are unchanged.
package org.jfzr.session;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.protocol.LoadingGate;

final class SessionDungeonProgress {
  private final SessionEncounterActors actors;
  private volatile boolean tutorialASent;
  private volatile String currentStage;
  private volatile int dungeonDifficulty = 1;
  private String dungeonRunId;
  private long dungeonRunStartedAtMillis;
  private long stageLicenseCharacterId = -1L;
  private Map<String, Integer> stageLicenseWires = Map.of();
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
  private boolean combatBossSector;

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
    if (!java.util.Objects.equals(this.dungeonRunId, inputDungeonRunId)) {
      actors.stageRoom().metrics().reset();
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
}
