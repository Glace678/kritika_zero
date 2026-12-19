/*
 * 【模块职责】保存连接、账号角色、场景切换与房间引用，以及任务、经验和掉落的独立状态。
 * 【上游入口与下游输出】网络处理器更新会话；战斗、任务和结算模块只消费各自的已核实事件。
 * 【线程模型与不变量】连接事件循环单写，切换房间须更换引用；脚本对象过期不进入击杀队列。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改清理路径时同时回归重开、换号和旧回调，不复用上一局凭据。
 */
package org.jfzr.session;

import io.netty.channel.Channel;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.IdentityCryptor;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.RoleBusinessFrames;

/**
 * State associated with one channel and its current character. Actor serials are room-scoped;
 * do not use them as persistent character IDs. Changing character detaches the old room. Positions
 * are copied at both boundaries so one actor cannot mutate an earlier observation in place.
 */
public final class Session {
  private final String id;
  private final Channel channel;
  private final Stage stage;
  private final Instant connectedAt = Instant.now();
  private final AtomicLong rxBytes = new AtomicLong();
  private final AtomicLong txBytes = new AtomicLong();
  private final AtomicLong rxFrames = new AtomicLong();
  private final AtomicLong txFrames = new AtomicLong();
  private volatile long accountId = -1L;
  private volatile int characterId = -1;
  private volatile String account = "";
  private volatile boolean handshakeDone;
  private volatile boolean cryptEnabled;
  private volatile boolean loginBatchSent;
  private volatile boolean shutdownRequested;
  private volatile boolean keepAliveStarted;
  private volatile boolean accountOptionSent;
  private volatile boolean switchChannelRequested;
  private volatile boolean vipFrameSent;
  private volatile int playerSerial;
  private volatile float[] scenePosition;
  private volatile float[] sceneDirection;
  private volatile StageLicenseDao.ReturnPoint pendingVillageReturn;
  private volatile StageLicenseDao.ReturnPoint latestVillageReport;
  private volatile StageLicenseDao.ReturnPoint previousVillageReport;
  private volatile StageLicenseDao.ReturnPoint gateReturnPoint;
  private volatile StageLicenseDao.ReturnPoint gateTriggerReport;
  private volatile boolean villageGateEntered;
  private volatile RoleBusinessFrames.Scene sceneIdentity;
  private volatile boolean identityFrameSent;
  private volatile boolean enter151Pending;
  private int pendingInventoryRestore;
  private volatile boolean villageEntry;
  private volatile boolean villageASent;
  private volatile boolean villageCSent;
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
  private volatile double combatPlayerMp = -1.0;
  // One authenticated selection per connection. Slots come from CharacterDao, not client payloads.
  private record ManaSeat(int character, double balance) {}

  private final ManaSeat[] roleMana = new ManaSeat[CharacterDao.MAX_ROLE_PER_ACCOUNT];
  private long manaOwnerId = -1L;
  private int selectedManaSlot = -1;

  public double combatPlayerMp() {
    return combatPlayerMp;
  }

  public void combatPlayerMp(double value) {
    combatPlayerMp = value;
  }

