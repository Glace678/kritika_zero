/* 【模块职责】保存连接、账号角色、场景切换与房间引用，以及任务、经验和掉落的独立状态。
 * 【上游入口与下游输出】网络处理器更新会话；战斗、任务和结算模块只消费各自的已核实事件。
 * 【线程模型与不变量】连接事件循环单写，切换房间须更换引用；脚本对象过期不进入击杀队列。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改清理路径时同时回归重开、换号和旧回调，不复用上一局凭据。
 */

package org.jfzr.session;

/**
 * State associated with one channel and its current character. Actor serials are room-scoped;
 * do not use them as persistent character IDs. Changing character detaches the old room. Positions
 * are copied at both boundaries so one actor cannot mutate an earlier observation in place.
 */
import io.netty.channel.Channel;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.IdentityCryptor;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.RoleBusinessFrames;

public final class Session {
  private final SessionVillagePose village = new SessionVillagePose();
  private final SessionEquipmentView equipment = new SessionEquipmentView();
  private final SessionConnectionActivity activity = new SessionConnectionActivity();
  private final SessionEncounterActors actors;
  private final SessionDungeonProgress dungeon;
  private final String id;
  private final Channel channel;
  private final Stage stage;
  private final Instant connectedAt = Instant.now();
  private volatile long accountId = -1L;
  private volatile int characterId = -1;
  private volatile String account = "";
  private volatile boolean handshakeDone;
  private volatile boolean cryptEnabled;
  private volatile boolean loginBatchSent;
  private volatile boolean secondPasswordAuthenticated;
  private volatile boolean revoked;
  private final Object ownershipLock = new Object();
  private SessionManager ownedManager;
  private String ownedAccountKey;
  private final AtomicBoolean sharedStateCleaned = new AtomicBoolean(false);
  private final Object detachLock = new Object();
  private final AtomicBoolean characterDetachClaimed = new AtomicBoolean(true);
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

  private volatile ICryptor enc = IdentityCryptor.INSTANCE;
  private volatile ICryptor dec = IdentityCryptor.INSTANCE;
  private volatile int handshakeEncKey;
  private volatile int handshakeDecKey;
  private volatile int handshakeGst;
  private volatile long handshakeServerTime;
  private volatile byte[] handshakeFrameHex;

  public Session(String inputId, Channel inputChannel, Stage inputStage) {
    this.id = inputId;
    this.channel = inputChannel;
    this.stage = inputStage;
    this.actors = new SessionEncounterActors(this);
    this.dungeon = new SessionDungeonProgress(actors);
  }

  // Village pose, return reports and scene publication flags.
  public StageLicenseDao.ReturnPoint pendingVillageReturn() { return village.pendingVillageReturn(); }
  public void pendingVillageReturn(StageLicenseDao.ReturnPoint inputPendingVillageReturn) {
    village.pendingVillageReturn(inputPendingVillageReturn);
  }
  public boolean villageGateEntered() { return village.villageGateEntered(); }
  public StageLicenseDao.ReturnPoint gateReturnPoint() { return village.gateReturnPoint(); }
  public void recordVillagePosition(StageLicenseDao.ReturnPoint inputLatestVillageReport) {
    village.recordVillagePosition(inputLatestVillageReport);
  }
  public void captureVillageGateReturn() { village.captureVillageGateReturn(); }
  public void clearVillagePositionReports() { village.clearVillagePositionReports(); }
  public RoleBusinessFrames.Scene sceneIdentity() { return village.sceneIdentity(); }
  public void sceneIdentity(RoleBusinessFrames.Scene inputSceneIdentity) {
    village.sceneIdentity(inputSceneIdentity);
  }
  public float[] scenePosition() { return village.scenePosition(); }
  public void scenePosition(float[] coordinates) { village.scenePosition(coordinates); }
  public float[] sceneDirection() { return village.sceneDirection(); }
  public void sceneDirection(float[] direction) { village.sceneDirection(direction); }
  public int playerSerial() { return village.playerSerial(); }
  public void playerSerial(int inputPlayerSerial) { village.playerSerial(inputPlayerSerial); }
  public boolean enter151Pending() { return village.enter151Pending(); }
  public void enter151Pending(boolean inputEnter151Pending) { village.enter151Pending(inputEnter151Pending); }
  public boolean villageEntry() { return village.villageEntry(); }
  public void villageEntry(boolean inputVillageEntry) { village.villageEntry(inputVillageEntry); }
  public boolean villageASent() { return village.villageASent(); }
  public void villageASent(boolean inputVillageASent) { village.villageASent(inputVillageASent); }
  public boolean villageCSent() { return village.villageCSent(); }
  public void villageCSent(boolean inputVillageCSent) { village.villageCSent(inputVillageCSent); }
  public boolean identityFrameSent() { return village.identityFrameSent(); }
  public void identityFrameSent(boolean inputIdentityFrameSent) {
    village.identityFrameSent(inputIdentityFrameSent);
  }

