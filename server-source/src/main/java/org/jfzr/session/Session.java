package org.jfzr.session;

import io.netty.channel.Channel;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jfzr.concurrency.SessionLifecycleRegistry;
import org.jfzr.crypto.CryptorFactory;
import org.jfzr.crypto.ICryptor;
import org.jfzr.crypto.IdentityCryptor;
import org.jfzr.crypto.SboxCryptor;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.LoadingGate;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;

/**
 * Player connection session with deterministic AutoCloseable lifecycle cleanup.
 */
public final class Session implements AutoCloseable {
  private static final Method CRYPT_ENC_FACTORY;
  private static final Method CRYPT_DEC_FACTORY;

  static {
    Method encM = null;
    Method decM = null;
    for (Method m : CryptorFactory.class.getDeclaredMethods()) {
      if (Modifier.isStatic(m.getModifiers())
          && ICryptor.class.isAssignableFrom(m.getReturnType())
          && m.getParameterCount() == 1
          && m.getParameterTypes()[0] == int.class) {
        m.setAccessible(true);
        String lower = m.getName().toLowerCase(Locale.ROOT);
        if (lower.contains("enc") || lower.contains("down")) {
          encM = m;
        } else if (lower.contains("dec") || lower.contains("up")) {
          decM = m;
        }
      }
    }
    CRYPT_ENC_FACTORY = encM;
    CRYPT_DEC_FACTORY = decM;
  }

  private final String id;
  private final long numericId;
  private final Channel channel;
  private final Stage stage;
  private final Instant connectedAt = Instant.now();
  private final AtomicLong rxBytes = new AtomicLong();
  private final AtomicLong txBytes = new AtomicLong();
  private final AtomicLong rxFrames = new AtomicLong();
  private final AtomicLong txFrames = new AtomicLong();
  private volatile long lastActiveMillis = System.currentTimeMillis();

  private final SessionLifecycleRegistry<Session> lifecycle = new SessionLifecycleRegistry<>();
  private final Set<String> publishedQuestAuxiliaries = ConcurrentHashMap.newKeySet();
  private final List<Packet> gatedFrames = Collections.synchronizedList(new ArrayList<>());
  private volatile boolean loadingGateOpen = true;

  private volatile long accountId = -1L;
  private volatile int characterId = -1;
  private volatile String account = "";
  private volatile String characterName = "";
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
  private volatile StageRoom stageRoom = new StageRoom();
  private volatile String lastServiceNpcKey;
  private volatile long diagnosticProbeMillis;

  public Session(String id, Channel channel, Stage stage) {
    this.id = Objects.requireNonNull(id, "id");
    this.numericId = parseHexOrHash(id);
    this.channel = channel;
    this.stage = stage == null ? Stage.GAME : stage;
  }

  public Session(long sessionId, Channel channel) {
    this(sessionId, "game", channel);
  }

  public Session(long sessionId, String serviceName, Channel channel) {
    this.id = Long.toHexString(sessionId);
    this.numericId = sessionId;
    this.channel = channel;
    this.stage = resolveStageName(serviceName);
  }

  private static long parseHexOrHash(String rawId) {
    try { return Long.parseUnsignedLong(rawId, 16); }
    catch (NumberFormatException ex) { return rawId.hashCode() & 0x7FFFFFFFL; }
  }

  private static Stage resolveStageName(String serviceName) {
    if (serviceName != null) {
      for (Stage st : Stage.values()) {
        if (st.name().equalsIgnoreCase(serviceName) || st.label().equalsIgnoreCase(serviceName)) {
          return st;
        }
      }
    }
    return Stage.GAME;
  }

  public String id() { return this.id; }
  public long numericId() { return this.numericId; }
  public String tag() { return this.stage.label() + "#" + this.id; }
  public Channel channel() { return this.channel; }
  public Stage stage() { return this.stage; }
  public Instant connectedAt() { return this.connectedAt; }
  public String remote() {
    return this.channel == null || this.channel.remoteAddress() == null
        ? "?"
        : this.channel.remoteAddress().toString();
  }
  public String remoteAddress() { return remote(); }