  private volatile double combatPlayerHp = -1.0;
  private final Map<Integer, String> questNpcs = new HashMap<>();
  private final Set<Integer> trialMentors = new HashSet<>();
  private final Map<String, Integer> trialSummons = new HashMap<>();
  private List<String> baseNpcIds = List.of();
  private final Set<Integer> questDeadSerials = new HashSet<>();
  private final List<String> questDeaths = new ArrayList<>();
  private final List<Integer> lootDeaths = new ArrayList<>();
  private final List<Integer> experienceDeaths = new ArrayList<>();
  private final Map<Integer, float[]> lootPositions = new HashMap<>();
  private final Set<Integer> lootActorsSent = new HashSet<>();
  private volatile int combatHits;
  private volatile boolean playerSelected;
  private EquipmentSnapshot equipmentSnapshot;
  private String equipmentPublishedRevision;
  private String actorStatusPublishedRevision;
  private Map<String, Double> actorStatusValues = Map.of();
  private boolean equipmentWatchStarted;
  private final Map<Long, String> equipmentListRevisions = new LinkedHashMap<>();
  private volatile byte[] pendingLoadEndBody;
  private volatile String pendingSectorName;
  private volatile String entrySector;
  private volatile List<byte[]> pendingSpawnBodies;
  private volatile int[] pendingSectorTail;
  private final Set<String> clearedSectors = ConcurrentHashMap.newKeySet();
  private volatile String pendingReopenGate;
  private final LoadingGate gate = new LoadingGate();
  private volatile ICryptor enc = IdentityCryptor.INSTANCE;
  private volatile ICryptor dec = IdentityCryptor.INSTANCE;
  private final StringBuilder txTrace = new StringBuilder();
  private volatile boolean membershipSent;
  private volatile boolean changeSectorLoadEndSent;
  private final Map<Integer, Integer> waveAckCounts = new ConcurrentHashMap<>();
  private volatile String sectorResetStage;
  private volatile boolean availableAllScanned;
  private volatile boolean monsterDeathOpenedDoor;
  private volatile String combatSector;
  private boolean combatBossSector;
  private volatile int handshakeEncKey;
  private volatile int handshakeDecKey;
  private volatile int handshakeGst;
  private volatile long handshakeServerTime;
  private volatile byte[] handshakeFrameHex;

  public StageLicenseDao.ReturnPoint pendingVillageReturn() {
    return this.pendingVillageReturn;
  }

  public void pendingVillageReturn(StageLicenseDao.ReturnPoint inputPendingVillageReturn) {
    this.pendingVillageReturn = inputPendingVillageReturn;
  }

  public boolean villageGateEntered() {
    return this.villageGateEntered;
  }

  public StageLicenseDao.ReturnPoint gateReturnPoint() {
    return this.gateReturnPoint;
  }

  public void recordVillagePosition(StageLicenseDao.ReturnPoint inputLatestVillageReport) {
    StageLicenseDao.ReturnPoint returnPoint = this.latestVillageReport;
    if (returnPoint != null
        && returnPoint.characterId() == inputLatestVillageReport.characterId()
        && returnPoint.village().equals(inputLatestVillageReport.village())
        && returnPoint.sector().equals(inputLatestVillageReport.sector())) {
      if (returnPoint.equals(inputLatestVillageReport)) {
        return;
      }

      this.previousVillageReport = returnPoint;
    } else {
      this.clearVillagePositionReports();
    }

    this.latestVillageReport = inputLatestVillageReport;
  }

  public void captureVillageGateReturn() {
    if (!this.villageGateEntered || this.gateTriggerReport != this.latestVillageReport) {
      this.gateReturnPoint = this.previousVillageReport;
      this.gateTriggerReport = this.latestVillageReport;
      this.villageGateEntered = true;
    }
  }

  public void clearVillagePositionReports() {
    this.latestVillageReport = null;
    this.previousVillageReport = null;
    this.gateReturnPoint = null;
    this.gateTriggerReport = null;
    this.villageGateEntered = false;
  }

  public RoleBusinessFrames.Scene sceneIdentity() {
    return this.sceneIdentity;
  }

  public void sceneIdentity(RoleBusinessFrames.Scene inputSceneIdentity) {
    this.sceneIdentity = inputSceneIdentity;
    this.clearVillagePositionReports();
    if (inputSceneIdentity != null) {
      this.scenePosition(
          new float[] {inputSceneIdentity.x(), inputSceneIdentity.y(), inputSceneIdentity.z()});
      this.sceneDirection(
          new float[] {inputSceneIdentity.dx(), inputSceneIdentity.dy(), inputSceneIdentity.dz()});
    }
  }