  // Room-scoped actors, combat health, drop positions and award queues.
  public void trialMentor(int mentorSerial) { actors.trialMentor(mentorSerial); }
  public boolean isTrialMentor(int mentorSerial) { return actors.isTrialMentor(mentorSerial); }
  public Integer trialSummon(String mentorId) { return actors.trialSummon(mentorId); }
  public void trialSummon(String mentorId, int summonSerial) { actors.trialSummon(mentorId, summonSerial); }
  public List<String> baseNpcIds() { return actors.baseNpcIds(); }
  public void baseNpcIds(List<String> npcIds) { actors.baseNpcIds(npcIds); }
  public String questNpcId(int npcSerial) { return actors.questNpcId(npcSerial); }
  public List<Integer> takeExperienceDeaths() { return actors.takeExperienceDeaths(); }
  public void retryExperienceDeath(int defeatedSerial) { actors.retryExperienceDeath(defeatedSerial); }
  public boolean lootActorSent(int actorSerial) { return actors.lootActorSent(actorSerial); }
  public void markLootActorSent(int actorSerial) { actors.markLootActorSent(actorSerial); }
  public void lootPosition(int actorSerial, float[] coordinates) { actors.lootPosition(actorSerial, coordinates); }
  public float[] lootPosition(int actorSerial) { return actors.lootPosition(actorSerial); }
  public List<Integer> takeLootDeaths() { return actors.takeLootDeaths(); }
  public void questNpc(int npcSerial, String npcId) { actors.questNpc(npcSerial, npcId); }
  public boolean expireScriptObject(org.jfzr.world.stage.StageObjectPermit permit) {
    return actors.expireScriptObject(permit);
  }
  public String visibleNpc(int hash) { return actors.visibleNpc(hash); }
  public boolean hasQuestNpc(String npcId) { return actors.hasQuestNpc(npcId); }
  public void noteQuestDeath(int defeatedSerial) { actors.noteQuestDeath(defeatedSerial); }
  public List<String> takeQuestDeaths() { return actors.takeQuestDeaths(); }
  public void resetQuestActors() { actors.resetQuestActors(); }
  public StageRoom stageRoom() { return actors.stageRoom(); }
  public void leaveStageRoom() { actors.leaveStageRoom(); }
  public String lastServiceNpcKey() { return actors.lastServiceNpcKey(); }
  public void lastServiceNpcKey(String value) { actors.lastServiceNpcKey(value); }
  public long diagnosticProbeMillis() { return actors.diagnosticProbeMillis(); }
  public void diagnosticProbeMillis(long value) { actors.diagnosticProbeMillis(value); }
  public double combatPlayerHp() { return actors.combatPlayerHp(); }
  public void combatPlayerHp(double inputCombatPlayerHp) { actors.combatPlayerHp(inputCombatPlayerHp); }
  public double combatMonsterHp(int npcSerial) { return actors.combatMonsterHp(npcSerial); }
  public void combatMonsterHp(int npcSerial, double remainingHp) { actors.combatMonsterHp(npcSerial, remainingHp); }
  public int combatHits() { return actors.combatHits(); }
  public void combatHits(int inputCombatHits) { actors.combatHits(inputCombatHits); }

