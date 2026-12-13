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
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.RoleBusinessFrames;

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
  public double combatPlayerMp(){return combatPlayerMp;}
  public void combatPlayerMp(double value){combatPlayerMp=value;}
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
  private final Map<Integer, Double> combatMonsterHp = new ConcurrentHashMap<>();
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

  public void pendingVillageReturn(StageLicenseDao.ReturnPoint var1) {
    this.pendingVillageReturn = var1;
  }

  public boolean villageGateEntered() {
    return this.villageGateEntered;
  }

  public StageLicenseDao.ReturnPoint gateReturnPoint() {
    return this.gateReturnPoint;
  }

  public void recordVillagePosition(StageLicenseDao.ReturnPoint var1) {
    StageLicenseDao.ReturnPoint var2 = this.latestVillageReport;
    if (var2 != null && var2.characterId() == var1.characterId() && var2.village().equals(var1.village()) && var2.sector().equals(var1.sector())) {
      if (var2.equals(var1)) {
        return;
      }

      this.previousVillageReport = var2;
    } else {
      this.clearVillagePositionReports();
    }

    this.latestVillageReport = var1;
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

  public void sceneIdentity(RoleBusinessFrames.Scene var1) {
    this.sceneIdentity = var1;
    this.clearVillagePositionReports();
    if (var1 != null) {
      this.scenePosition(new float[]{var1.x(), var1.y(), var1.z()});
      this.sceneDirection(new float[]{var1.dx(), var1.dy(), var1.dz()});
    }
  }

  public float[] scenePosition() {
    float[] var1 = this.scenePosition;
    return var1 == null ? null : (float[])var1.clone();
  }

  public void scenePosition(float[] var1) {
    this.scenePosition = sceneVector(var1);
  }

  public float[] sceneDirection() {
    float[] var1 = this.sceneDirection;
    return var1 == null ? null : (float[])var1.clone();
  }

  public void sceneDirection(float[] var1) {
    this.sceneDirection = sceneVector(var1);
  }

  private static float[] sceneVector(float[] var0) {
    if (var0 == null) {
      return null;
    } else if (var0.length != 3) {
      throw new IllegalArgumentException("Scene vector requires three coordinates");
    } else {
      for (float var4 : var0) {
        if (!Float.isFinite(var4)) {
          throw new IllegalArgumentException("Nonfinite scene coordinate");
        }
      }

      return (float[])var0.clone();
    }
  }

  public int pendingInventoryRestore() {
    return this.pendingInventoryRestore;
  }

  public void pendingInventoryRestore(int var1) {
    this.pendingInventoryRestore = var1;
  }

  public void trialMentor(int var1) {
    this.trialMentors.add(var1);
  }

  public boolean isTrialMentor(int var1) {
    return this.trialMentors.contains(var1);
  }

  public Integer trialSummon(String var1) {
    return this.trialSummons.get(var1);
  }

  public void trialSummon(String var1, int var2) {
    this.trialSummons.put(var1, var2);
  }

  public List<String> baseNpcIds() {
    return this.baseNpcIds;
  }

  public void baseNpcIds(List<String> var1) {
    this.baseNpcIds = List.copyOf(var1);
  }

  public String questNpcId(int var1) {
    return this.questNpcs.get(var1);
  }

  public List<Integer> takeExperienceDeaths() {
    List var1 = List.copyOf(this.experienceDeaths);
    this.experienceDeaths.clear();
    return var1;
  }

  public void retryExperienceDeath(int var1) {
    if (!this.experienceDeaths.contains(var1)) {
      this.experienceDeaths.add(var1);
    }
  }

  public boolean lootActorSent(int var1) {
    return this.lootActorsSent.contains(var1);
  }

  public void markLootActorSent(int var1) {
    this.lootActorsSent.add(var1);
  }

  public void lootPosition(int var1, float[] var2) {
    this.lootPositions.put(var1, (float[])var2.clone());
  }

  public float[] lootPosition(int var1) {
    float[] var2 = this.lootPositions.get(var1);
    return var2 == null ? null : (float[])var2.clone();
  }

  public List<Integer> takeLootDeaths() {
    List var1 = List.copyOf(this.lootDeaths);
    this.lootDeaths.clear();
    return var1;
  }

  public void questNpc(int var1, String var2) {
    if (var1 != 0 && var2 != null && !var2.isBlank()) {
      this.questNpcs.put(var1, var2);
    }
  }

  public String visibleNpc(int hash) {
    String found=null;
    for(String id:questNpcs.values()) if(id!=null && org.jfzr.protocol.ItemHash.of(id)==hash) {
      if(found!=null&&!found.equals(id))return null;found=id;
    }
    return found;
  }
  public boolean hasQuestNpc(String var1) {
    return this.questNpcs.containsValue(var1);
  }

  public void noteQuestDeath(int var1) {
    String var2 = this.questNpcs.get(var1);
    if (var2 != null && this.questDeadSerials.add(var1)) {
      if (!isTrialMentor(var1) && org.jfzr.protocol.NpcClassifier.kindOf(var2) == org.jfzr.protocol.NpcClassifier.Kind.HOSTILE) stageRoom.metrics().kill(System.nanoTime());
      this.questDeaths.add(var2);
      this.lootDeaths.add(var1);
      this.experienceDeaths.add(var1);
    }
  }

  public List<String> takeQuestDeaths() {
    List var1 = List.copyOf(this.questDeaths);
    this.questDeaths.clear();
    return var1;
  }

  public void resetQuestActors() {
    this.combatMonsterHp.clear();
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

  private volatile StageRoom stageRoom = new StageRoom();
  private volatile String lastServiceNpcKey;
  private volatile long diagnosticProbeMillis;

  public StageRoom stageRoom() { return stageRoom; }
  /** Drop our reference; never clear state that a different room/member owns. */
  public void leaveStageRoom() {
    this.stageRoom = new StageRoom();
    this.lastServiceNpcKey = null;
  }
  public String lastServiceNpcKey() { return lastServiceNpcKey; }
  public void lastServiceNpcKey(String value) { lastServiceNpcKey = value; }
  public long diagnosticProbeMillis() { return diagnosticProbeMillis; }
  public void diagnosticProbeMillis(long value) { diagnosticProbeMillis = value; }

  public Session(String var1, Channel var2, Stage var3) {
    this.id = var1;
    this.channel = var2;
    this.stage = var3;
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

  public void accountId(long var1) {
    this.accountId = var1;
  }

  public String account() {
    return this.account;
  }

  public void account(String var1) {
    this.account = var1 == null ? "" : var1;
  }

  public int characterId() {
    return this.characterId;
  }

  public void characterId(int var1) {
    if (this.characterId != var1) {
      leaveStageRoom();
      this.dungeonRunId = null;
      this.dungeonRunStartedAtMillis = 0L;
      this.pendingInventoryRestore = 0;
      this.pendingVillageReturn = null;
      this.clearVillagePositionReports();
    }

    this.characterId = var1;
  }

  public boolean handshakeDone() {
    return this.handshakeDone;
  }

  public void handshakeDone(boolean var1) {
    this.handshakeDone = var1;
  }

  public boolean cryptEnabled() {
    return this.cryptEnabled;
  }

  public boolean switchChannelRequested() {
    return this.switchChannelRequested;
  }

  public void switchChannelRequested(boolean var1) {
    this.switchChannelRequested = var1;
  }

  public boolean accountOptionSent() {
    return this.accountOptionSent;
  }

  public void accountOptionSent(boolean var1) {
    this.accountOptionSent = var1;
  }

  public boolean keepAliveStarted() {
    return this.keepAliveStarted;
  }

  public void keepAliveStarted(boolean var1) {
    this.keepAliveStarted = var1;
  }

  public boolean shutdownRequested() {
    return this.shutdownRequested;
  }

  public void shutdownRequested(boolean var1) {
    this.shutdownRequested = var1;
  }

  public boolean loginBatchSent() {
    return this.loginBatchSent;
  }

  public void loginBatchSent(boolean var1) {
    this.loginBatchSent = var1;
  }

  public boolean membershipSent() {
    return this.membershipSent;
  }

  public void membershipSent(boolean var1) {
    this.membershipSent = var1;
  }

  public int playerSerial() {
    return this.playerSerial;
  }

  public void playerSerial(int var1) {
    this.playerSerial = var1;
  }

  public boolean enter151Pending() {
    return this.enter151Pending;
  }

  public void enter151Pending(boolean var1) {
    this.enter151Pending = var1;
  }

  public boolean villageEntry() {
    return this.villageEntry;
  }

  public void villageEntry(boolean var1) {
    this.villageEntry = var1;
  }

  public boolean villageASent() {
    return this.villageASent;
  }

  public void villageASent(boolean var1) {
    this.villageASent = var1;
  }

  public boolean villageCSent() {
    return this.villageCSent;
  }

  public void villageCSent(boolean var1) {
    this.villageCSent = var1;
  }

  public boolean nextStageEntry() {
    return this.nextStageEntry;
  }

  public void nextStageEntry(boolean var1) {
    this.nextStageEntry = var1;
  }

  public String currentStage() {
    return this.currentStage;
  }

  public int dungeonDifficulty() {
    return this.dungeonDifficulty;
  }

  public void dungeonDifficulty(int var1) {
    this.dungeonDifficulty = var1;
  }

  public String dungeonRunId() {
    return this.dungeonRunId;
  }

  public void dungeonRunId(String var1) {
    if (!java.util.Objects.equals(this.dungeonRunId, var1)) stageRoom.metrics().reset();
    this.dungeonRunId = var1;
  }

  public long dungeonRunStartedAtMillis() {
    return this.dungeonRunStartedAtMillis;
  }

  public void dungeonRunStartedAtMillis(long var1) {
    this.dungeonRunStartedAtMillis = var1;
  }

  public long stageLicenseCharacterId() {
    return this.stageLicenseCharacterId;
  }

  public Map<String, Integer> stageLicenseWires() {
    return this.stageLicenseWires;
  }

  public void stageLicenseWires(long var1, Map<String, Integer> var3) {
    this.stageLicenseCharacterId = var1;
    this.stageLicenseWires = Map.copyOf(var3);
  }

  public void currentStage(String var1) {
    if (!Objects.equals(this.currentStage, var1)) {
      this.resetQuestActors();
    }

    this.currentStage = var1;
  }

  public boolean tutorialASent() {
    return this.tutorialASent;
  }

  public void tutorialASent(boolean var1) {
    this.tutorialASent = var1;
  }

  public int loadRound() {
    return this.loadRound;
  }

  public void loadRound(int var1) {
    this.loadRound = var1;
  }

  public int nextLoadRound() {
    return ++this.loadRound;
  }

  public boolean postEnterSent() {
    return this.postEnterSent;
  }

  public void postEnterSent(boolean var1) {
    this.postEnterSent = var1;
  }

  public boolean round1TailSent() {
    return this.round1TailSent;
  }

  public void round1TailSent(boolean var1) {
    this.round1TailSent = var1;
  }

  public double combatPlayerHp() {
    return this.combatPlayerHp;
  }

  public void combatPlayerHp(double var1) {
    this.combatPlayerHp = var1;
  }

  public double combatMonsterHp(int var1) {
    Double var2 = this.combatMonsterHp.get(var1);
    return var2 == null ? -1.0 : var2;
  }

  public void combatMonsterHp(int var1, double var2) {
    this.combatMonsterHp.put(var1, var2);
  }

  public int combatHits() {
    return this.combatHits;
  }

  public void combatHits(int var1) {
    this.combatHits = var1;
  }

  public byte[] pendingLoadEndBody() {
    return this.pendingLoadEndBody;
  }

  public void pendingLoadEndBody(byte[] var1) {
    this.pendingLoadEndBody = var1;
  }

  public int waveAckCount(int var1) {
    Integer var2 = this.waveAckCounts.get(var1);
    return var2 == null ? 0 : var2;
  }

  public void waveAckCount(int var1, int var2) {
    this.waveAckCounts.put(var1, var2);
  }

  public void clearWaveAckCounts() {
    this.waveAckCounts.clear();
  }

  public String sectorResetStage() {
    return this.sectorResetStage;
  }

  public void sectorResetStage(String var1) {
    this.sectorResetStage = var1;
  }

  public boolean availableAllScanned() {
    return this.availableAllScanned;
  }

  public void availableAllScanned(boolean var1) {
    this.availableAllScanned = var1;
  }

  public boolean monsterDeathOpenedDoor() {
    return this.monsterDeathOpenedDoor;
  }

  public void monsterDeathOpenedDoor(boolean var1) {
    this.monsterDeathOpenedDoor = var1;
  }

  public boolean changeSectorLoadEndSent() {
    return this.changeSectorLoadEndSent;
  }

  public void changeSectorLoadEndSent(boolean var1) {
    this.changeSectorLoadEndSent = var1;
  }

  public int[] pendingSectorTail() {
    return this.pendingSectorTail;
  }

  public void pendingSectorTail(int[] var1) {
    this.pendingSectorTail = var1;
  }

  public Set<String> clearedSectors() {
    return this.clearedSectors;
  }

  public String pendingReopenGate() {
    return this.pendingReopenGate;
  }

  public void pendingReopenGate(String var1) {
    this.pendingReopenGate = var1;
  }

  public LoadingGate gate() {
    return this.gate;
  }

  public List<byte[]> pendingSpawnBodies() {
    return this.pendingSpawnBodies;
  }

  public void pendingSpawnBodies(List<byte[]> var1) {
    this.pendingSpawnBodies = var1;
  }

  public String pendingSectorName() {
    return this.pendingSectorName;
  }

  public void pendingSectorName(String var1) {
    this.pendingSectorName = var1;
  }

  public boolean playerSelected() {
    return this.playerSelected;
  }

  public EquipmentSnapshot equipmentSnapshot() {
    return this.equipmentSnapshot;
  }

  public void equipmentSnapshot(EquipmentSnapshot var1) {
    this.equipmentSnapshot = var1;
  }

  public String equipmentPublishedRevision() {
    return this.equipmentPublishedRevision;
  }

  public void equipmentPublishedRevision(String var1) {
    this.equipmentPublishedRevision = var1;
  }

  public String actorStatusPublishedRevision() {
    return this.actorStatusPublishedRevision;
  }

  public void actorStatusPublishedRevision(String var1) {
    this.actorStatusPublishedRevision = var1;
  }

  public Map<String, Double> actorStatusValues() {
    return this.actorStatusValues;
  }

  public void actorStatusValues(Map<String, Double> var1) {
    this.actorStatusValues = Map.copyOf(var1);
  }

  public boolean equipmentWatchStarted() {
    return this.equipmentWatchStarted;
  }

  public Map<Long, String> equipmentListRevisions() {
    return this.equipmentListRevisions;
  }

  public void equipmentWatchStarted(boolean var1) {
    this.equipmentWatchStarted = var1;
  }

  public void playerSelected(boolean var1) {
    this.playerSelected = var1;
  }

  public String entrySector() {
    return this.entrySector;
  }

  public void entrySector(String var1) {
    this.entrySector = var1;
  }

  public boolean combatBossSector() {
    return this.combatBossSector;
  }

  public void combatBossSector(boolean var1) {
    this.combatBossSector = var1;
  }

  public String combatSector() {
    return this.combatSector;
  }

  public void combatSector(String var1) {
    if (!Objects.equals(this.combatSector, var1)) {
      this.resetQuestActors();
      this.combatBossSector = false;
    }

    this.combatSector = var1;
  }

  public boolean identityFrameSent() {
    return this.identityFrameSent;
  }

  public void identityFrameSent(boolean var1) {
    this.identityFrameSent = var1;
  }

  public boolean vipFrameSent() {
    return this.vipFrameSent;
  }

  public void vipFrameSent(boolean var1) {
    this.vipFrameSent = var1;
  }

  public void enableCrypt(int var1, int var2) {
    this.handshakeEncKey = var1;
    this.handshakeDecKey = var2;
    this.dec = CryptorFactory.clientUplink(var1);
    this.enc = CryptorFactory.serverDownlink(var2);
    this.cryptEnabled = true;
  }

  public void handshakeMeta(int var1, long var2, byte[] var4) {
    this.handshakeGst = var1;
    this.handshakeServerTime = var2;
    this.handshakeFrameHex = var4;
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

  public void countRx(int var1) {
    this.rxBytes.addAndGet((long)var1);
  }

  public void countTx(int var1) {
    this.txBytes.addAndGet((long)var1);
  }

  public void countRxFrame() {
    this.rxFrames.incrementAndGet();
  }

  public void countTxFrame() {
    this.txFrames.incrementAndGet();
  }

  public long receivedBytes() { return this.rxBytes.get(); }
  public long sentBytes() { return this.txBytes.get(); }
  public long receivedFrames() { return this.rxFrames.get(); }

  public String stats() {
    return String.format("rx=%dB/%d\u5e27 tx=%dB/%d\u5e27", this.rxBytes.get(), this.rxFrames.get(), this.txBytes.get(), this.txFrames.get());
  }

  @Override
  public String toString() {
    return this.stage.label() + "#" + this.id + "@" + this.remote();
  }
}