  public float[] scenePosition() {
    float[] positionCopy = this.scenePosition;
    return positionCopy == null ? null : (float[]) positionCopy.clone();
  }

  public void scenePosition(float[] coordinates) {
    this.scenePosition = sceneVector(coordinates);
  }

  public float[] sceneDirection() {
    float[] directionCopy = this.sceneDirection;
    return directionCopy == null ? null : (float[]) directionCopy.clone();
  }

  public void sceneDirection(float[] direction) {
    this.sceneDirection = sceneVector(direction);
  }

  private static float[] sceneVector(float[] components) {
    if (components == null) {
      return null;
    } else if (components.length != 3) {
      throw new IllegalArgumentException("Scene vector requires three coordinates");
    } else {
      for (float component : components) {
        if (!Float.isFinite(component)) {
          throw new IllegalArgumentException("Nonfinite scene coordinate");
        }
      }

      return (float[]) components.clone();
    }
  }

  public int pendingInventoryRestore() {
    return this.pendingInventoryRestore;
  }

  public void pendingInventoryRestore(int inputPendingInventoryRestore) {
    this.pendingInventoryRestore = inputPendingInventoryRestore;
  }

  public void trialMentor(int mentorSerial) {
    this.trialMentors.add(mentorSerial);
  }

  public boolean isTrialMentor(int mentorSerial) {
    return this.trialMentors.contains(mentorSerial);
  }

  public Integer trialSummon(String mentorId) {
    return this.trialSummons.get(mentorId);
  }

  public void trialSummon(String mentorId, int summonSerial) {
    this.trialSummons.put(mentorId, summonSerial);
  }

  public List<String> baseNpcIds() {
    return this.baseNpcIds;
  }

  public void baseNpcIds(List<String> npcIds) {
    this.baseNpcIds = List.copyOf(npcIds);
  }

  public String questNpcId(int npcSerial) {
    return this.questNpcs.get(npcSerial);
  }

  public List<Integer> takeExperienceDeaths() {
    List entries = List.copyOf(this.experienceDeaths);
    this.experienceDeaths.clear();
    return entries;
  }

  public void retryExperienceDeath(int defeatedSerial) {
    if (!this.experienceDeaths.contains(defeatedSerial)) {
      this.experienceDeaths.add(defeatedSerial);
    }
  }

  public boolean lootActorSent(int actorSerial) {
    return this.lootActorsSent.contains(actorSerial);
  }

  public void markLootActorSent(int actorSerial) {
    this.lootActorsSent.add(actorSerial);
  }

  public void lootPosition(int actorSerial, float[] coordinates) {
    this.lootPositions.put(actorSerial, (float[]) coordinates.clone());
  }

  public float[] lootPosition(int actorSerial) {
    float[] storedPosition = this.lootPositions.get(actorSerial);
    return storedPosition == null ? null : (float[]) storedPosition.clone();
  }

  public List<Integer> takeLootDeaths() {
    List entries = List.copyOf(this.lootDeaths);
    this.lootDeaths.clear();
    return entries;
  }

  public void questNpc(int npcSerial, String npcId) {
    if (npcSerial != 0 && npcId != null && !npcId.isBlank()) {
      this.questNpcs.put(npcSerial, npcId);
    }
  }

  /** 仅接收房间已核验且正在同步提交的到期清理，不产生击杀队列。 */
  public boolean expireScriptObject(org.jfzr.world.stage.StageObjectPermit permit) {
    var room = stageRoom;
    if (permit == null || channel == null || !channel.eventLoop().inEventLoop()
        || !permit.authorizes(this) || room != stageRoom || questDeadSerials.contains(permit.serial())
        || !room.combat().consumeScriptedRetirement(this, permit)) {
      return false;
    }
    return questNpcs.remove(permit.serial(), permit.npc());
  }