  public long accountId() { return this.accountId; }
  public void accountId(long accountId) { this.accountId = accountId; }
  public String account() { return this.account; }
  public void account(String login) { this.account = login == null ? "" : login; }
  public String accountLogin() { return this.account; }
  public void accountLogin(String login) { account(login); }
  public String characterName() { return this.characterName; }
  public void characterName(String name) { this.characterName = name == null ? "" : name; }

  public int characterId() { return this.characterId; }
  public void characterId(int nextCharacterId) {
    if (this.characterId != nextCharacterId) {
      leaveStageRoom();
      this.dungeonRunId = null;
      this.dungeonRunStartedAtMillis = 0L;
      this.pendingInventoryRestore = 0;
      this.pendingVillageReturn = null;
      this.publishedQuestAuxiliaries.clear();
      this.clearVillagePositionReports();
    }
    this.characterId = nextCharacterId;
  }

  public StageLicenseDao.ReturnPoint pendingVillageReturn() { return this.pendingVillageReturn; }
  public void pendingVillageReturn(StageLicenseDao.ReturnPoint point) { this.pendingVillageReturn = point; }
  public boolean villageGateEntered() { return this.villageGateEntered; }
  public StageLicenseDao.ReturnPoint gateReturnPoint() { return this.gateReturnPoint; }