  // Dungeon run, stage license, wave acknowledgement, door and loading state.
  public boolean nextStageEntry() { return dungeon.nextStageEntry(); }
  public void nextStageEntry(boolean inputNextStageEntry) { dungeon.nextStageEntry(inputNextStageEntry); }
  public void beginVillageTravel(String stage, String sector) {
    dungeon.beginVillageTravel(stage, sector);
  }
  public String currentStage() { return dungeon.currentStage(); }
  public int dungeonDifficulty() { return dungeon.dungeonDifficulty(); }
  public void dungeonDifficulty(int inputDungeonDifficulty) { dungeon.dungeonDifficulty(inputDungeonDifficulty); }
  public String dungeonRunId() { return dungeon.dungeonRunId(); }
  public void dungeonRunId(String inputDungeonRunId) { dungeon.dungeonRunId(inputDungeonRunId); }
  public long dungeonRunStartedAtMillis() { return dungeon.dungeonRunStartedAtMillis(); }
  public void dungeonRunStartedAtMillis(long inputDungeonRunStartedAtMillis) {
    dungeon.dungeonRunStartedAtMillis(inputDungeonRunStartedAtMillis);
  }
  public long stageLicenseCharacterId() { return dungeon.stageLicenseCharacterId(); }
  public Map<String, Integer> stageLicenseWires() { return dungeon.stageLicenseWires(); }
  public void stageLicenseWires(long inputStageLicenseCharacterId, Map<String, Integer> lookup) {
    dungeon.stageLicenseWires(inputStageLicenseCharacterId, lookup);
  }
  public void currentStage(String inputCurrentStage) { dungeon.currentStage(inputCurrentStage); }
  public boolean tutorialASent() { return dungeon.tutorialASent(); }
  public void tutorialASent(boolean inputTutorialASent) { dungeon.tutorialASent(inputTutorialASent); }
  public int loadRound() { return dungeon.loadRound(); }
  public void loadRound(int inputLoadRound) { dungeon.loadRound(inputLoadRound); }
  public int nextLoadRound() { return dungeon.nextLoadRound(); }
  public boolean postEnterSent() { return dungeon.postEnterSent(); }
  public void postEnterSent(boolean inputPostEnterSent) { dungeon.postEnterSent(inputPostEnterSent); }
  public boolean round1TailSent() { return dungeon.round1TailSent(); }
  public void round1TailSent(boolean inputRound1TailSent) { dungeon.round1TailSent(inputRound1TailSent); }
  public byte[] pendingLoadEndBody() { return dungeon.pendingLoadEndBody(); }
  public void pendingLoadEndBody(byte[] inputPendingLoadEndBody) {
    dungeon.pendingLoadEndBody(inputPendingLoadEndBody);
  }
  public int waveAckCount(int groupIndex) { return dungeon.waveAckCount(groupIndex); }
  public void waveAckCount(int groupIndex, int ackCount) { dungeon.waveAckCount(groupIndex, ackCount); }
  public void clearWaveAckCounts() { dungeon.clearWaveAckCounts(); }
  public String sectorResetStage() { return dungeon.sectorResetStage(); }
  public void sectorResetStage(String inputSectorResetStage) { dungeon.sectorResetStage(inputSectorResetStage); }
  public boolean availableAllScanned() { return dungeon.availableAllScanned(); }
  public void availableAllScanned(boolean inputAvailableAllScanned) {
    dungeon.availableAllScanned(inputAvailableAllScanned);
  }
  public boolean monsterDeathOpenedDoor() { return dungeon.monsterDeathOpenedDoor(); }
  public void monsterDeathOpenedDoor(boolean inputMonsterDeathOpenedDoor) {
    dungeon.monsterDeathOpenedDoor(inputMonsterDeathOpenedDoor);
  }
  public boolean changeSectorLoadEndSent() { return dungeon.changeSectorLoadEndSent(); }
  public void changeSectorLoadEndSent(boolean inputChangeSectorLoadEndSent) {
    dungeon.changeSectorLoadEndSent(inputChangeSectorLoadEndSent);
  }
  public int[] pendingSectorTail() { return dungeon.pendingSectorTail(); }
  public void pendingSectorTail(int[] inputPendingSectorTail) { dungeon.pendingSectorTail(inputPendingSectorTail); }
  public Set<String> clearedSectors() { return dungeon.clearedSectors(); }
  public String pendingReopenGate() { return dungeon.pendingReopenGate(); }
  public void pendingReopenGate(String inputPendingReopenGate) {
    dungeon.pendingReopenGate(inputPendingReopenGate);
  }
  public LoadingGate gate() { return dungeon.gate(); }
  public List<byte[]> pendingSpawnBodies() { return dungeon.pendingSpawnBodies(); }
  public void pendingSpawnBodies(List<byte[]> inputPendingSpawnBodies) {
    dungeon.pendingSpawnBodies(inputPendingSpawnBodies);
  }
  public String pendingSectorName() { return dungeon.pendingSectorName(); }
  public void pendingSectorName(String inputPendingSectorName) {
    dungeon.pendingSectorName(inputPendingSectorName);
  }
  public String entrySector() { return dungeon.entrySector(); }
  public void entrySector(String inputEntrySector) { dungeon.entrySector(inputEntrySector); }
  public boolean combatBossSector() { return dungeon.combatBossSector(); }
  public void combatBossSector(boolean inputCombatBossSector) { dungeon.combatBossSector(inputCombatBossSector); }
  public String combatSector() { return dungeon.combatSector(); }
  public void combatSector(String inputCombatSector) { dungeon.combatSector(inputCombatSector); }