  public String visibleNpc(int hash) {
    String found = null;
    for (String id : questNpcs.values()) {
      if (id != null && org.jfzr.protocol.ItemHash.of(id) == hash) {
        if (found != null && !found.equals(id)) {
          return null;
        }
        found = id;
      }
    }

    return found;
  }

  public boolean hasQuestNpc(String npcId) {
    return this.questNpcs.containsValue(npcId);
  }

  public void noteQuestDeath(int defeatedSerial) {
    String npcId = this.questNpcs.get(defeatedSerial);
    if (npcId != null && this.questDeadSerials.add(defeatedSerial)) {
      if (!isTrialMentor(defeatedSerial)
          && org.jfzr.protocol.NpcClassifier.kindOf(npcId)
              == org.jfzr.protocol.NpcClassifier.Kind.HOSTILE) {
        stageRoom.metrics().kill(System.nanoTime());
      }

      this.questDeaths.add(npcId);
      this.lootDeaths.add(defeatedSerial);
      this.experienceDeaths.add(defeatedSerial);
    }
  }

  public List<String> takeQuestDeaths() {
    List entries = List.copyOf(this.questDeaths);
    this.questDeaths.clear();
    return entries;
  }

  public void resetQuestActors() {
    stageRoom.combat().clearMonsterHp();
    this.questNpcs.clear();
    this.trialMentors.clear();
    this.trialSummons.clear();
    this.baseNpcIds = List.of();
    this.questDeadSerials.clear();
    this.questDeaths.clear();
    this.lootDeaths.clear();
    this.experienceDeaths.clear();
    this.lootPositions.clear();
    this.lootActorsSent.clear();
  }

  private volatile StageRoom stageRoom;
  private volatile String lastServiceNpcKey;
  private volatile long diagnosticProbeMillis;

  public StageRoom stageRoom() {
    return stageRoom;
  }

  /** Drop our reference; never clear state that a different room/member owns. */
  public void leaveStageRoom() {
    var departing = stageRoom;
    departing.retireWavesOnOwner();
    this.stageRoom = new StageRoom(this);
    this.lastServiceNpcKey = null;
  }

  public String lastServiceNpcKey() {
    return lastServiceNpcKey;
  }

  public void lastServiceNpcKey(String value) {
    lastServiceNpcKey = value;
  }

  public long diagnosticProbeMillis() {
    return diagnosticProbeMillis;
  }

  public void diagnosticProbeMillis(long value) {
    diagnosticProbeMillis = value;
  }

  public Session(String inputId, Channel inputChannel, Stage inputStage) {
    this.id = inputId;
    this.channel = inputChannel;
    this.stage = inputStage;
    this.stageRoom = new StageRoom(this);
  }

  public String id() {
    return this.id;
  }

  public Channel channel() {
    return this.channel;
  }

  public Stage stage() {
    return this.stage;
  }

  public Instant connectedAt() {
    return this.connectedAt;
  }

  public String remote() {
    return this.channel.remoteAddress() == null ? "?" : this.channel.remoteAddress().toString();
  }

  public long accountId() {
    return this.accountId;
  }

  public void accountId(long inputAccountId) {
    if (this.accountId != inputAccountId) {
      discardAccountMana();
    }
    this.accountId = inputAccountId;
  }

  public String account() {
    return this.account;
  }

  public void account(String accountName) {
    String next = accountName == null ? "" : accountName;
    if (!this.account.equals(next)) {
      discardAccountMana();
    }
    this.account = next;
  }