  public void recordVillagePosition(StageLicenseDao.ReturnPoint point) {
    StageLicenseDao.ReturnPoint prev = this.latestVillageReport;
    if (prev != null
        && prev.characterId() == point.characterId()
        && prev.village().equals(point.village())
        && prev.sector().equals(point.sector())) {
      if (prev.equals(point)) return;
      this.previousVillageReport = prev;
    } else {
      this.clearVillagePositionReports();
    }
    this.latestVillageReport = point;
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

  public RoleBusinessFrames.Scene sceneIdentity() { return this.sceneIdentity; }
  public void sceneIdentity(RoleBusinessFrames.Scene scene) {
    this.sceneIdentity = scene;
    this.clearVillagePositionReports();
    if (scene != null) {
      this.scenePosition(new float[] {scene.x(), scene.y(), scene.z()});
      this.sceneDirection(new float[] {scene.dx(), scene.dy(), scene.dz()});
    }
  }

  public float[] scenePosition() {
    float[] vec = this.scenePosition;
    return vec == null ? null : vec.clone();
  }
  public void scenePosition(float[] vec) { this.scenePosition = sceneVector(vec); }
  public float[] sceneDirection() {
    float[] vec = this.sceneDirection;
    return vec == null ? null : vec.clone();
  }
  public void sceneDirection(float[] vec) { this.sceneDirection = sceneVector(vec); }

  private static float[] sceneVector(float[] vec) {
    if (vec == null) return null;
    if (vec.length != 3) throw new IllegalArgumentException("Scene vector requires three coordinates");
    for (float coord : vec) {
      if (!Float.isFinite(coord)) throw new IllegalArgumentException("Nonfinite scene coordinate");
    }
    return vec.clone();
  }

  public int pendingInventoryRestore() { return this.pendingInventoryRestore; }
  public void pendingInventoryRestore(int restore) { this.pendingInventoryRestore = restore; }
  public void trialMentor(int serial) { this.trialMentors.add(serial); }
  public boolean isTrialMentor(int serial) { return this.trialMentors.contains(serial); }
  public Integer trialSummon(String key) { return this.trialSummons.get(key); }
  public void trialSummon(String key, int serial) { this.trialSummons.put(key, serial); }
  public List<String> baseNpcIds() { return this.baseNpcIds; }
  public void baseNpcIds(List<String> npcIds) { this.baseNpcIds = List.copyOf(npcIds); }
  public String questNpcId(int serial) { return this.questNpcs.get(serial); }

  public List<Integer> takeExperienceDeaths() {
    List<Integer> copy = List.copyOf(this.experienceDeaths);
    this.experienceDeaths.clear();
    return copy;
  }

  public void retryExperienceDeath(int serial) {
    if (!this.experienceDeaths.contains(serial)) this.experienceDeaths.add(serial);
  }

  public boolean lootActorSent(int serial) { return this.lootActorsSent.contains(serial); }
  public void markLootActorSent(int serial) { this.lootActorsSent.add(serial); }
  public void lootPosition(int serial, float[] pos) { this.lootPositions.put(serial, pos.clone()); }
  public float[] lootPosition(int serial) {
    float[] pos = this.lootPositions.get(serial);
    return pos == null ? null : pos.clone();
  }

  public List<Integer> takeLootDeaths() {
    List<Integer> copy = List.copyOf(this.lootDeaths);
    this.lootDeaths.clear();
    return copy;
  }

  public void questNpc(int serial, String npcId) {
    if (serial != 0 && npcId != null && !npcId.isBlank()) this.questNpcs.put(serial, npcId);
  }

  public String visibleNpc(int hash) {
    String found = null;
    for (String npcId : questNpcs.values()) {
      if (npcId != null && ItemHash.of(npcId) == hash) {
        if (found != null && !found.equals(npcId)) return null;
        found = npcId;
      }
    }
    return found;
  }

  public boolean hasQuestNpc(String npcId) { return this.questNpcs.containsValue(npcId); }

  public void noteQuestDeath(int serial) {
    String npcId = this.questNpcs.get(serial);
    if (npcId != null && this.questDeadSerials.add(serial)) {
      if (!isTrialMentor(serial) && NpcClassifier.kindOf(npcId) == NpcClassifier.Kind.HOSTILE) {
        stageRoom.metrics().kill(System.nanoTime());
      }
      this.questDeaths.add(npcId);
      this.lootDeaths.add(serial);
      this.experienceDeaths.add(serial);
    }
  }

  public List<String> takeQuestDeaths() {
    List<String> copy = List.copyOf(this.questDeaths);
    this.questDeaths.clear();
    return copy;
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

  public StageRoom stageRoom() { return stageRoom; }
  public void leaveStageRoom() {
    this.stageRoom = new StageRoom();
    this.lastServiceNpcKey = null;
  }
  public String lastServiceNpcKey() { return lastServiceNpcKey; }
  public void lastServiceNpcKey(String value) { lastServiceNpcKey = value; }
  public long diagnosticProbeMillis() { return diagnosticProbeMillis; }
  public void diagnosticProbeMillis(long value) { diagnosticProbeMillis = value; }

  public boolean handshakeDone() { return this.handshakeDone; }
  public void handshakeDone(boolean done) { this.handshakeDone = done; }
  public boolean cryptEnabled() { return this.cryptEnabled; }
  public boolean switchChannelRequested() { return this.switchChannelRequested; }
  public void switchChannelRequested(boolean requested) { this.switchChannelRequested = requested; }
  public boolean accountOptionSent() { return this.accountOptionSent; }
  public void accountOptionSent(boolean sent) { this.accountOptionSent = sent; }
  public boolean keepAliveStarted() { return this.keepAliveStarted; }
  public void keepAliveStarted(boolean started) { this.keepAliveStarted = started; }
  public boolean shutdownRequested() { return this.shutdownRequested; }
  public void shutdownRequested(boolean requested) { this.shutdownRequested = requested; }
  public boolean loginBatchSent() { return this.loginBatchSent; }
  public void loginBatchSent(boolean sent) { this.loginBatchSent = sent; }
  public boolean membershipSent() { return this.membershipSent; }
  public void membershipSent(boolean sent) { this.membershipSent = sent; }
  public boolean vipFrameSent() { return this.vipFrameSent; }
  public void vipFrameSent(boolean sent) { this.vipFrameSent = sent; }
  public int playerSerial() { return this.playerSerial; }
  public void playerSerial(int serial) { this.playerSerial = serial; }
  public boolean enter151Pending() { return this.enter151Pending; }
  public void enter151Pending(boolean pending) { this.enter151Pending = pending; }
  public boolean villageEntry() { return this.villageEntry; }
  public void villageEntry(boolean entry) { this.villageEntry = entry; }
  public boolean villageASent() { return this.villageASent; }
  public void villageASent(boolean sent) { this.villageASent = sent; }
  public boolean villageCSent() { return this.villageCSent; }
  public void villageCSent(boolean sent) { this.villageCSent = sent; }
  public boolean nextStageEntry() { return this.nextStageEntry; }
  public void nextStageEntry(boolean next) { this.nextStageEntry = next; }
  public String currentStage() { return this.currentStage; }
  public void currentStage(String stageId) {
    if (!Objects.equals(this.currentStage, stageId)) this.resetQuestActors();
    this.currentStage = stageId;
  }
  public int dungeonDifficulty() { return this.dungeonDifficulty; }
  public void dungeonDifficulty(int difficulty) { this.dungeonDifficulty = difficulty; }
  public String dungeonRunId() { return this.dungeonRunId; }
  public void dungeonRunId(String runId) {
    if (!Objects.equals(this.dungeonRunId, runId)) stageRoom.metrics().reset();
    this.dungeonRunId = runId;
  }
  public long dungeonRunStartedAtMillis() { return this.dungeonRunStartedAtMillis; }
  public void dungeonRunStartedAtMillis(long startedAt) { this.dungeonRunStartedAtMillis = startedAt; }
  public long stageLicenseCharacterId() { return this.stageLicenseCharacterId; }
  public Map<String, Integer> stageLicenseWires() { return this.stageLicenseWires; }
  public void stageLicenseWires(long charId, Map<String, Integer> wires) {
    this.stageLicenseCharacterId = charId;
    this.stageLicenseWires = Map.copyOf(wires);
  }
  public boolean tutorialASent() { return this.tutorialASent; }
  public void tutorialASent(boolean sent) { this.tutorialASent = sent; }
  public int loadRound() { return this.loadRound; }
  public void loadRound(int round) { this.loadRound = round; }
  public int nextLoadRound() { return ++this.loadRound; }
  public boolean postEnterSent() { return this.postEnterSent; }
  public void postEnterSent(boolean sent) { this.postEnterSent = sent; }
  public boolean round1TailSent() { return this.round1TailSent; }
  public void round1TailSent(boolean sent) { this.round1TailSent = sent; }
  public double combatPlayerMp() { return this.combatPlayerMp; }
  public void combatPlayerMp(double mp) { this.combatPlayerMp = mp; }
  public double combatPlayerHp() { return this.combatPlayerHp; }
  public void combatPlayerHp(double hp) { this.combatPlayerHp = hp; }
  public double combatMonsterHp(int serial) {
    Double hp = this.combatMonsterHp.get(serial);
    return hp == null ? -1.0 : hp;
  }
  public void combatMonsterHp(int serial, double hp) { this.combatMonsterHp.put(serial, hp); }
  public int combatHits() { return this.combatHits; }
  public void combatHits(int hits) { this.combatHits = hits; }
  public byte[] pendingLoadEndBody() { return this.pendingLoadEndBody; }
  public void pendingLoadEndBody(byte[] body) { this.pendingLoadEndBody = body; }
  public int waveAckCount(int group) {
    Integer count = this.waveAckCounts.get(group);
    return count == null ? 0 : count;
  }
  public void waveAckCount(int group, int count) { this.waveAckCounts.put(group, count); }
  public void clearWaveAckCounts() { this.waveAckCounts.clear(); }
  public String sectorResetStage() { return this.sectorResetStage; }
  public void sectorResetStage(String stageId) { this.sectorResetStage = stageId; }
  public boolean availableAllScanned() { return this.availableAllScanned; }
  public void availableAllScanned(boolean scanned) { this.availableAllScanned = scanned; }
  public boolean monsterDeathOpenedDoor() { return this.monsterDeathOpenedDoor; }
  public void monsterDeathOpenedDoor(boolean opened) { this.monsterDeathOpenedDoor = opened; }
  public boolean changeSectorLoadEndSent() { return this.changeSectorLoadEndSent; }
  public void changeSectorLoadEndSent(boolean sent) { this.changeSectorLoadEndSent = sent; }
  public int[] pendingSectorTail() { return this.pendingSectorTail; }
  public void pendingSectorTail(int[] tail) { this.pendingSectorTail = tail; }
  public Set<String> clearedSectors() { return this.clearedSectors; }
  public String pendingReopenGate() { return this.pendingReopenGate; }
  public void pendingReopenGate(String gateId) { this.pendingReopenGate = gateId; }
  public LoadingGate gate() { return this.gate; }
  public List<byte[]> pendingSpawnBodies() { return this.pendingSpawnBodies; }
  public void pendingSpawnBodies(List<byte[]> bodies) { this.pendingSpawnBodies = bodies; }
  public String pendingSectorName() { return this.pendingSectorName; }
  public void pendingSectorName(String name) { this.pendingSectorName = name; }
  public boolean playerSelected() { return this.playerSelected; }
  public void playerSelected(boolean selected) { this.playerSelected = selected; }
  public EquipmentSnapshot equipmentSnapshot() { return this.equipmentSnapshot; }
  public void equipmentSnapshot(EquipmentSnapshot snapshot) { this.equipmentSnapshot = snapshot; }
  public String equipmentPublishedRevision() { return this.equipmentPublishedRevision; }
  public void equipmentPublishedRevision(String rev) { this.equipmentPublishedRevision = rev; }
  public String actorStatusPublishedRevision() { return this.actorStatusPublishedRevision; }
  public void actorStatusPublishedRevision(String rev) { this.actorStatusPublishedRevision = rev; }
  public Map<String, Double> actorStatusValues() { return this.actorStatusValues; }
  public void actorStatusValues(Map<String, Double> values) {
    this.actorStatusValues = values == null ? Map.of() : Map.copyOf(values);
  }
  public boolean equipmentWatchStarted() { return this.equipmentWatchStarted; }
  public void equipmentWatchStarted(boolean started) { this.equipmentWatchStarted = started; }
  public Map<Long, String> equipmentListRevisions() { return this.equipmentListRevisions; }
  public String entrySector() { return this.entrySector; }
  public void entrySector(String sector) { this.entrySector = sector; }
  public boolean combatBossSector() { return this.combatBossSector; }
  public void combatBossSector(boolean boss) { this.combatBossSector = boss; }
  public String combatSector() { return this.combatSector; }
  public void combatSector(String sector) {
    if (!Objects.equals(this.combatSector, sector)) {
      this.resetQuestActors();
      this.combatBossSector = false;
    }
    this.combatSector = sector;
  }
  public boolean identityFrameSent() { return this.identityFrameSent; }
  public void identityFrameSent(boolean sent) { this.identityFrameSent = sent; }

  public ICryptor enc() { return this.enc; }
  public ICryptor dec() { return this.dec; }

  public void enableCrypt(int encKey, int decKey) {
    this.handshakeEncKey = encKey;
    this.handshakeDecKey = decKey;
    try {
      if (CRYPT_ENC_FACTORY != null && CRYPT_DEC_FACTORY != null) {
        this.enc = (ICryptor) CRYPT_ENC_FACTORY.invoke(null, decKey);
        this.dec = (ICryptor) CRYPT_DEC_FACTORY.invoke(null, encKey);
      } else {
        this.enc = new SboxCryptor(decKey, true);
        this.dec = new SboxCryptor(encKey, false);
      }
    } catch (Throwable ex) {
      throw new IllegalStateException("Failed to initialize Sbox stream cryptors", ex);
    }
    this.cryptEnabled = this.enc != IdentityCryptor.INSTANCE;
  }

  public void disableCrypt() {
    this.cryptEnabled = false;
    this.enc = IdentityCryptor.INSTANCE;
    this.dec = IdentityCryptor.INSTANCE;
  }

  public void handshakeMeta(int gst, long serverTime, byte[] frameBytes) {
    this.handshakeGst = gst;
    this.handshakeServerTime = serverTime;
    this.handshakeFrameHex = frameBytes == null ? null : frameBytes.clone();
  }
  public int handshakeEncKey() { return this.handshakeEncKey; }
  public int handshakeDecKey() { return this.handshakeDecKey; }
  public int handshakeGst() { return this.handshakeGst; }
  public long handshakeServerTime() { return this.handshakeServerTime; }
  public byte[] handshakeFrameHex() {
    return this.handshakeFrameHex == null ? null : this.handshakeFrameHex.clone();
  }
  public StringBuilder txTrace() { return this.txTrace; }

  public void countRx(int bytes) {
    if (bytes > 0) this.rxBytes.addAndGet(bytes);
    this.lastActiveMillis = System.currentTimeMillis();
  }
  public void countTx(int bytes) {
    if (bytes > 0) this.txBytes.addAndGet(bytes);
  }
  public void countRxFrame() { this.rxFrames.incrementAndGet(); }
  public void countTxFrame() { this.txFrames.incrementAndGet(); }
  public void recordRx(int bytes) {
    countRx(bytes);
    countRxFrame();
  }
  public void recordTx(int bytes) {
    countTx(bytes);
    countTxFrame();
  }
  public long rxBytes() { return this.rxBytes.get(); }
  public long txBytes() { return this.txBytes.get(); }
  public long rxFrames() { return this.rxFrames.get(); }
  public long txFrames() { return this.txFrames.get(); }
  public long lastActiveMillis() { return this.lastActiveMillis; }
  public void touch() { this.lastActiveMillis = System.currentTimeMillis(); }

  public Set<String> publishedQuestAuxiliaries() { return this.publishedQuestAuxiliaries; }
  public boolean loadingGateOpen() { return this.loadingGateOpen; }
  public void loadingGateOpen(boolean open) { this.loadingGateOpen = open; }
  public void enqueueGatedFrame(Packet packet) {
    if (packet != null && !isClosed()) this.gatedFrames.add(packet);
  }
  public List<Packet> drainGatedFrames() {
    synchronized (this.gatedFrames) {
      if (this.gatedFrames.isEmpty()) return List.of();
      List<Packet> drained = List.copyOf(this.gatedFrames);
      this.gatedFrames.clear();
      return drained;
    }
  }

  public Map<Object, Object> attributes() { return this.lifecycle.view(); }
  public <T> T attribute(Object key, Function<Session, T> factory) {
    return this.lifecycle.getOrCreate(key, this, factory);
  }
  public <T> T attribute(Object key) { return this.lifecycle.get(key); }
  public void putAttribute(Object key, Object value) { this.lifecycle.put(key, value); }
  public Object removeAttribute(Object key) { return this.lifecycle.remove(key); }
  public void onClose(Consumer<Session> callback) { this.lifecycle.onClose(callback); }
  public boolean isClosed() { return this.lifecycle.isClosed(); }

  public int activeCacheEntries() {
    return this.actorStatusValues.size()
        + this.publishedQuestAuxiliaries.size()
        + this.combatMonsterHp.size()
        + this.clearedSectors.size()
        + this.gatedFrames.size()
        + this.lifecycle.size();
  }

  @Override
  public void close() {
    if (!this.lifecycle.close(this)) return;
    disableCrypt();
    leaveStageRoom();
    resetQuestActors();
    clearVillagePositionReports();
    this.actorStatusValues = Map.of();
    this.equipmentSnapshot = null;
    this.equipmentPublishedRevision = null;
    this.actorStatusPublishedRevision = null;
    this.equipmentListRevisions.clear();
    this.publishedQuestAuxiliaries.clear();
    this.clearedSectors.clear();
    this.waveAckCounts.clear();
    this.stageLicenseWires = Map.of();
    this.pendingLoadEndBody = null;
    this.pendingSpawnBodies = null;
    this.pendingSectorTail = null;
    this.handshakeFrameHex = null;
    this.txTrace.setLength(0);
    synchronized (this.gatedFrames) {
      this.gatedFrames.clear();
    }
  }

  public String stats() {
    return String.format(
        "rx=%dB/%d帧 tx=%dB/%d帧",
        this.rxBytes.get(), this.rxFrames.get(), this.txBytes.get(), this.txFrames.get());
  }

  @Override
  public String toString() {
    return tag();
  }
}