  // Connection activity counters and ordinary one-shot service notifications.
  public boolean switchChannelRequested() { return activity.switchChannelRequested(); }
  public void switchChannelRequested(boolean inputSwitchChannelRequested) {
    activity.switchChannelRequested(inputSwitchChannelRequested);
  }
  public boolean accountOptionSent() { return activity.accountOptionSent(); }
  public void accountOptionSent(boolean inputAccountOptionSent) {
    activity.accountOptionSent(inputAccountOptionSent);
  }
  public boolean keepAliveStarted() { return activity.keepAliveStarted(); }
  public void keepAliveStarted(boolean inputKeepAliveStarted) { activity.keepAliveStarted(inputKeepAliveStarted); }
  public boolean shutdownRequested() { return activity.shutdownRequested(); }
  public void shutdownRequested(boolean inputShutdownRequested) {
    activity.shutdownRequested(inputShutdownRequested);
  }
  public boolean membershipSent() { return activity.membershipSent(); }
  public void membershipSent(boolean inputMembershipSent) { activity.membershipSent(inputMembershipSent); }
  public boolean vipFrameSent() { return activity.vipFrameSent(); }
  public void vipFrameSent(boolean inputVipFrameSent) { activity.vipFrameSent(inputVipFrameSent); }
  public void countRx(int byteCount) { activity.countRx(byteCount); }
  public void countTx(int byteCount) { activity.countTx(byteCount); }
  public void countRxFrame() { activity.countRxFrame(); }
  public void countTxFrame() { activity.countTxFrame(); }
  public long receivedBytes() { return activity.receivedBytes(); }
  public long sentBytes() { return activity.sentBytes(); }
  public long receivedFrames() { return activity.receivedFrames(); }
  public String stats() { return activity.stats(); }

  // Inventory restore, equipment revisions and published status projections.
  public int pendingInventoryRestore() { return equipment.pendingInventoryRestore(); }
  public void pendingInventoryRestore(int inputPendingInventoryRestore) {
    equipment.pendingInventoryRestore(inputPendingInventoryRestore);
  }
  public boolean playerSelected() { return equipment.playerSelected(); }
  public EquipmentSnapshot equipmentSnapshot() { return equipment.equipmentSnapshot(); }
  public void equipmentSnapshot(EquipmentSnapshot inputEquipmentSnapshot) {
    equipment.equipmentSnapshot(inputEquipmentSnapshot);
  }
  public String equipmentPublishedRevision() { return equipment.equipmentPublishedRevision(); }
  public void equipmentPublishedRevision(String inputEquipmentPublishedRevision) {
    equipment.equipmentPublishedRevision(inputEquipmentPublishedRevision);
  }
  public String actorStatusPublishedRevision() { return equipment.actorStatusPublishedRevision(); }
  public void actorStatusPublishedRevision(String inputActorStatusPublishedRevision) {
    equipment.actorStatusPublishedRevision(inputActorStatusPublishedRevision);
  }
  public Map<String, Double> actorStatusValues() { return equipment.actorStatusValues(); }
  public void actorStatusValues(Map<String, Double> statusValues) { equipment.actorStatusValues(statusValues); }
  public boolean equipmentWatchStarted() { return equipment.equipmentWatchStarted(); }
  public Map<Long, String> equipmentListRevisions() { return equipment.equipmentListRevisions(); }
  public void equipmentWatchStarted(boolean inputEquipmentWatchStarted) {
    equipment.equipmentWatchStarted(inputEquipmentWatchStarted);
  }
  public void playerSelected(boolean inputPlayerSelected) { equipment.playerSelected(inputPlayerSelected); }
  public String id() { return this.id; }
  public Channel channel() { return this.channel; }
  public Stage stage() { return this.stage; }
  public Instant connectedAt() { return this.connectedAt; }

  public String remote() {
    return this.channel.remoteAddress() == null ? "?" : this.channel.remoteAddress().toString();
  }

  public long accountId() {
    return this.accountId;
  }

  public void accountId(long inputAccountId) {
    if (this.accountId != inputAccountId) {
      discardAccountMana();
      this.secondPasswordAuthenticated = false;
    }
    this.accountId = inputAccountId;
  }

  public String account() {
    return this.account;
  }