  /** Called only after findByLoginAndName confirmed an owned character. */
  public void selectCharacter(CharacterDao.Character role) {
    if (account.isBlank() || role == null || role.accountId() <= 0
        || role.id() <= 0 || role.id() > Integer.MAX_VALUE
        || role.slot() < 0 || role.slot() >= roleMana.length) {
      throw new IllegalArgumentException("Invalid character seat");
    }
    if (manaOwnerId > 0 && role.accountId() != manaOwnerId) {
      throw new IllegalStateException("Character account changed without a new login");
    }
    int id = Math.toIntExact(role.id());
    if (selectedManaSlot >= 0 && characterId == id) {
      if (role.slot() != selectedManaSlot) {
        throw new IllegalStateException("Selected character changed slot");
      }
      return;
    }
    for (int index = 0; index < roleMana.length; index++) {
      ManaSeat old = roleMana[index];
      if (old != null && old.character() == id && index != role.slot()) {
        throw new IllegalStateException("Inconsistent character slot");
      }
    }
    characterId(id);
    manaOwnerId = role.accountId();
    selectedManaSlot = role.slot();
    ManaSeat seat = roleMana[selectedManaSlot];
    // A different character occupying a recycled slot must not inherit the previous balance.
    combatPlayerMp = seat != null && seat.character() == id ? seat.balance() : -1.0;
  }

  /** Read-only projection: a newly registered actor has no combat balance until the first cast. */
  public double sceneMp(String login, CharacterDao.Character role, int serial) {
    if (role == null || !account.equals(login) || selectedManaSlot < 0
        || role.slot() != selectedManaSlot || role.id() != characterId
        || role.accountId() != manaOwnerId || serial <= 0 || serial != playerSerial) {
      throw new IllegalArgumentException("Unbound scene actor");
    }
    return combatPlayerMp;
  }

  private void rememberSelectedMana() {
    if (selectedManaSlot >= 0 && characterId > 0) {
      roleMana[selectedManaSlot] = new ManaSeat(characterId, combatPlayerMp);
    }
    selectedManaSlot = -1;
    combatPlayerMp = -1.0;
  }

  private void discardAccountMana() {
    java.util.Arrays.fill(roleMana, null);
    manaOwnerId = -1L;
    selectedManaSlot = -1;
    combatPlayerMp = -1.0;
  }

  public int characterId() {
    return this.characterId;
  }

  public void characterId(int inputCharacterId) {
    if (this.characterId != inputCharacterId) {
      rememberSelectedMana();
      leaveStageRoom();
      this.dungeonRunId = null;
      this.dungeonRunStartedAtMillis = 0L;
      this.pendingInventoryRestore = 0;
      this.pendingVillageReturn = null;
      this.clearVillagePositionReports();
    }

    this.characterId = inputCharacterId;
  }

  public boolean handshakeDone() {
    return this.handshakeDone;
  }

  public void handshakeDone(boolean inputHandshakeDone) {
    this.handshakeDone = inputHandshakeDone;
  }

  public boolean cryptEnabled() {
    return this.cryptEnabled;
  }

  public boolean switchChannelRequested() {
    return this.switchChannelRequested;
  }

  public void switchChannelRequested(boolean inputSwitchChannelRequested) {
    this.switchChannelRequested = inputSwitchChannelRequested;
  }

  public boolean accountOptionSent() {
    return this.accountOptionSent;
  }

  public void accountOptionSent(boolean inputAccountOptionSent) {
    this.accountOptionSent = inputAccountOptionSent;
  }

  public boolean keepAliveStarted() {
    return this.keepAliveStarted;
  }

  public void keepAliveStarted(boolean inputKeepAliveStarted) {
    this.keepAliveStarted = inputKeepAliveStarted;
  }

  public boolean shutdownRequested() {
    return this.shutdownRequested;
  }

  public void shutdownRequested(boolean inputShutdownRequested) {
    this.shutdownRequested = inputShutdownRequested;
  }

  public boolean loginBatchSent() {
    return this.loginBatchSent;
  }

  public void loginBatchSent(boolean inputLoginBatchSent) {
    this.loginBatchSent = inputLoginBatchSent;
  }

  public boolean membershipSent() {
    return this.membershipSent;
  }

  public void membershipSent(boolean inputMembershipSent) {
    this.membershipSent = inputMembershipSent;
  }

  public int playerSerial() {
    return this.playerSerial;
  }

  public void playerSerial(int inputPlayerSerial) {
    this.playerSerial = inputPlayerSerial;
  }

  public boolean enter151Pending() {
    return this.enter151Pending;
  }

  public void enter151Pending(boolean inputEnter151Pending) {
    this.enter151Pending = inputEnter151Pending;
  }

  public boolean villageEntry() {
    return this.villageEntry;
  }

  public void villageEntry(boolean inputVillageEntry) {
    this.villageEntry = inputVillageEntry;
  }

  public boolean villageASent() {
    return this.villageASent;
  }

  public void villageASent(boolean inputVillageASent) {
    this.villageASent = inputVillageASent;
  }

  public boolean villageCSent() {
    return this.villageCSent;
  }

  public void villageCSent(boolean inputVillageCSent) {
    this.villageCSent = inputVillageCSent;
  }

  public boolean nextStageEntry() {
    return this.nextStageEntry;
  }

  public void nextStageEntry(boolean inputNextStageEntry) {
    this.nextStageEntry = inputNextStageEntry;
  }

  public String currentStage() {
    return this.currentStage;
  }

  public int dungeonDifficulty() {
    return this.dungeonDifficulty;
  }

  public void dungeonDifficulty(int inputDungeonDifficulty) {
    this.dungeonDifficulty = inputDungeonDifficulty;
  }

  public String dungeonRunId() {
    return this.dungeonRunId;
  }

  public void dungeonRunId(String inputDungeonRunId) {
    if (!java.util.Objects.equals(this.dungeonRunId, inputDungeonRunId)) {
      stageRoom.metrics().reset();
    }

    this.dungeonRunId = inputDungeonRunId;
  }

  public long dungeonRunStartedAtMillis() {
    return this.dungeonRunStartedAtMillis;
  }

  public void dungeonRunStartedAtMillis(long inputDungeonRunStartedAtMillis) {
    this.dungeonRunStartedAtMillis = inputDungeonRunStartedAtMillis;
  }

  public long stageLicenseCharacterId() {
    return this.stageLicenseCharacterId;
  }

  public Map<String, Integer> stageLicenseWires() {
    return this.stageLicenseWires;
  }

  public void stageLicenseWires(long inputStageLicenseCharacterId, Map<String, Integer> lookup) {
    this.stageLicenseCharacterId = inputStageLicenseCharacterId;
    this.stageLicenseWires = Map.copyOf(lookup);
  }

  public void currentStage(String inputCurrentStage) {
    if (!Objects.equals(this.currentStage, inputCurrentStage)) {
      this.resetQuestActors();
    }

    this.currentStage = inputCurrentStage;
  }

  public boolean tutorialASent() {
    return this.tutorialASent;
  }

  public void tutorialASent(boolean inputTutorialASent) {
    this.tutorialASent = inputTutorialASent;
  }

  public int loadRound() {
    return this.loadRound;
  }

  public void loadRound(int inputLoadRound) {
    this.loadRound = inputLoadRound;
  }

  public int nextLoadRound() {
    return ++this.loadRound;
  }

  public boolean postEnterSent() {
    return this.postEnterSent;
  }

  public void postEnterSent(boolean inputPostEnterSent) {
    this.postEnterSent = inputPostEnterSent;
  }

  public boolean round1TailSent() {
    return this.round1TailSent;
  }

  public void round1TailSent(boolean inputRound1TailSent) {
    this.round1TailSent = inputRound1TailSent;
  }

  public double combatPlayerHp() {
    return this.combatPlayerHp;
  }

  public void combatPlayerHp(double inputCombatPlayerHp) {
    this.combatPlayerHp = inputCombatPlayerHp;
  }

  public double combatMonsterHp(int npcSerial) {
    return stageRoom.combat().monsterHp(npcSerial);
  }

  public void combatMonsterHp(int npcSerial, double remainingHp) {
    stageRoom.combat().monsterHp(npcSerial, remainingHp);
  }