  public void account(String accountName) {
    String next = accountName == null ? "" : accountName;
    SessionManager managerToRelease = null;
    String keyToRelease = null;
    synchronized (this.ownershipLock) {
      if (!this.account.equals(next)) {
        discardAccountMana();
        this.secondPasswordAuthenticated = false;
        if (!this.account.isEmpty() || next.isEmpty()) {
          this.accountId = -1L;
        }
        managerToRelease = this.ownedManager;
        keyToRelease = this.ownedAccountKey;
        this.ownedManager = null;
        this.ownedAccountKey = null;
      }
      this.account = next;
    }
    if (managerToRelease != null && keyToRelease != null) {
      managerToRelease.releaseAccountOwnershipKey(keyToRelease, this);
    }
  }

  /** Called only after findByLoginAndName confirmed an owned character. */
  public void selectCharacter(CharacterDao.Character role) {
    if (account.isBlank() || role == null || role.accountId() <= 0
        || role.id() <= 0 || role.id() > Integer.MAX_VALUE
        || role.slot() < 0 || role.slot() >= roleMana.length) {
      throw new IllegalArgumentException("Invalid character seat");
    }
    if (this.accountId > 0L && role.accountId() != this.accountId) {
      throw new IllegalStateException("Character account mismatch with bound session accountId");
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
    this.accountId = role.accountId();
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
        || role.accountId() != manaOwnerId || serial <= 0 || serial != village.playerSerial()) {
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
      resetCharacterRuntimeState();
      this.characterId = inputCharacterId;
      this.characterDetachClaimed.set(inputCharacterId <= 0);
    }
  }

  public Object detachLock() {
    return this.detachLock;
  }

  public boolean tryClaimCharacterDetach() {
    return this.characterId > 0 && this.characterDetachClaimed.compareAndSet(false, true);
  }

  public void resetCharacterRuntimeState() {
    dungeon.resetForCharacterSwitch();
    actors.resetQuestActors();
    actors.combatPlayerHp(-1.0);
    equipment.pendingInventoryRestore(0);
    village.pendingVillageReturn(null);
    village.villageEntry(false);
    village.villageASent(false);
    village.villageCSent(false);
    village.enter151Pending(false);
    this.clearVillagePositionReports();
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

  public boolean loginBatchSent() {
    return this.loginBatchSent;
  }

  public void loginBatchSent(boolean inputLoginBatchSent) {
    this.loginBatchSent = inputLoginBatchSent;
  }

  public boolean secondPasswordAuthenticated() {
    return this.secondPasswordAuthenticated;
  }

  public void secondPasswordAuthenticated(boolean authenticated) {
    this.secondPasswordAuthenticated = authenticated;
  }

  public void revoke() {
    SessionManager managerToRelease;
    String keyToRelease;
    synchronized (this.ownershipLock) {
      this.revoked = true;
      this.secondPasswordAuthenticated = false;
      managerToRelease = this.ownedManager;
      keyToRelease = this.ownedAccountKey;
      this.ownedManager = null;
      this.ownedAccountKey = null;
    }
    if (managerToRelease != null && keyToRelease != null) {
      managerToRelease.releaseAccountOwnershipKey(keyToRelease, this);
    }
  }

  public boolean isRevoked() {
    return this.revoked;
  }

  record OwnershipBinding(SessionManager manager, String accountKey) {}

  Object ownershipLock() {
    return this.ownershipLock;
  }

  OwnershipBinding bindOwnership(SessionManager manager, String normalizedKey) {
    OwnershipBinding previous =
        this.ownedManager != null && this.ownedAccountKey != null
            ? new OwnershipBinding(this.ownedManager, this.ownedAccountKey)
            : null;
    this.ownedManager = manager;
    this.ownedAccountKey = normalizedKey;
    return previous;
  }

  void clearOwnership(SessionManager manager, String normalizedKey) {
    synchronized (this.ownershipLock) {
      if (this.ownedManager == manager && normalizedKey.equals(this.ownedAccountKey)) {
        this.ownedManager = null;
        this.ownedAccountKey = null;
      }
    }
  }

  String detachOwnedKey(SessionManager manager) {
    synchronized (this.ownershipLock) {
      if (this.ownedManager != manager) {
        return null;
      }
      String key = this.ownedAccountKey;
      this.ownedManager = null;
      this.ownedAccountKey = null;
      return key;
    }
  }

  public boolean tryMarkSharedStateCleaned() {
    return this.sharedStateCleaned.compareAndSet(false, true);
  }

  public boolean isSharedStateCleaned() {
    return this.sharedStateCleaned.get();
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

  @Override
  public String toString() {
    return this.stage.label() + "#" + this.id + "@" + this.remote();
  }
}