  public int combatHits() {
    return this.combatHits;
  }

  public void combatHits(int inputCombatHits) {
    this.combatHits = inputCombatHits;
  }

  public byte[] pendingLoadEndBody() {
    return this.pendingLoadEndBody;
  }

  public void pendingLoadEndBody(byte[] inputPendingLoadEndBody) {
    this.pendingLoadEndBody = inputPendingLoadEndBody;
  }

  public int waveAckCount(int groupIndex) {
    Integer storedCount = this.waveAckCounts.get(groupIndex);
    return storedCount == null ? 0 : storedCount;
  }

  public void waveAckCount(int groupIndex, int ackCount) {
    this.waveAckCounts.put(groupIndex, ackCount);
  }

  public void clearWaveAckCounts() {
    this.waveAckCounts.clear();
  }

  public String sectorResetStage() {
    return this.sectorResetStage;
  }

  public void sectorResetStage(String inputSectorResetStage) {
    this.sectorResetStage = inputSectorResetStage;
  }

  public boolean availableAllScanned() {
    return this.availableAllScanned;
  }

  public void availableAllScanned(boolean inputAvailableAllScanned) {
    this.availableAllScanned = inputAvailableAllScanned;
  }

  public boolean monsterDeathOpenedDoor() {
    return this.monsterDeathOpenedDoor;
  }

  public void monsterDeathOpenedDoor(boolean inputMonsterDeathOpenedDoor) {
    this.monsterDeathOpenedDoor = inputMonsterDeathOpenedDoor;
  }

  public boolean changeSectorLoadEndSent() {
    return this.changeSectorLoadEndSent;
  }

  public void changeSectorLoadEndSent(boolean inputChangeSectorLoadEndSent) {
    this.changeSectorLoadEndSent = inputChangeSectorLoadEndSent;
  }

  public int[] pendingSectorTail() {
    return this.pendingSectorTail;
  }

  public void pendingSectorTail(int[] inputPendingSectorTail) {
    this.pendingSectorTail = inputPendingSectorTail;
  }

  public Set<String> clearedSectors() {
    return this.clearedSectors;
  }

  public String pendingReopenGate() {
    return this.pendingReopenGate;
  }

  public void pendingReopenGate(String inputPendingReopenGate) {
    this.pendingReopenGate = inputPendingReopenGate;
  }

  public LoadingGate gate() {
    return this.gate;
  }

  public List<byte[]> pendingSpawnBodies() {
    return this.pendingSpawnBodies;
  }

  public void pendingSpawnBodies(List<byte[]> inputPendingSpawnBodies) {
    this.pendingSpawnBodies = inputPendingSpawnBodies;
  }

  public String pendingSectorName() {
    return this.pendingSectorName;
  }

  public void pendingSectorName(String inputPendingSectorName) {
    this.pendingSectorName = inputPendingSectorName;
  }

  public boolean playerSelected() {
    return this.playerSelected;
  }

  public EquipmentSnapshot equipmentSnapshot() {
    return this.equipmentSnapshot;
  }

  public void equipmentSnapshot(EquipmentSnapshot inputEquipmentSnapshot) {
    this.equipmentSnapshot = inputEquipmentSnapshot;
  }

  public String equipmentPublishedRevision() {
    return this.equipmentPublishedRevision;
  }

  public void equipmentPublishedRevision(String inputEquipmentPublishedRevision) {
    this.equipmentPublishedRevision = inputEquipmentPublishedRevision;
  }

  public String actorStatusPublishedRevision() {
    return this.actorStatusPublishedRevision;
  }

  public void actorStatusPublishedRevision(String inputActorStatusPublishedRevision) {
    this.actorStatusPublishedRevision = inputActorStatusPublishedRevision;
  }

  public Map<String, Double> actorStatusValues() {
    return this.actorStatusValues;
  }

  public void actorStatusValues(Map<String, Double> statusValues) {
    this.actorStatusValues = Map.copyOf(statusValues);
  }

  public boolean equipmentWatchStarted() {
    return this.equipmentWatchStarted;
  }

  public Map<Long, String> equipmentListRevisions() {
    return this.equipmentListRevisions;
  }

  public void equipmentWatchStarted(boolean inputEquipmentWatchStarted) {
    this.equipmentWatchStarted = inputEquipmentWatchStarted;
  }

  public void playerSelected(boolean inputPlayerSelected) {
    this.playerSelected = inputPlayerSelected;
  }

  public String entrySector() {
    return this.entrySector;
  }

  public void entrySector(String inputEntrySector) {
    this.entrySector = inputEntrySector;
  }

  public boolean combatBossSector() {
    return this.combatBossSector;
  }

  public void combatBossSector(boolean inputCombatBossSector) {
    this.combatBossSector = inputCombatBossSector;
  }

  public String combatSector() {
    return this.combatSector;
  }

  public void combatSector(String inputCombatSector) {
    if (!Objects.equals(this.combatSector, inputCombatSector)) {
      this.resetQuestActors();
      this.combatBossSector = false;
    }

    this.combatSector = inputCombatSector;
  }

  public boolean identityFrameSent() {
    return this.identityFrameSent;
  }

  public void identityFrameSent(boolean inputIdentityFrameSent) {
    this.identityFrameSent = inputIdentityFrameSent;
  }

  public boolean vipFrameSent() {
    return this.vipFrameSent;
  }

  public void vipFrameSent(boolean inputVipFrameSent) {
    this.vipFrameSent = inputVipFrameSent;
  }

  public void enableCrypt(int inputHandshakeEncKey, int inputHandshakeDecKey) {
    this.handshakeEncKey = inputHandshakeEncKey;
    this.handshakeDecKey = inputHandshakeDecKey;
    this.dec = CryptorFactory.clientUplink(inputHandshakeEncKey);
    this.enc = CryptorFactory.serverDownlink(inputHandshakeDecKey);
    this.cryptEnabled = true;
  }

  public void handshakeMeta(
      int inputHandshakeGst, long inputHandshakeServerTime, byte[] inputHandshakeFrameHex) {
    this.handshakeGst = inputHandshakeGst;
    this.handshakeServerTime = inputHandshakeServerTime;
    this.handshakeFrameHex = inputHandshakeFrameHex;
  }

  public int handshakeEncKey() {
    return this.handshakeEncKey;
  }

  public int handshakeDecKey() {
    return this.handshakeDecKey;
  }

  public int handshakeGst() {
    return this.handshakeGst;
  }

  public long handshakeServerTime() {
    return this.handshakeServerTime;
  }

  public byte[] handshakeFrameHex() {
    return this.handshakeFrameHex;
  }

  public ICryptor enc() {
    return this.enc;
  }

  public ICryptor dec() {
    return this.dec;
  }

  public void countRx(int byteCount) {
    this.rxBytes.addAndGet((long) byteCount);
  }

  public void countTx(int byteCount) {
    this.txBytes.addAndGet((long) byteCount);
  }

  public void countRxFrame() {
    this.rxFrames.incrementAndGet();
  }

  public void countTxFrame() {
    this.txFrames.incrementAndGet();
  }

  public long receivedBytes() {
    return this.rxBytes.get();
  }

  public long sentBytes() {
    return this.txBytes.get();
  }

  public long receivedFrames() {
    return this.rxFrames.get();
  }

  public String stats() {
    return String.format(
        "rx=%dB/%d\u5e27 tx=%dB/%d\u5e27",
        this.rxBytes.get(), this.rxFrames.get(), this.txBytes.get(), this.txFrames.get());
  }

  @Override
  public String toString() {
    return this.stage.label() + "#" + this.id + "@" + this.remote();
  }
}
