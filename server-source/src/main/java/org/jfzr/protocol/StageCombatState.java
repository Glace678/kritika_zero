// 【模块职责】维护单房间的战斗生命、命中与清场状态。
// 【上游入口与下游输出】来自房间进图、0x1DD9、0xF704、0x6D54 与 0xA6B8，输出权威 0xE776。
// 【线程模型与不变量】房间同步访问；无来源的怪物血量与波次所有者不能进入结算。
// 【安全修改指南（供人类与轻量 AI 阅读）】校验缺失数据时运行 ZenithIdentityRegression 和 gameplay_e2e.py。
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.jfzr.config.ServerConfig;
import org.jfzr.combat.DamageFormulaEngine;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.data.Database;
import java.nio.file.Path;
import org.jfzr.session.Session;
import org.jfzr.session.StageWaveSerials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Mutable state for one dungeon room. Live callers obtain it from their own Session. */
public final class StageCombatState {
  private static final Logger log = LoggerFactory.getLogger(CombatHandler.class);
  private static final int HASH16_SERIALS = 9281;
  private static final int HASH16_LAST_ATTACKED = 25058;
  private static final int CONTAINER_TYPE_HASH = 14652;
  public static final int HIT_MAGIC = 960267203;
  private static final int HIT_REC = 109;
  private static final boolean ENABLED =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.combat", "true"));
  private static final boolean SHOW_UI =
      !"false".equalsIgnoreCase(System.getProperty("jfzr.combatShowUi", "true"));
  private static final long CHANGE_HP_INFO_HASH =
      Long.parseLong(System.getProperty("jfzr.combatChangeHpInfoHash", "-1"));
  private static final boolean HP_AS_INT =
      "i64".equalsIgnoreCase(System.getProperty("jfzr.combatHpEncoding", "i64"));
  private volatile int playerSerial;
  // Unlike the settlement claim version, this changes only when this room resets its sector.
  private volatile long sectorEntryGeneration;

  public long sectorEntryGeneration() {
    return sectorEntryGeneration;
  }
  private final Map<Integer, String> MONSTER_SERIALS = new ConcurrentHashMap<>();
  private final StageMonsterHealth monsterHealth;
  private final boolean detached;
  private final StageSettlementState settlement;
  private final Map<Integer, String> PENDING_ALIVE = new ConcurrentHashMap<>();
  private final Map<Integer, Integer> SERIAL_REGIDX = new ConcurrentHashMap<>();
  private final Map<Integer, Boolean> DESTROYED = new ConcurrentHashMap<>();
  private final Map<Integer, Boolean> SECTOR_ALIVE = new ConcurrentHashMap<>();
  private final Map<String, Integer> SECTOR_KIND_COUNT = new ConcurrentHashMap<>();
  private final Map<Integer, NpcClassifier.Kind> SECTOR_CLASSIFIED = new java.util.HashMap<>();
  private final AtomicReference<String> FALLBACK_SECTOR = new AtomicReference<>("Sector01");
  private volatile boolean sectorCleared;
  public static final int WARP_GATE_RESULT = Integer.getInteger("jfzr.warpGateResult", 0);
  private final DetachedWaveReplies detachedWaveReplies;

  /** Legacy offline replies, isolated from the production wave engine. The battle monitor owns this holder. */
  private static final class DetachedWaveReplies {
    final Map<Integer, byte[]> bodies = new ConcurrentHashMap<>();
    byte[] ack;
    int owner;

    void reset() {
      bodies.clear();
      ack = null;
    }

    Map<Integer, byte[]> takeBodies() {
      var orderedLookup = new LinkedHashMap<>(bodies);
      bodies.clear();
      return orderedLookup;
    }

    byte[] takeAck() {
      byte[] payload = ack;
      ack = null;
      return payload;
    }
  }
  private final StageWaveSerials waveSerials;

  private final org.jfzr.combat.SkillCast casts = new org.jfzr.combat.SkillCast();
  private final org.jfzr.combat.EncounterGeometry geometry =
      new org.jfzr.combat.EncounterGeometry();
  private final org.jfzr.combat.CombatModifiers modifiers = new org.jfzr.combat.CombatModifiers();
  private Database combatDb;
  private org.jfzr.combat.SkillBlessings blessings;
  private org.jfzr.physics.StagePreloadCache activePreload;
  private Path combatResources;
  private volatile org.jfzr.combat.ChaosTower tower;

  /** Mode only; callers that use the mutable tower still follow its existing owner/monitor paths. */
  public boolean hasTower() {
    return tower != null;
  }

  public synchronized org.jfzr.combat.ChaosTower tower() {
    return tower;
  }

  public synchronized void tower(org.jfzr.combat.ChaosTower chaosTower) {
    tower = chaosTower;
  }

  /** An ordinary entry in an already ordinary room has no tower state to mutate. */
  public void configureEntryTower(Session owner, org.jfzr.combat.ChaosTower route) {
    requireLiveRoomOwner(owner);
    if (detached || route != null || hasTower()) {
      tower(route);
    }
  }

  public synchronized void claimTowerBuff(byte[] body) {
    if (towerMayAdvance() && body != null && (body.length == 0 || body.length == 3)) {
      tower.claim(modifiers, System.nanoTime());
    }
  }

  public synchronized boolean towerMayAdvance() {
    return tower != null && sectorCleared && SECTOR_ALIVE.isEmpty() && !settlement.read().done();
  }

  public synchronized boolean towerWaveDue() {
    return tower != null
        && tower.hasWave()
        && SECTOR_CLASSIFIED.size() > 0
        && SECTOR_ALIVE.isEmpty()
        && !sectorCleared;
  }

  private final org.jfzr.physics.ServerPhysicsWorld physics =
      org.jfzr.physics.ServerPhysicsWorld.configured();

  public org.jfzr.physics.ServerPhysicsWorld physics() {
    return physics;
  }

  public void observeMotion(Session clientSession, Packet packet) {
    if (!detached) {
      requireLiveRoomOwner(clientSession);
      recordMotion(clientSession, packet);
      return;
    }
    synchronized (this) {
      recordMotion(clientSession, packet);
    }
  }

  private void requireLiveRoomOwner(Session clientSession) {
    if (!detached) {
      monsterHealth.requireOwner();
      if (clientSession == null || clientSession.stageRoom().combat() != this) {
        throw new IllegalStateException("Room mutation requires the current room session");
      }
    }
  }

  private void recordMotion(Session clientSession, Packet packet) {
    long now = System.nanoTime();
    geometry.observe(clientSession, packet, now);
    if (!physics.enabled()) {
      return;
    }

    var point = geometry.acceptedPosition(now);
    if (point != null && activePreload != null) {
      var sector = activePreload.get(clientSession.currentStage(), sectorOf(clientSession));
      if (sector != null) {
        physics.observe(clientSession.playerSerial(), sector.map(), point, now);
      } else {
        physics.remove(clientSession.playerSerial());
      }
    }
  }

  public org.jfzr.combat.SkillCast.PaidPractice paidPractice(
      Session owner, org.jfzr.game.VerifiedPracticeEntry.Pose origin) {
    if (!detached) {
      requireLiveRoomOwner(owner);
      return paidAtOrigin(owner, origin);
    }
    synchronized (this) {
      return paidAtOrigin(owner, origin);
    }
  }

  private org.jfzr.combat.SkillCast.PaidPractice paidAtOrigin(
      Session owner, org.jfzr.game.VerifiedPracticeEntry.Pose origin) {
    if (origin == null || !geometry.stillAtPracticeOrigin(origin)) {
      return null;
    }
    return casts.paidPractice(owner);
  }

  public boolean useSkill(Session clientSession, byte[] body) {
    return useSkill(clientSession, body, null, null, null);
  }

  public boolean useSkill(Session actor, byte[] body, org.jfzr.combat.NativeLaunchBook launches,
      org.jfzr.combat.SkillBlessingBook book, java.util.function.Consumer<Packet> changes) {
    if (!detached) {
      requireLiveRoomOwner(actor);
      return admitCast(actor, body, launches, book, changes);
    }
    synchronized (this) {
      return admitCast(actor, body, launches, book, changes);
    }
  }

  private boolean admitCast(Session actor, byte[] body, org.jfzr.combat.NativeLaunchBook launches,
      org.jfzr.combat.SkillBlessingBook book, java.util.function.Consumer<Packet> changes) {
    long now = System.nanoTime();
    if (combatDb == null || !casts.start(combatDb, combatResources, actor, body, now, launches)) {
      return false;
    }
    if (blessings != null && book != null && tower == null && !settlement.read().limitsCombat()) {
      blessings.paid(combatDb, combatResources, actor, casts.paidContact(), book, now, changes);
    }
    return true;
  }

  public Map<String, Double> panel(Session actor) {
    if (!detached) {
      requireLiveRoomOwner(actor);
      return panel(actor, System.nanoTime());
    }
    synchronized (this) {
      return panel(actor, System.nanoTime());
    }
  }

  private Map<String, Double> panel(Session actor, long now) {
    if (blessings == null) {
      return actor.actorStatusValues();
    }
    return blessings.panel(actor, now);
  }

  public int reserveBlessingSerial(int ownerSerial) {
    if (!detached) {
      monsterHealth.requireOwner();
      return nextBlessingSerial(ownerSerial);
    }
    synchronized (this) {
      return nextBlessingSerial(ownerSerial);
    }
  }

  private int nextBlessingSerial(int ownerSerial) {
    int key = nextWaveSerial();
    if (key <= 0 || key >= 0x50000000 || key == ownerSerial || MONSTER_SERIALS.containsKey(key)
        || waveSerials.contains(key) || key == bossSerial()) {
      return 0;
    }
    return key;
  }

  public synchronized void observeBlessing(Database db, Session actor, Packet packet) {
    requireLiveRoomOwner(actor);
    if (db == combatDb && tower == null && !settlement.read().limitsCombat() && blessings != null) {
      blessings.observe(actor, packet);
    }
  }

  private void clearBlessings() {
    if (blessings != null) {
      blessings.clear();
    }
  }

  /** Only the owner's event loop can issue this command. Check the current room before touching its cast. */
  public boolean requestPracticeReset(Database db, Session actor) {
    if (!detached) {
      return resetAuthorizedPractice(db, actor);
    }
    synchronized (this) {
      return resetAuthorizedPractice(db, actor);
    }
  }

  private boolean resetAuthorizedPractice(Database db, Session actor) {
    if (actor == null || actor.stageRoom().combat() != this || actor.channel() == null
        || !actor.channel().isActive() || !actor.channel().eventLoop().inEventLoop()
        || db != combatDb || tower != null
        || settlement.read().limitsCombat() || formulas == null) {
      return false;
    }
    return casts.resetPracticeCooldowns(db, actor);
  }

  public synchronized void statusEffect(String source, Map<String, Double> deltas, long expires) {
    modifiers.put(source, deltas, expires);
  }

  private final org.jfzr.combat.ToughnessEngine toughness = new org.jfzr.combat.ToughnessEngine();

  public org.jfzr.combat.ToughnessEngine toughness() {
    return toughness;
  }

  private NpcCombatStatsResolver formulas;
  private DamageFormulaEngine damageEngine;
  private final Map<Long, org.jfzr.fairplay.FairPlayEnforcementEngine> integrity =
      new java.util.HashMap<>();
  private static final boolean CHECK_DAMAGE = Boolean.getBoolean("jfzr.p9.checkDamage");
  private org.jfzr.feature.SoloRaidDirector.Rule soloRaid;
  private long raidStarted;
  private String boundRun, boundStage;
  private int roleLevel, boundDifficulty;

  private record Opponent(String npcId, NpcCombatStatsResolver.Stats stats) {}

  private final Map<Integer, Opponent> opponents = new java.util.HashMap<>();
  private final Map<Integer, Integer> baseSerials = new java.util.HashMap<>();
  private int nextBaseSerial = Integer.getInteger("jfzr.baseNpcSerialStart", 900000);

  /** Repeated delivery in one sector is stable; a previous sector/run never regains its serials. */
  public int baseSerial(int popIndex) {
    if (!detached) {
      monsterHealth.requireOwner();
      return allocateBaseSerial(popIndex);
    }
    synchronized (this) {
      return allocateBaseSerial(popIndex);
    }
  }

  private int allocateBaseSerial(int popIndex) {
    if (popIndex < 0) {
      throw new IllegalArgumentException("negative PopInfo");
    }

    return baseSerials.computeIfAbsent(
        popIndex,
        ignored -> {
          if (nextBaseSerial < 1 || nextBaseSerial >= 0x50000000) {
            throw new IllegalStateException("Room serial range exhausted");
          }

          return nextBaseSerial++;
        });
  }

  /** Called from a validated stage-start or a locally generated first-play entry. */
  public void bindCombat(
      Database db,
      Path resources,
      Session clientSession,
      int stageLevel,
      int level,
      String difficulty) {
    requireLiveRoomOwner(clientSession);
    if (!detached && !hasTower()) {
      bindCombatOnWriter(db, resources, clientSession, stageLevel, level, difficulty);
      return;
    }
    synchronized (this) {
      bindCombatOnWriter(db, resources, clientSession, stageLevel, level, difficulty);
    }
  }

  private void bindCombatOnWriter(
      Database db,
      Path resources,
      Session clientSession,
      int stageLevel,
      int level,
      String difficulty) {
    roleLevel = Math.max(1, level);
    if (formulas != null
        && java.util.Objects.equals(boundRun, clientSession.dungeonRunId())
        && java.util.Objects.equals(boundStage, clientSession.currentStage())
        && boundDifficulty == clientSession.dungeonDifficulty()) {
      return;
    }

    if (physics.enabled()) {
      activePreload = org.jfzr.physics.StagePreloadCache.get(db);
    }

    combatDb = db;
    combatResources = resources;
    casts.reset();
    clearBlessings();
    blessings = new org.jfzr.combat.SkillBlessings(this, clientSession);
    modifiers.clear();
    geometry.reset();
    physics.clear();
    var balanceProfile = org.jfzr.balance.SingleplayerBalanceProfile.resolve(db.solo());
    toughness.configure(db, resources, tower != null ? "NORMAL" : difficulty, balanceProfile);
    geometry.useVerticalTravel(toughness.enabled());
    var data = FormulaTables.load(resources);
    formulas =
        new NpcCombatStatsResolver(
            db,
            data,
            tower != null ? tower.level() : stageLevel,
            tower != null ? "NORMAL" : difficulty,
            tower != null,
            balanceProfile);
    damageEngine = new DamageFormulaEngine(data, balanceProfile, Boolean.getBoolean("jfzr.p14.zenithDamage"));
    soloRaid =
        db.solo().enabled()
                && Boolean.getBoolean("jfzr.p9.raid")
                && tower == null
                && clientSession.currentStage() != null
            ? org.jfzr.feature.SoloRaidDirector.catalog(resources).get(clientSession.currentStage())
            : null;
    raidStarted = System.nanoTime();
    boundRun = clientSession.dungeonRunId();
    boundStage = clientSession.currentStage();
    boundDifficulty = clientSession.dungeonDifficulty();
    casts.bindPractice(db, resources, clientSession);
    opponents.clear();
    phaseStarted.clear();
  }

  private void bindSpawn(
      Session clientSession,
      int serial,
      String npc,
      byte[] scene,
      int hpOffset,
      int maxHpOffset,
      int levelOffset) {
    if (clientSession == null
        || clientSession.villageEntry()
        || formulas == null
        || clientSession.isTrialMentor(serial)
        || NpcClassifier.kindOf(npc) != NpcClassifier.Kind.HOSTILE) {
      return;
    }

    var found = formulas.get(npc);
    if (found.isEmpty()) {
      return;
    }
    // Untyped scenery is not a damageable target.
    var stats = found.get();
    if (stats.actor().stats().getOrDefault("Unhitable", 0d) > 0) {
      SECTOR_ALIVE.remove(serial);
    }

    if (tower != null) {
      var floor = tower.rule();
      var actor = stats.actor();
      var vals = new java.util.HashMap<>(actor.stats());
      vals.computeIfPresent("AttackPower", (bindSpawnKey, v) -> v * floor.attack());
      vals.put("DamageMinusRate", floor.reduction());
      double hp = stats.maxHp() * floor.hp();
      if (!Double.isFinite(hp) || hp > Long.MAX_VALUE) {
        throw new IllegalArgumentException("Tower HP overflow");
      }

      stats =
          new NpcCombatStatsResolver.Stats(
              Math.max(1, (long) hp),
              new DamageFormulaEngine.Actor(tower.level(), false, actor.rank(), vals));
    }
    if (soloRaid != null) {
      var currentActor = stats.actor();
      var tuned = new java.util.HashMap<>(currentActor.stats());
      tuned.computeIfPresent("AttackPower", (ignoredStatusKey, v) -> v * soloRaid.attackScale());
      stats =
          new NpcCombatStatsResolver.Stats(
              Math.max(1, Math.round(stats.maxHp() * soloRaid.hpScale())),
              new DamageFormulaEngine.Actor(
                  currentActor.level(), false, currentActor.rank(), tuned));
    }
    opponents.put(serial, new Opponent(npc, stats));
    toughness.register(serial, npc, stats);
    // ServerFrameCatalog explicitly excludes both spawn opcodes. sendRaw calls this on the
    // newly synthesized spawn body for THIS room, before encryption and delivery.
    var buffer = java.nio.ByteBuffer.wrap(scene).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    double remaining = monsterHp(serial);
    long shown =
        remaining < 0 ? stats.maxHp() : (long) Math.clamp(remaining, 0d, (double) stats.maxHp());
    buffer.putLong(hpOffset, shown);
    buffer.putLong(maxHpOffset, stats.maxHp());
    if (levelOffset >= 0) {
      buffer.putInt(levelOffset, stats.actor().level());
    }

    monsterHealth.setMaximum(serial, (double) stats.maxHp());
  }

  public StageCombatState() {
    this(StageWaveSerials.offline(), null);
  }

  public static StageCombatState detached(StageWaveSerials waveSerials) {
    return new StageCombatState(waveSerials, null);
  }

  public static StageCombatState live(StageWaveSerials waveSerials, Runnable requireOwner) {
    return new StageCombatState(waveSerials, java.util.Objects.requireNonNull(requireOwner));
  }

  private StageCombatState(StageWaveSerials waveSerials, Runnable requireOwner) {
    this.waveSerials = waveSerials;
    detached = requireOwner == null;
    detachedWaveReplies = detached ? new DetachedWaveReplies() : null;
    Runnable battleWriter = requireOwner;
    if (detached) {
      battleWriter = this::requireBattleMonitor;
    }
    monsterHealth = new StageMonsterHealth(battleWriter);
    settlement = new StageSettlementState(battleWriter);
  }

  private void requireBattleMonitor() {
    if (!Thread.holdsLock(this)) {
      throw new IllegalStateException("Detached room writes require the battle monitor");
    }
  }

  public int playerSerial() {
    if (!detached) {
      return playerSerial;
    }
    synchronized (this) {
      return playerSerial;
    }
  }

  public Map<Integer, String> monsterSerials() {
    if (!detached) {
      monsterHealth.requireOwner();
      return Map.copyOf(MONSTER_SERIALS);
    }
    synchronized (this) {
      return Map.copyOf(MONSTER_SERIALS);
    }
  }

  public void noteFrame(Session clientSession, int frameIndex, int opcode, byte[] frameBody) {
    if (frameBody == null || frameBody.length < 8) {
      return;
    }
    if (!detached && opcode == 7641) {
      monsterHealth.requireOwner();
      noteLocalPlayerIdentity(frameIndex, frameBody);
      return;
    }
    if (!detached) {
      if (opcode == 27988 || opcode == 63236) {
        requireLiveRoomOwner(clientSession);
        noteActorFrame(clientSession, frameIndex, opcode, frameBody);
      }
      return;
    }
    synchronized (this) {
      noteActorFrame(clientSession, frameIndex, opcode, frameBody);
    }
  }

  private void noteActorFrame(Session clientSession, int frameIndex, int opcode, byte[] frameBody) {
    switch (opcode) {
      case 7641:
        noteLocalPlayerIdentity(frameIndex, frameBody);
        break;
      case 27988:
        monsterHealth.requireOwner();
        noteNamedNpcFrame(clientSession, frameIndex, frameBody);
        break;
      case 63236:
        monsterHealth.requireOwner();
        noteBaseMonsterFrame(clientSession, frameIndex, frameBody);
        break;
    }
  }

  private void noteLocalPlayerIdentity(int frameIndex, byte[] frameBody) {
    int localPlayerSerial = readU32(frameBody, 4);
    if (localPlayerSerial != 0 && localPlayerSerial != playerSerial) {
      playerSerial = localPlayerSerial;
      if (detachedWaveReplies != null) {
        detachedWaveReplies.owner = localPlayerSerial;
      }
      log.info("[combat] ★身份帧(0x1DD9 帧{}) 采到本机玩家 Serial={}", frameIndex, localPlayerSerial);
    }
  }

  private void noteNamedNpcFrame(Session clientSession, int frameIndex, byte[] frameBody) {
    int npcOffset = skipFourWstr(frameBody);
    if (!(npcOffset >= 0 && npcOffset + 72 <= frameBody.length)) {
      log.warn(
          "[combat] 0x6D54 \u5e03\u5c40\u5f02\u5e38 len={}\uff0c\u8df3\u8fc7\u91c7\u96c6",
          frameBody.length);
      return;
    }
    int currentNpcSerial = readU32(frameBody, npcOffset);
    int ownerSerial = readU32(frameBody, npcOffset + 12);
    if (currentNpcSerial == 0) {
      return;
    }
    String previousFrame = MONSTER_SERIALS.put(currentNpcSerial, "frame#" + frameIndex);
    if (clientSession != null) {
      clientSession.questNpc(currentNpcSerial, npcIdOf(frameBody));
    }

    registerAlive(currentNpcSerial, npcIdOf(frameBody));
    if (clientSession == null
        && npcIdOf(frameBody) != null
        && npcIdOf(frameBody).startsWith("GoblinFrontier")) {
      setBossSerial(currentNpcSerial);
    }

    if (clientSession != null) {
      geometry.npc(
          currentNpcSerial,
          new org.jfzr.combat.EncounterGeometry.Pose(
              readF32(frameBody, npcOffset + 52),
              readF32(frameBody, npcOffset + 56),
              readF32(frameBody, npcOffset + 60),
              readF32(frameBody, npcOffset + 68)));
    }

    bindSpawn(
        clientSession,
        currentNpcSerial,
        npcIdOf(frameBody),
        frameBody,
        npcOffset + 16,
        npcOffset + 28,
        npcOffset + 44);
    noteNamedNpcHealth(
        clientSession,
        frameIndex,
        frameBody,
        npcOffset,
        currentNpcSerial,
        ownerSerial,
        previousFrame);
  }

  private void noteNamedNpcHealth(
      Session clientSession,
      int frameIndex,
      byte[] frameBody,
      int npcOffset,
      int currentNpcSerial,
      int ownerSerial,
      String previousFrame) {
    double[] observedHealth = null;
    long spawnMaxHp = readU64(frameBody, npcOffset + 28);
    long spawnCurrentHp = readU64(frameBody, npcOffset + 16);
    if (spawnMaxHp > 0L) {
      observedHealth = new double[] {(double) spawnCurrentHp, (double) spawnMaxHp};
    }

    if (observedHealth == null && clientSession == null) {
      observedHealth = npcHp(npcIdOf(frameBody));
    }
    // isolated, table-less legacy probe
    if (observedHealth != null) {
      monsterHealth.setMaximum(currentNpcSerial, observedHealth[1]);
      log.info(
          "[combat] 采集到波次/具名 NPC Serial={} npc={} 类型={} Hp={} MaxHp={} owner={}"
              + " pos=({},{}) (0x6D54 帧{})",
          new Object[] {
            currentNpcSerial,
            npcIdOf(frameBody),
            NpcClassifier.kindOf(npcIdOf(frameBody)),
            observedHealth[0],
            observedHealth[1],
            ownerSerial,
            readF32(frameBody, npcOffset + 52),
            readF32(frameBody, npcOffset + 56),
            frameIndex
          });
    } else if (previousFrame == null) {
      log.info(
          "[combat] 采集到波次/具名 NPC Serial={} npc={}（没有已核实的最大血量）owner={} (0x6D54 帧{})",
          new Object[] {currentNpcSerial, npcIdOf(frameBody), ownerSerial, frameIndex});
    }
  }

  private void noteBaseMonsterFrame(Session clientSession, int frameIndex, byte[] frameBody) {
    int spawnSerial = readU32(frameBody, 4);
    if (spawnSerial != 0) {
      long baseMaxHp = readU64(frameBody, 20);
      long baseCurrentHp = readU64(frameBody, 28);
      int regionIndex = readU32(frameBody, 0);
      SERIAL_REGIDX.put(spawnSerial, regionIndex);
      String npcIdentity =
          clientSession == null
              ? baseNpc(sectorOf(clientSession), regionIndex)
              : clientSession.questNpcId(spawnSerial);
      String previousBinding = MONSTER_SERIALS.put(spawnSerial, "frame#" + frameIndex);
      if (clientSession == null || !clientSession.isTrialMentor(spawnSerial)) {
        registerAlive(spawnSerial, npcIdentity);
      }

      if (clientSession != null) {
        geometry.base(combatDb, clientSession, spawnSerial, regionIndex);
      }

      bindSpawn(clientSession, spawnSerial, npcIdentity, frameBody, 28, 20, -1);
      baseMaxHp = readU64(frameBody, 20);
      baseCurrentHp = readU64(frameBody, 28);
      if (baseMaxHp > 0L) {
        monsterHealth.setMaximum(spawnSerial, (double) baseMaxHp);
      }

      if (previousBinding == null) {
        log.info(
            "[combat] 采集到怪物 Serial={} Hp={} MaxHp={} regIdx={} npc={} 类型={} (0xF704 帧{})",
            new Object[] {
              spawnSerial,
              baseCurrentHp,
              baseMaxHp,
              regionIndex,
              npcIdentity,
              NpcClassifier.kindOf(npcIdentity),
              frameIndex
            });
      }
    }
  }

  private void registerAlive(int serial, String npcId) {
    if (DESTROYED.containsKey(serial) || SECTOR_CLASSIFIED.containsKey(serial)) {
      return;
    }

    var kind = NpcClassifier.kindOf(npcId);
    if (kind == NpcClassifier.Kind.UNKNOWN) {
      PENDING_ALIVE.put(serial, npcId == null ? "" : npcId);
      return;
    }

    if (classifySpawn(serial, kind)) {
      log.info("[combat] 首次分类 serial={} npc={} 类型={}", serial, npcId, kind);
    }
  }

  // Current live owner lane or detached battle monitor; reannouncements retain their serial.
  private boolean classifySpawn(int serial, NpcClassifier.Kind kind) {
    PENDING_ALIVE.remove(serial);
    if (SECTOR_CLASSIFIED.putIfAbsent(serial, kind) != null) {
      return false;
    }

    SECTOR_KIND_COUNT.merge(kind.name(), 1, Integer::sum);
    if (kind == NpcClassifier.Kind.HOSTILE && !DESTROYED.containsKey(serial)) {
      SECTOR_ALIVE.put(serial, Boolean.TRUE);
    }

    return true;
  }

  public int flushPendingAlive(Session clientSession) {
    if (!detached) {
      requireLiveRoomOwner(clientSession);
      return classifyPending(clientSession);
    }
    synchronized (this) {
      return classifyPending(clientSession);
    }
  }

  private int classifyPending(Session clientSession) {
    int registered = 0;
    for (int serial : List.copyOf(PENDING_ALIVE.keySet())) {
      var kind = NpcClassifier.kindOf(npcForSerial(clientSession, serial));
      if (kind != NpcClassifier.Kind.UNKNOWN && classifySpawn(serial, kind)) {
        registered++;
      }
    }

    if (registered > 0) {
      log.info("[combat] ★已回填 {} 只待判怪的分类（敌对存活={}）", registered, SECTOR_ALIVE.size());
    }

    return registered;
  }

  private String npcForSerial(Session clientSession, int inputNpcSerial) {
    if (clientSession != null) {
      return clientSession.questNpcId(inputNpcSerial);
    } else {
      Integer regionIndex = SERIAL_REGIDX.get(inputNpcSerial);
      return regionIndex != null ? baseNpc(sectorOf(clientSession), regionIndex) : null;
    }
  }

  public record EntryActor(String npcId, NpcClassifier.Kind kind, boolean alive, boolean destroyed) {}

  public record EntryRoster(long generation, Map<Integer, EntryActor> actors) {
    public EntryRoster {
      actors = Map.copyOf(actors);
    }
  }

  /** Capture registered actors on their only writer lane, never from planned frames. */
  public EntryRoster captureEntryRoster(Session session, long generation) {
    requireLiveRoomOwner(session);
    if (detached || generation != sectorEntryGeneration) {
      return null;
    }
    var actors = new java.util.HashMap<Integer, EntryActor>();
    for (int serial : MONSTER_SERIALS.keySet()) {
      var kind = SECTOR_CLASSIFIED.getOrDefault(serial, NpcClassifier.Kind.UNKNOWN);
      actors.put(serial, new EntryActor(session.questNpcId(serial), kind,
          SECTOR_ALIVE.containsKey(serial), DESTROYED.containsKey(serial)));
    }
    return new EntryRoster(generation, actors);
  }

  public Map<String, Integer> sectorKindCount() {
    if (!detached) {
      monsterHealth.requireOwner();
      return Map.copyOf(SECTOR_KIND_COUNT);
    }
    synchronized (this) {
      return Map.copyOf(SECTOR_KIND_COUNT);
    }
  }

  public int sectorClassified() {
    if (!detached) {
      monsterHealth.requireOwner();
      return SECTOR_CLASSIFIED.size();
    }
    synchronized (this) {
      return SECTOR_CLASSIFIED.size();
    }
  }

  public synchronized void observeStage(org.jfzr.world.stage.StageObservation.Row row) {
    monsterHealth.requireOwner();
    geometry.inspectPosition(row);
    int count = SECTOR_ALIVE.size();
    row.total(count);
    if (count > 128) {
      return;
    }
    for (int serial : SECTOR_ALIVE.keySet()) {
      row.select(serial);
    }
    for (int slot = 0; slot < org.jfzr.world.stage.StageObservation.SLOTS; slot++) {
      int serial = row.serial(slot);
      if (serial == 0) {
        break;
      }
      row.values(slot, monsterHealth.maximum(serial), monsterHealth.remaining(serial),
          toughness.observedGauge(serial));
    }
  }

  public int sectorAliveCount() {
    if (!detached) {
      monsterHealth.requireOwner();
      return SECTOR_ALIVE.size();
    }
    synchronized (this) {
      return SECTOR_ALIVE.size();
    }
  }

  private org.jfzr.world.stage.StageObjectPermit retiringScriptedActor;

  /** 仅清理已到期的非战斗脚本对象；不置死亡标志、不产生任务、击杀、掉落、开门或结算回调。 */
  public boolean retireScriptedActor(Session owner, org.jfzr.world.stage.StageObjectPermit permit) {
    if (!detached) {
      if (owner == null || owner.channel() == null || !owner.channel().eventLoop().inEventLoop()
          || owner.stageRoom().combat() != this) {
        return false;
      }
      monsterHealth.requireOwner();
      return retireOnWriter(owner, permit);
    }
    synchronized (this) {
      return retireOnWriter(owner, permit);
    }
  }

  private boolean retireOnWriter(Session owner, org.jfzr.world.stage.StageObjectPermit permit) {
    if (owner == null || permit == null || owner.stageRoom().combat() != this || formulas == null
        || boundRun == null || !boundRun.equals(owner.dungeonRunId()) || owner.playerSerial() != playerSerial
        || !java.util.Objects.equals(boundStage, owner.currentStage())
        || boundDifficulty != owner.dungeonDifficulty() || !permit.authorizes(owner)) {
      return false;
    }
    monsterHealth.requireOwner();
    int serial = permit.serial();
    if (serial == playerSerial || serial == settlement.read().bossSerial() || owner.isTrialMentor(serial)
        || !permit.npc().equals(owner.questNpcId(serial)) || DESTROYED.containsKey(serial)
        || opponents.containsKey(serial) || SECTOR_ALIVE.containsKey(serial) || PENDING_ALIVE.containsKey(serial)
        || !MONSTER_SERIALS.containsKey(serial) || !unlinkScriptedActor(owner, permit)) {
      return false;
    }
    MONSTER_SERIALS.remove(serial);
    SERIAL_REGIDX.remove(serial);
    monsterHealth.retire(serial);
    toughness.remove(serial);
    physics.remove(serial);
    return true;
  }

  private boolean unlinkScriptedActor(Session owner, org.jfzr.world.stage.StageObjectPermit permit) {
    if (retiringScriptedActor != null) {
      return false;
    }
    retiringScriptedActor = permit;
    try {
      return owner.expireScriptObject(permit);
    } finally {
      retiringScriptedActor = null;
    }
  }

  /** Session consumes only a checked, synchronous retirement, never a bare timer token. */
  public boolean consumeScriptedRetirement(Session owner, org.jfzr.world.stage.StageObjectPermit permit) {
    if (permit == null || owner == null || owner.channel() == null || !owner.channel().eventLoop().inEventLoop()
        || owner.stageRoom().combat() != this) {
      return false;
    }
    monsterHealth.requireOwner();
    if (retiringScriptedActor != permit) {
      return false;
    }
    retiringScriptedActor = null;
    return true;
  }

  /** 同一场景中独立序号的零血死亡；不消耗任务、经验或掉落队列，不接收视觉销毁代替死亡。 */
  public Map<String, Integer> defeatedWaveNpcCounts(Session clientSession) {
    if (!detached) {
      requireLiveRoomOwner(clientSession);
      return readDefeatedWaveNpcCounts(clientSession);
    }
    synchronized (this) {
      return readDefeatedWaveNpcCounts(clientSession);
    }
  }

  private Map<String, Integer> readDefeatedWaveNpcCounts(Session clientSession) {
    if (clientSession == null || clientSession.stageRoom().combat() != this || formulas == null
        || boundRun == null || !boundRun.equals(clientSession.dungeonRunId())
        || !java.util.Objects.equals(boundStage, clientSession.currentStage())
        || boundDifficulty != clientSession.dungeonDifficulty()) {
      return Map.of();
    }
    var counts = new java.util.HashMap<String, Integer>();
    for (var serial : DESTROYED.keySet()) {
      if (MONSTER_SERIALS.containsKey(serial) && monsterHp(serial) == 0d) {
        String npc = clientSession.questNpcId(serial);
        if (npc != null && !npc.isBlank()) {
          counts.merge(npc, 1, Integer::sum);
        }
      }
    }
    return Map.copyOf(counts);
  }

  public int pendingAliveCount() {
    if (!detached) {
      monsterHealth.requireOwner();
      return PENDING_ALIVE.size();
    }
    synchronized (this) {
      return PENDING_ALIVE.size();
    }
  }

  private static String baseNpc(String inputNpcId, int inputSerial) {
    if (inputNpcId != null && inputSerial >= 0) {
      List entries = NpcClassifier.basePopInfos(inputNpcId);
      return inputSerial < entries.size() ? (String) entries.get(inputSerial) : null;
    } else {
      return null;
    }
  }

  private static int skipFourWstr(byte[] payload) {
    int offset = 0;

    for (int fieldIndex = 0; fieldIndex < 4; fieldIndex++) {
      if (offset + 2 > payload.length) {
        return -1;
      }

      int utf16Length = payload[offset] & 255 | (payload[offset + 1] & 255) << 8;
      if (utf16Length < 0 || offset + 2 + utf16Length * 2 > payload.length) {
        return -1;
      }

      offset += 2 + utf16Length * 2;
    }

    return offset;
  }

  private static String npcIdOf(byte[] payload) {
    if (payload != null && payload.length >= 2) {
      int nameLength = payload[0] & 255 | (payload[1] & 255) << 8;
      return nameLength > 0 && 2 + nameLength * 2 <= payload.length
          ? new String(payload, 2, nameLength * 2, StandardCharsets.UTF_16LE).replace("\u0000", "")
          : "";
    } else {
      return "";
    }
  }

  private static float readF32(byte[] payload, int offset) {
    return Float.intBitsToFloat(readU32(payload, offset));
  }

  public static double[] npcHp(String inputNpcId) {
    long hpOf = WaveSpawner.hpOf(inputNpcId);
    if (hpOf <= 0L) {
      return null;
    }

    return new double[] {(double) hpOf, (double) hpOf};
  }

  public synchronized int onHitReport(
      Session clientSession, byte[] payload, BiConsumer<Integer, byte[]> sendPacket) {
    if (!ENABLED) {
      log.info(
          "[combat] 0xA6B8"
              + " \u547d\u4e2d\u4e0a\u62a5\uff08\u6218\u6597\u5e94\u7b54\u5df2\u5173\u95ed\uff09len={}",
          payload == null ? 0 : payload.length);
      return 0;
    }
    if (payload == null || payload.length < 12) {
      log.info(
          "[combat] 0xA6B8 len={} \u8fc7\u77ed\uff0c\u5ffd\u7565",
          payload == null ? 0 : payload.length);
      return 0;
    }
    int reportId = readU32(payload, 0);
    if (reportId != 960267203) {
      log.info(
          "[combat] 0xA6B8 \u9b54\u6570=0x{} \u2260 0x{} \u21d2 \u53ea\u8bb0\u5f55",
          Integer.toHexString(reportId),
          Integer.toHexString(960267203));
      return 0;
    }
    int claimedHits = readU32(payload, 4);
    int availableHits = (payload.length - 8 - 3) / 109;
    int hitCount = Math.min(claimedHits, Math.max(0, availableHits));
    log.info(
        "[combat] \u26050xA6B8 RequestProjectileHit count={} \u53ef\u89e3\u6790={} len={}",
        new Object[] {claimedHits, hitCount, payload.length});
    monsterHealth.requireOwner();
    int appliedHits = 0;

    for (int hitIndex = 0; hitIndex < hitCount; hitIndex++) {
      if (applyProjectileContact(clientSession, payload, 8 + hitIndex * 109, sendPacket)) {
        appliedHits++;
      }
    }
    return appliedHits;
  }

  private boolean applyProjectileContact(
      Session clientSession,
      byte[] payload,
      int hitOffset,
      BiConsumer<Integer, byte[]> sendPacket) {
    int targetSerial = readU32(payload, hitOffset + 8);
    int attackerSerial = readU32(payload, hitOffset + 12);
    // Projectiles can request a contact, never choose the damage, critical or back-attack
    // bonus.
    if (clientSession == null
        || clientSession.villageEntry()
        || damageEngine == null
        || targetSerial == attackerSerial) {
      return false;
    }

    boolean fromPlayer = attackerSerial == clientSession.playerSerial(),
        toPlayer = targetSerial == clientSession.playerSerial();
    if (fromPlayer == toPlayer) {
      return false;
    }

    int npcSerial = fromPlayer ? targetSerial : attackerSerial;
    var opponent = opponents.get(npcSerial);
    if (opponent == null
        || DESTROYED.containsKey(npcSerial)
        || monsterHp(npcSerial) == 0
        || clientSession.combatPlayerHp() == 0) {
      return false;
    }

    var npc = opponent.stats();
    if (!fromPlayer && npc.actor().stats().getOrDefault("AttackPower", 0d) <= 0) {
      return false;
    }

    long now = System.nanoTime();
    var stats = modifiers.apply(panel(clientSession, now), now);
    if (!Double.isFinite(stats.getOrDefault("AttackPower", 0d))
        || stats.getOrDefault("AttackPower", 0d) <= 0) {
      return false;
    }

    var player = new DamageFormulaEngine.Actor(roleLevel, true, "PLAYER", stats);
    var rng = ThreadLocalRandom.current();
    var target = fromPlayer ? npc.actor() : player;
    if (!damageEngine.canContact(
        target.stats().getOrDefault("Unhitable", 0d) > 0 ? "UNHITABLE" : "",
        target.stats().getOrDefault("Airborne", 0d) > 0 ? "AIR" : "STAND",
        "",
        "ALL",
        "")) {
      return false;
    }

    return applyValidatedProjectileContact(
        clientSession,
        sendPacket,
        targetSerial,
        attackerSerial,
        fromPlayer,
        npcSerial,
        npc,
        player,
        target,
        rng,
        now);
  }

  private boolean applyValidatedProjectileContact(
      Session clientSession,
      BiConsumer<Integer, byte[]> sendPacket,
      int targetSerial,
      int attackerSerial,
      boolean fromPlayer,
      int npcSerial,
      NpcCombatStatsResolver.Stats npc,
      DamageFormulaEngine.Actor player,
      DamageFormulaEngine.Actor target,
      ThreadLocalRandom rng,
      long now) {
    var skill = fromPlayer ? casts.take(now) : null;
    boolean back = fromPlayer && geometry.behind(npcSerial, now);
    var attack = projectileAttack(npcSerial, npc, skill, back, now);
    double authoritativeDamage =
        damageEngine
            .roll(
                fromPlayer ? player : npc.actor(),
                fromPlayer ? npc.actor() : player,
                attack,
                rng.nextDouble(),
                rng.nextDouble())
            .amount();
    // 新公式已把破韧并入战术区，绝不再乘一次老脆弱系数。
    double adjustment = 1;
    if (fromPlayer && !damageEngine.usesZenith()) {
      adjustment = toughness.multiplier(npcSerial, now);
    }
    if (fromPlayer) {
      authoritativeDamage *= adjustment;
    }

    if (fromPlayer && soloRaid != null && "BOSS".equals(npc.actor().rank())) {
      double ratio = monsterHp(npcSerial) / (double) npc.maxHp();
      double bonus =
          soloRaid.phaseSupport(
              Math.clamp(ratio, 0, 1),
              Math.max(0, System.nanoTime() - raidStarted) / 1_000_000_000L);
      authoritativeDamage *= bonus;
      adjustment *= bonus;
    }
    if (!projectileDamageAllowed(
        clientSession,
        fromPlayer ? player : npc.actor(),
        target,
        attack,
        adjustment,
        authoritativeDamage)) {
      return false;
    }
    return finishProjectileContact(
        clientSession,
        sendPacket,
        targetSerial,
        attackerSerial,
        fromPlayer,
        npcSerial,
        skill,
        back,
        now,
        authoritativeDamage);
  }

  private DamageFormulaEngine.Attack projectileAttack(
      int npcSerial,
      NpcCombatStatsResolver.Stats npc,
      org.jfzr.combat.SkillCast.Contact skill,
      boolean back,
      long now) {
    return new DamageFormulaEngine.Attack(
        skill == null ? 1 : skill.rate(),
        back,
        false,
        skill == null ? "" : skill.element(),
        skill == null ? "" : skill.physical(),
        toughness.armored(npcSerial, now, npc.actor().stats().getOrDefault("SuperArmor", 0d) > 0),
        npc.actor().stats().getOrDefault("CounterWindow", 0d) > 0,
        false,
        damageEngine.usesZenith() && isBroken(npcSerial, now));
  }

  private boolean isBroken(int npcSerial, long now) {
    var gauge = toughness.snapshot(npcSerial, now);
    return gauge != null && gauge.broken();
  }

  private boolean projectileDamageAllowed(
      Session clientSession,
      DamageFormulaEngine.Actor attacker,
      DamageFormulaEngine.Actor target,
      DamageFormulaEngine.Attack attack,
      double adjustment,
      double authoritativeDamage) {
    if (!CHECK_DAMAGE || combatDb == null || clientSession.characterId() <= 0) {
      return true;
    }
    var ceiling =
        org.jfzr.fairplay.CombatConsistencyValidator.ceiling(
            damageEngine, attacker, target, attack, adjustment);
    var event = org.jfzr.fairplay.CombatConsistencyValidator.damage(authoritativeDamage, ceiling);
    if (!event.allowedEvent()) {
      long owner = clientSession.characterId();
      var policy =
          new org.jfzr.fairplay.FairPlayEnforcementEngine.Policy(
              org.jfzr.admin.ServerTuning.factor(combatDb, "observe"),
              org.jfzr.admin.ServerTuning.factor(combatDb, "correct"),
              org.jfzr.admin.ServerTuning.factor(combatDb, "quarantine"),
              org.jfzr.admin.ServerTuning.factor(combatDb, "suspend"),
              30000);
      var scorer =
          integrity.computeIfAbsent(
              owner, unused -> new org.jfzr.fairplay.FairPlayEnforcementEngine(policy));
      scorer.configure(policy);
      var decision = scorer.assess(owner, Math.max(0, System.nanoTime() / 1_000_000L), event);
      boolean enforce =
          Boolean.getBoolean("jfzr.p9.fairplayEnforce")
              && org.jfzr.admin.ServerTuning.factor(combatDb, "enforce") >= 0.5;
      try {
        long banId =
            org.jfzr.fairplay.FairPlayBanStore.enforceDecision(
                combatDb, null, decision, clientSession.account(), "", enforce);
        if (banId > 0 && clientSession.channel() != null) {
          clientSession.channel().close();
        }

      } catch (Exception ignored) {
        org.jfzr.fairplay.SessionObservations.add(combatDb, decision);
      }
      return false;
    }
    return true;
  }

  private boolean finishProjectileContact(
      Session clientSession,
      BiConsumer<Integer, byte[]> sendPacket,
      int targetSerial,
      int attackerSerial,
      boolean fromPlayer,
      int npcSerial,
      org.jfzr.combat.SkillCast.Contact skill,
      boolean back,
      long now,
      double authoritativeDamage) {
    double hpBefore = clientSession.combatPlayerHp();
    double remainingHealth =
        damageTarget(clientSession, targetSerial, attackerSerial, authoritativeDamage);
    if (!(remainingHealth < 0.0)) {
      if (fromPlayer) {
        toughness.accepted(npcSerial, skill, authoritativeDamage, back, now);
      }

      if (fromPlayer && remainingHealth == 0) {
        toughness.remove(npcSerial);
      }

      byte[] healthReply =
          buildChangeHpResult(targetSerial, remainingHealth, true, SHOW_UI, attackerSerial);
      sendPacket.accept(59254, healthReply);
      org.jfzr.practice.zenith.PracticeContacts.delivered(
          clientSession, fromPlayer, skill, now, authoritativeDamage, remainingHealth);
      if (targetSerial == clientSession.playerSerial() && hpBefore != 0 && remainingHealth == 0.0) {
        sendPacket.accept(ReviveCodec.PLAYER_DEAD, ReviveCodec.dead(targetSerial));
      }

      return true;
    }
    return false;
  }

  public synchronized int onPlayerStatusDelta(
      Session clientSession, String reason, BiConsumer<Integer, byte[]> sendPacket) {
    log.info("[combat] {} 上报（状态变化，非受击）⇒ 不扣血、不下发", reason);
    return 0;
  }

  /** Remaining HP is scoped to the currently loaded sector, not to the login session. */
  public double monsterHp(int serial) {
    if (!detached) {
      return monsterHealth.remaining(serial);
    }
    synchronized (this) {
      return monsterHealth.remaining(serial);
    }
  }

  public void monsterHp(int serial, double hp) {
    if (!detached) {
      monsterHealth.setRemaining(serial, hp);
      return;
    }
    synchronized (this) {
      monsterHealth.setRemaining(serial, hp);
    }
  }

  public void clearMonsterHp() {
    if (!detached) {
      monsterHealth.clearRemaining();
      return;
    }
    synchronized (this) {
      monsterHealth.clearRemaining();
    }
  }

  public double monsterMaxHp(int serial) {
    if (!detached) {
      return monsterHealth.maximum(serial);
    }
    synchronized (this) {
      return monsterHealth.maximum(serial);
    }
  }

  private double damageTarget(
      Session clientSession, int targetSerial, int attackerSerial, double inputDamage) {
    if (targetSerial == 0 || !Double.isFinite(inputDamage) || inputDamage <= 0) {
      return -1.0;
    } else if (!clientSession.isTrialMentor(targetSerial)
        && (!clientSession.isTrialMentor(attackerSerial)
            || clientSession.questNpcId(targetSerial) != null)) {
      if (targetSerial == clientSession.playerSerial()) {
        double playerHealth = clientSession.combatPlayerHp();
        double maximumHealth = clientSession.actorStatusValues().getOrDefault("MaxHp", 0.0);
        if (Double.isFinite(maximumHealth) && !(maximumHealth <= 0.0)) {
          if (playerHealth < 0.0) {
            playerHealth = maximumHealth;
          }

          playerHealth = Math.min(playerHealth, maximumHealth);
          double previousHp = playerHealth;
          playerHealth = Math.max(0.0, playerHealth - inputDamage);
          if (previousHp > playerHealth) {
            clientSession.stageRoom().metrics().hitTaken(playerHealth == 0.0);
          }

          clientSession.combatPlayerHp(playerHealth);
          if (playerHealth == 0) {
            clearBlessings();
          }
          log.info(
              "[combat] ★★★下发 0xE776 ChangeHpResult target={} Hp={} ← 玩家被 {} 命中",
              new Object[] {targetSerial, playerHealth, attackerSerial});
          return playerHealth;
        } else {
          log.warn("[combat] Player HP pending authoritative MaxHp serial={}", targetSerial);
          return -1.0;
        }
      } else {
        double monsterHealth = monsterHp(targetSerial);
        if (monsterHealth < 0.0) {
          monsterHealth = monsterMaxHp(targetSerial);
        }

        if (monsterHealth <= 0.0) {
          log.info("[combat] target={} 血量已为 0，忽略本次命中（不重复下发）", targetSerial);
          return -1.0;
        } else {
          double remainingHealth = Math.max(0.0, monsterHealth - inputDamage);
          monsterHp(targetSerial, remainingHealth);
          String targetDescription =
              MONSTER_SERIALS.containsKey(targetSerial)
                  ? "\u602a\u7269"
                  : "\u672a\u91c7\u96c6 Serial\uff08\u6309\u602a\u7269\u515c\u5e95\uff09";
          log.info(
              "[combat] ★★★下发 0xE776 ChangeHpResult target={} Hp={} ({}) 上限={} 伤害={} ← {} 被 {} 命中",
              new Object[] {
                targetSerial,
                remainingHealth,
                monsterHealth + "\u2192" + remainingHealth,
                monsterMaxHp(targetSerial),
                (long) inputDamage,
                targetDescription,
                attackerSerial
              });
          if (remainingHealth <= 0.0
              && onMonsterDeath(clientSession, targetSerial)
              && !isBossSector(clientSession)) {
            clientSession.monsterDeathOpenedDoor(true);
          }

          return remainingHealth;
        }
      }
    } else {
      return -1.0;
    }
  }

  public static byte[] buildChangeHpResult(
      int actorSerial, double health, boolean updateFlag, boolean showUi, int sourceSerial) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) actorSerial & 4294967295L);
    if (HP_AS_INT) {
      // Integer clients must not see a death before the authoritative HP/death transition.
      packetWriter.u64(health > 0.0 ? Math.max(1L, (long) health) : 0L);
    } else {
      packetWriter.f64(health);
    }

    packetWriter.u8(updateFlag ? 1 : 0);
    packetWriter.u8(showUi ? 1 : 0);
    packetWriter.u32((long) sourceSerial & 4294967295L);
    if (sourceSerial != 0) {
      packetWriter.u32(CHANGE_HP_INFO_HASH < 0L ? 0L : CHANGE_HP_INFO_HASH);
    }

    return packetWriter.toByteArray();
  }

  private static long readU64(byte[] payload, int offset) {
    if (payload != null && offset + 8 <= payload.length) {
      long decodedValue = 0L;

      for (int byteIndex = 7; byteIndex >= 0; byteIndex--) {
        decodedValue = decodedValue << 8 | (long) payload[offset + byteIndex] & 255L;
      }

      return decodedValue;
    } else {
      return 0L;
    }
  }

  public static int readU32Static(byte[] payload, int offset) {
    return readU32(payload, offset);
  }

  public static int readI32(byte[] payload, int offset) {
    return payload != null && offset + 4 <= payload.length
        ? payload[offset] & 0xFF
            | (payload[offset + 1] & 0xFF) << 8
            | (payload[offset + 2] & 0xFF) << 16
            | payload[offset + 3] << 24
        : 0;
  }

  private static int readU32(byte[] payload, int offset) {
    return payload != null && offset + 4 <= payload.length
        ? payload[offset] & 0xFF
            | (payload[offset + 1] & 0xFF) << 8
            | (payload[offset + 2] & 0xFF) << 16
            | (payload[offset + 3] & 0xFF) << 24
        : 0;
  }

  private int readU32FromBody(Session clientSession) {
    return playerSerial;
  }

  public static byte[] buildDestroyActorsFrame(int... actorSerials) {
    int actorCount = actorSerials == null ? 0 : actorSerials.length;
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u16(9281);
    packetWriter.u16(14652);
    packetWriter.u32((long) actorCount);

    for (int actorIndex = 0; actorIndex < actorCount; actorIndex++) {
      packetWriter.u32((long) actorSerials[actorIndex] & 4294967295L);
    }

    packetWriter.u16(25058);
    packetWriter.u16(14652);
    packetWriter.u32(0L);
    packetWriter.u8(0).u8(0).u8(0);
    return packetWriter.toByteArray();
  }

  public int[] aliveSerials() {
    if (!detached) {
      monsterHealth.requireOwner();
      return readAliveSerials();
    }
    synchronized (this) {
      return readAliveSerials();
    }
  }

  private int[] readAliveSerials() {
    if (SECTOR_ALIVE.isEmpty()) {
      return new int[0];
    } else {
      int[] actorSerials = new int[SECTOR_ALIVE.size()];
      int writeIndex = 0;

      for (Integer aliveSerial : SECTOR_ALIVE.keySet()) {
        actorSerials[writeIndex++] = aliveSerial;
      }

      return actorSerials;
    }
  }

  public void markDestroyed(int[] actorSerials) {
    if (!detached) {
      monsterHealth.requireOwner();
      markVisualCleanup(actorSerials);
      return;
    }
    synchronized (this) {
      markVisualCleanup(actorSerials);
    }
  }

  private void markVisualCleanup(int[] actorSerials) {
    if (actorSerials != null) {
      for (int actorSerial : actorSerials) {
        SECTOR_ALIVE.remove(actorSerial);
        DESTROYED.put(actorSerial, Boolean.TRUE);
      }
    }
  }

  public static byte[] buildDestroyActorsReply(byte[] payload) {
    if (payload != null && payload.length >= 12) {
      int declaredCount = readU32(payload, 4);
      int serialCount = (payload.length - 8 - 8 - 3) / 4;
      int destroyedCount = Math.min(declaredCount, Math.max(0, serialCount));
      PacketWriter packetWriter = new PacketWriter();
      packetWriter.u16(9281);
      packetWriter.u16(14652);
      packetWriter.u32((long) destroyedCount);
      StringBuilder destroyedSerials = new StringBuilder();

      for (int actorIndex = 0; actorIndex < destroyedCount; actorIndex++) {
        int destroyedSerial = readU32(payload, 8 + actorIndex * 4);
        packetWriter.u32((long) destroyedSerial & 4294967295L);
        if (actorIndex > 0) {
          destroyedSerials.append(',');
        }

        destroyedSerials.append(destroyedSerial);
      }

      packetWriter.u16(25058);
      packetWriter.u16(14652);
      packetWriter.u32(0L);
      log.info(
          "[combat] ★0x8C56 DestroyActors count={} serials=[{}] ⇒ 回 0xF7C0 确认（带字段标签）",
          destroyedCount,
          destroyedSerials);
      return packetWriter.toByteArray();
    } else {
      return null;
    }
  }

  public static byte[] buildDestroyActorsReply(byte[] payload, int[] actorSerials) {
    byte[] destroyActorsReply = buildDestroyActorsReply(payload);
    if (destroyActorsReply != null && actorSerials != null && actorSerials.length != 0) {
      int u32 = readU32(destroyActorsReply, 4);
      LinkedHashSet members = new LinkedHashSet();

      for (int writeIndex = 0; writeIndex < u32; writeIndex++) {
        members.add(Integer.valueOf(readU32(destroyActorsReply, 8 + writeIndex * 4)));
      }

      for (int actorSerial : actorSerials) {
        members.add(Integer.valueOf(actorSerial));
      }

      if (members.size() == u32) {
        return destroyActorsReply;
      } else {
        PacketWriter packetWriter = new PacketWriter();
        packetWriter.u16(9281);
        packetWriter.u16(14652);
        packetWriter.u32((long) members.size());
        StringBuilder destroyedNames = new StringBuilder();

        for (Integer actorSerial : (java.lang.Iterable<Integer>) (java.lang.Iterable<?>) (members)) {
          packetWriter.u32((long) actorSerial.intValue() & 4294967295L);
          if (destroyedNames.length() > 0) {
            destroyedNames.append(',');
          }

          destroyedNames.append(actorSerial);
        }

        packetWriter.u16(25058);
        packetWriter.u16(14652);
        packetWriter.u32(0L);
        log.info("[combat] ★0xF7C0 应答并入剩余小怪 ⇒ 合计销毁 {} 只：[{}]", members.size(), destroyedNames);
        return packetWriter.toByteArray();
      }
    } else {
      return destroyActorsReply;
    }
  }

  private String sectorOf(Session clientSession) {
    if (clientSession == null) {
      return FALLBACK_SECTOR.get();
    } else {
      String combatSector = clientSession.combatSector();
      return combatSector != null && !combatSector.isBlank() ? combatSector : "Sector01";
    }
  }

  /**
   * Only an already-destroyed, same-room boss named by a native wave condition can start a new
   * phase.
   */
  private final java.util.Set<Integer> phaseStarted = new java.util.HashSet<>();

  public synchronized void onNativeBossReplacement(int serial, String triggerNpcId) {
    if (triggerNpcId == null
        || triggerNpcId.isBlank()
        || serial <= 0
        || phaseStarted.contains(serial)) {
      return;
    }

    var next = opponents.get(serial);
    if (next == null
        || !"BOSS".equals(next.stats().actor().rank())
        || DESTROYED.containsKey(serial)) {
      return;
    }

    // MONSTER_SERIALS contains "frame#..." display markers, not authoritative SDB identities.
    for (var entry : opponents.entrySet()) {
      int prior = entry.getKey();
      var prev = entry.getValue();
      if (prior != serial
          && triggerNpcId.equals(prev.npcId())
          && Boolean.TRUE.equals(DESTROYED.get(prior))
          && "BOSS".equals(prev.stats().actor().rank())) {
        phaseStarted.add(serial);
        toughness.phase(serial, System.nanoTime());
        return;
      }
    }
  }

  public void setBossSerial(int serial) {
    if (detached) {
      synchronized (this) {
        settlement.boss(serial);
      }
      return;
    }
    settlement.boss(serial);
  }

  private StageSettlementState.Snapshot settlementSnapshot() {
    if (detached) {
      synchronized (this) {
        return settlement.read();
      }
    }
    return settlement.read();
  }

  public int bossSerial() {
    return settlementSnapshot().bossSerial();
  }

  public boolean settlementDone() {
    return settlementSnapshot().done();
  }

  /** An owner-lane command may reserve only the sector epoch it observed before queueing. */
  public long settlementEpoch() {
    return settlementSnapshot().epoch();
  }

  public long reserveSettlement(long epoch) {
    if (detached) {
      synchronized (this) {
        return settlement.reserve(epoch);
      }
    }
    return settlement.reserve(epoch);
  }

  public long reserveSettlement() {
    if (detached) {
      synchronized (this) {
        return settlement.reserve(settlement.read().epoch());
      }
    }
    return settlement.reserve(settlement.read().epoch());
  }

  public void retrySettlement(long claim) {
    if (detached) {
      synchronized (this) {
        settlement.retry(claim);
      }
      return;
    }
    settlement.retry(claim);
  }

  public boolean takeSettlementRequested() {
    return reserveSettlement() >= 0;
  }

  public void setCurrentSector(Session clientSession, String inputSector) {
    transitionSector(clientSession, inputSector, false);
  }

  /** Applies a validated link or floor transition once, including entry into a same-named sector. */
  public void enterSectorAfterGate(Session clientSession, String inputSector) {
    if (inputSector == null || inputSector.isBlank()) {
      throw new IllegalArgumentException("Missing destination sector");
    }
    transitionSector(clientSession, inputSector, true);
  }

  private void transitionSector(Session clientSession, String inputSector, boolean newInstance) {
    if (!detached) {
      requireLiveRoomOwner(clientSession);
      setSector(clientSession, inputSector, newInstance);
      return;
    }
    synchronized (this) {
      setSector(clientSession, inputSector, newInstance);
    }
  }

  private void setSector(Session clientSession, String inputSector, boolean newInstance) {
    String previousSector =
        clientSession == null ? FALLBACK_SECTOR.get() : clientSession.combatSector();
    boolean changed = inputSector != null && !inputSector.isBlank() && !inputSector.equals(previousSector);
    if (newInstance || changed) {
      resetSectorClear();
    }
    if (changed) {
      log.info(
          "[combat] \u5f53\u524d\u6247\u533a {} \u2192 {}\uff08\u95e8\u69db {}\uff09",
          new Object[] {previousSector, inputSector, ServerConfig.sectorClearRemain(inputSector)});
    }

    if (clientSession == null) {
      FALLBACK_SECTOR.set(inputSector);
    } else {
      clientSession.combatSector(inputSector);
    }

    if (inputSector != null && !inputSector.isBlank()) {
      List entries =
          clientSession == null
              ? NpcClassifier.basePopInfos(inputSector)
              : clientSession.baseNpcIds();
      int hostileCount = 0;

      for (String npcId : (java.lang.Iterable<String>) (java.lang.Iterable<?>) (entries)) {
        NpcClassifier.Kind kind = NpcClassifier.kindOf(npcId);
        if (kind == NpcClassifier.Kind.HOSTILE) {
          hostileCount++;
        }
      }

      log.info(
          "[combat] 已预加载基础 PopInfos：{} 共 {} 条（敌对怪 {} 只）",
          new Object[] {inputSector, entries.size(), hostileCount});
      flushPendingAlive(clientSession);
    }
  }

  public synchronized void setCurrentSectorQuiet(Session clientSession, String inputSector) {
    if (clientSession == null) {
      FALLBACK_SECTOR.set(inputSector);
    } else {
      clientSession.combatSector(inputSector);
      if (inputSector != null && !inputSector.isBlank()) {
        log.info("[combat] 已切换扇区 {}（静默：不重置清图状态）", inputSector);
      }
    }
  }

  public synchronized String currentSector() {
    return FALLBACK_SECTOR.get();
  }

  public synchronized boolean isBossSector() {
    return isBossSector(null);
  }

  public synchronized boolean isBossSector(Session clientSession) {
    if (clientSession != null) {
      return clientSession.combatBossSector();
    } else {
      String currentSectorOf = sectorOf(clientSession);
      return currentSectorOf != null && currentSectorOf.startsWith("Sector03");
    }
  }

  public synchronized boolean onMonsterDeath(Session clientSession, int inputNpcSerial) {
    settlement.requireWriter();
    toughness.remove(inputNpcSerial);
    physics.remove(inputNpcSerial);
    if (clientSession != null) {
      clientSession.noteQuestDeath(inputNpcSerial);
    }

    SECTOR_ALIVE.remove(inputNpcSerial);
    DESTROYED.put(inputNpcSerial, Boolean.TRUE);
    noteBossDeath(inputNpcSerial);
    return sendSectorClearProbe(clientSession, "HP\u5f52\u96f6");
  }

  public static int[] sectorTailWithoutSpawn(
      int spawnStart, int spawnEnd, int tailStart, int tailEnd) {
    int firstRetained = -1;
    int lastRetained = -1;

    for (int frameIndex = spawnStart; frameIndex <= spawnEnd; frameIndex++) {
      int opcode = ServerFrameCatalog.opcodeAt(frameIndex);
      if (opcode >= 0 && opcode != 63236) {
        if (firstRetained < 0) {
          firstRetained = frameIndex;
        }

        lastRetained = frameIndex;
      }
    }

    int rangeStart = firstRetained < 0 ? 1 : firstRetained;
    int rangeEnd = firstRetained < 0 ? 0 : lastRetained;
    log.info(
        "[combat] 已清扇区重入：spawn 段 #{}-#{} 剔除刷怪帧后保留 #{}-#{}，tail #{}-#{}",
        new Object[] {spawnStart, spawnEnd, rangeStart, rangeEnd, tailStart, tailEnd});
    return new int[] {rangeStart, rangeEnd, tailStart, tailEnd, 0, -1};
  }

  public synchronized boolean onActorDestroyed(Session clientSession, int actorSerial) {
    // Live scene acknowledgements may remove visual objects, but cannot credit XP,
    // award loot, open a gate or settle a boss. Authoritative HP=0 does that once.
    if (clientSession != null && formulas != null) {
      return false;
    }

    settlement.requireWriter();
    if (clientSession != null) {
      clientSession.noteQuestDeath(actorSerial);
    }

    SECTOR_ALIVE.remove(actorSerial);
    DESTROYED.put(actorSerial, Boolean.TRUE);
    noteBossDeath(actorSerial);
    return sendSectorClearProbe(clientSession, "0x8C56");
  }

  private void noteBossDeath(int inputNpcSerial) {
    if (settlement.markDead(inputNpcSerial)) {
      clearBlessings();
      log.info("[combat] ★★★领主区真 boss serial={} 已死亡 ⇒ 满足结算前置条件", inputNpcSerial);
    }
  }

  public synchronized boolean sendSectorClearProbe(Session clientSession, String reason) {
    requireLiveRoomOwner(clientSession);
    int livingCount = SECTOR_ALIVE.size();
    int knownNpcCount = MONSTER_SERIALS.size();
    String currentSectorOf = sectorOf(clientSession);
    int clearThreshold = tower != null ? 0 : ServerConfig.sectorClearRemain(currentSectorOf);
    int classifiedCount = SECTOR_CLASSIFIED.size();
    log.info(
        "[combat] 清图进度[{}]：存活={} ≤ 门槛={}（已知NPC={}）{}",
        new Object[] {
          reason,
          livingCount,
          clearThreshold,
          knownNpcCount,
          livingCount <= clearThreshold ? " \u21d2 \u5224\u5b9a\u5df2\u6e05\u5b8c" : ""
        });
    if (tower != null) {
      return checkTowerClear(clientSession, livingCount, classifiedCount);
    }
    if (clientSession != null && clientSession.stageRoom().waves().needsClearCheck(clientSession)
        && clientSession.stageRoom().waves().blocksClear(clientSession, defeatedWaveNpcCounts(clientSession))) {
      return false;
    }
    if (isBossSector(clientSession)) {
      return checkBossClear(livingCount);
    }
    return checkOrdinarySectorClear(
        clientSession,
        reason,
        currentSectorOf,
        livingCount,
        clearThreshold,
        knownNpcCount,
        classifiedCount);
  }

  private boolean checkTowerClear(Session clientSession, int livingCount, int classifiedCount) {
    if (livingCount != 0
        || !PENDING_ALIVE.isEmpty()
        || classifiedCount <= 0
        || tower.hasWave()
        || sectorCleared
        || settlement.read().done()) {
      return false;
    }

    settlement.requireWriter();
    sectorCleared = true;
    if (clientSession != null) {
      clientSession.clearedSectors().add(org.jfzr.combat.ChaosTower.ID + "/Floor" + tower.number());
    }
    if (tower.last()) {
      settlement.publish();
    }

    return true;
  }

  private boolean checkBossClear(int livingCount) {
    var before = settlement.read();
    if (!before.bossDead()) {
      log.info("[combat] ★★★【领主区】等待终结 BOSS 死亡后结算（小怪剩余={} 不参与领主区判定）", livingCount);
      return false;
    } else if (before.done()) {
      log.info("[combat] ★★★领主区终结 BOSS 已死亡 ⇒ 结算已下发过（防重）");
      return false;
    } else {
      settlement.publish();
      log.info(
          "[combat] ★★★领主区终结 BOSS serial={} 已死亡（小怪剩余={}，不参与判定） ⇒ 【结算流程】下发官方结算序列",
          before.bossSerial(),
          livingCount);
      return true;
    }
  }

  private boolean checkOrdinarySectorClear(
      Session clientSession,
      String reason,
      String currentSectorOf,
      int livingCount,
      int currentNumber,
      int number,
      int classifiedCount) {
    if (sectorCleared) {
      return false;
    } else if (number <= 0) {
      return false;
    } else if (classifiedCount <= 0) {
      log.info("[combat] 清图进度[{}]：已知NPC={} 但尚未分类任何怪（分类表未就绪）⇒ 暂不判清", reason, number);
      return false;
    } else if (livingCount > currentNumber) {
      return false;
    } else {
      if (clientSession != null && clientSession.combatSector() != null) {
        String stageName =
            (clientSession.currentStage() == null ? "" : clientSession.currentStage())
                + "/"
                + clientSession.combatSector();
        clientSession.clearedSectors().add(stageName);
        log.info(
            "[combat] ★记录已清扇区：{}（本局已清 {} 个）",
            clientSession.combatSector(),
            clientSession.clearedSectors().size());
      }

      sectorCleared = true;
      log.info(
          "[combat] ★★★区域清空{}：存活={} ≤ 门槛={} ⇒ 下发 0x3D5E SectorClear + 0x43D1 EnableWarpGate（开门）",
          new Object[] {
            currentSectorOf == null ? "" : " " + currentSectorOf, livingCount, currentNumber
          });
      return true;
    }
  }

  public void resetSectorClear() {
    if (!detached) {
      monsterHealth.requireOwner();
      resetSectorOnWriter();
      return;
    }
    synchronized (this) {
      resetSectorOnWriter();
    }
  }

  private void resetSectorOnWriter() {
    waveSerials.clearSector();
    toughness.reset();
    DESTROYED.clear();
    SECTOR_ALIVE.clear();
    SECTOR_KIND_COUNT.clear();
    SECTOR_CLASSIFIED.clear();
    PENDING_ALIVE.clear();
    SERIAL_REGIDX.clear();
    MONSTER_SERIALS.clear();
    monsterHealth.clearSector();
    opponents.clear();
    phaseStarted.clear();
    baseSerials.clear();
    casts.clearWindow();
    geometry.reset();
    physics.clear();
    if (detachedWaveReplies != null) {
      detachedWaveReplies.reset();
    }
    sectorCleared = false;
    settlement.reset();
    sectorEntryGeneration++;
    log.info("[combat] 已重置清图/怪物 Serial 状态（进入新区域，存活登记已清空）");
  }

  public static byte[] buildSectorClear(int actorSerial, String moviePath, boolean clearFlag) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) actorSerial & 4294967295L);
    String normalizedMoviePath = moviePath == null ? "" : moviePath;
    if (normalizedMoviePath.indexOf(0) < 0 && normalizedMoviePath.length() <= 65534) {
      packetWriter.bytes(RoleListBuilder.wstr(normalizedMoviePath));
      packetWriter.u8(clearFlag ? 1 : 0);
      return packetWriter.toByteArray();
    } else {
      throw new IllegalArgumentException("Invalid sector movie path");
    }
  }

  public static byte[] buildEnableWarpGate(int warpGateSerial) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) warpGateSerial & 4294967295L);
    return packetWriter.toByteArray();
  }

  public static byte[] buildChangeSectorLoadEnd(
      int actorSerial, float positionX, float positionY, float positionZ) {
    return buildChangeSectorLoadEnd(actorSerial, positionX, positionY, positionZ, 0.0F, 0.0F, 0.0F);
  }

  public static byte[] buildChangeSectorLoadEnd(
      int actorSerial,
      float positionX,
      float positionY,
      float positionZ,
      float rotationX,
      float rotationY,
      float rotationZ) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) actorSerial & 4294967295L);
    packetWriter.f32(positionX);
    packetWriter.f32(positionY);
    packetWriter.f32(positionZ);
    packetWriter.f32(rotationX);
    packetWriter.f32(rotationY);
    packetWriter.f32(rotationZ);
    return packetWriter.toByteArray();
  }

  public synchronized List<int[]> planAdditionalNpcPop(
      byte[] payload, List<SdbSectorReader.WaveGroup> candidates) {
    List<int[]> entries = new ArrayList<>();
    if (payload == null || payload.length < 12) {
      log.info("[combat] 0x59CB \u8fc7\u77ed len={}", payload == null ? 0 : payload.length);
      return entries;
    }
    int u32 = readU32(payload, 0);
    int currentU32 = readU32(payload, 4);
    if (detachedWaveReplies == null || candidates == null || candidates.isEmpty()
        || detachedWaveReplies.owner == 0 || formulas == null) {
      return List.of();
    }
    SdbSectorReader.WaveGroup waveGroup = findAdditionalWave(candidates, u32, currentU32);
    if (waveGroup == null) {
      log.info("[combat] ★0x59CB 组={} 在 DB 波次表中不存在，仅回执", u32);
      return entries;
    }
    var selected = selectAdditionalWaveEntries(waveGroup, u32);
    if (!selected.isEmpty() && spawnWave(entries, selected)) {
      replyF8ec(u32, currentU32);
    }
    return entries;
  }

  private static SdbSectorReader.WaveGroup findAdditionalWave(
      List<SdbSectorReader.WaveGroup> candidates, int triggerIndex, int infoIndex) {
    SdbSectorReader.WaveGroup match = null;
    for (var group : candidates) {
      if (group.triggerIndex() != triggerIndex || group.infoIndex() != infoIndex) {
        continue;
      }
      if (match != null) {
        return null;
      }
      match = group;
    }
    return match;
  }

  private static List<SdbSectorReader.WaveEntry> selectAdditionalWaveEntries(
      SdbSectorReader.WaveGroup waveGroup, int u32) {
    List<SdbSectorReader.WaveEntry> currentEntries = waveGroup.entries();
    List<SdbSectorReader.WaveEntry> selectedEntries = new ArrayList<>();
    if (currentEntries.size() > 1 && hasWeights(currentEntries)) {
      double nextDouble = ThreadLocalRandom.current().nextDouble();
      double weightSum = 0.0;
      int selectedIndex = currentEntries.size() - 1;

      for (int candidateIndex = 0; candidateIndex < currentEntries.size(); candidateIndex++) {
        weightSum += currentEntries.get(candidateIndex).rate();
        if (nextDouble < weightSum) {
          selectedIndex = candidateIndex;
          break;
        }
      }

      selectedEntries.add(currentEntries.get(selectedIndex));
      log.info(
          "[combat] \u26050x59CB \u7ec4{} \u52a0\u6743\u62bd\u7b7e r={} \u2192 regIdx={} ({})",
          new Object[] {
            u32,
            String.format("%.3f", nextDouble),
            currentEntries.get(selectedIndex).registryIndex(),
            currentEntries.get(selectedIndex).npcId()
          });
    } else {
      selectedEntries.addAll(currentEntries);
      log.info(
          "[combat] \u26050x59CB \u7ec4{} \u5168\u5237 {} \u6761\uff08DB \u63a8\u5bfc\uff09",
          u32,
          currentEntries.size());
    }

    return selectedEntries;
  }

  private static boolean hasWeights(List<SdbSectorReader.WaveEntry> candidates) {
    for (SdbSectorReader.WaveEntry waveEntry : candidates) {
      if (waveEntry.rate() < 1.0) {
        return true;
      }
    }

    return false;
  }

  private boolean spawnWave(List<int[]> packets, List<SdbSectorReader.WaveEntry> actors) {
    var health = new ArrayList<Long>();
    for (var actor : actors) {
      var definition = formulas.get(actor.npcId());
      if (definition.isEmpty() || definition.get().maxHp() <= 0 || actor.registryIndex() < 0) {
        return false;
      }
      health.add(definition.get().maxHp());
    }
    for (int i = 0; i < actors.size(); i++) {
      int serial = nextWaveSerial();
      int index = actors.get(i).registryIndex();
      long maximum = health.get(i);
      byte[] body = buildCreatePopInfoNpc(index, serial, detachedWaveReplies.owner, maximum, maximum);
      detachedWaveReplies.bodies.put(serial, body);
      packets.add(new int[] {63236, index});
    }
    return true;
  }

  private void replyF8ec(int actorSerial, int replyCode) {
    PacketWriter packetWriter = new PacketWriter();
    packetWriter.u32((long) actorSerial & 4294967295L);
    packetWriter.u32((long) replyCode & 4294967295L);
    detachedWaveReplies.ack = packetWriter.toByteArray();
  }

  public synchronized List<int[]> planAdditionalNpcPop(byte[] payload) {
    if (detachedWaveReplies == null || combatDb == null || boundStage == null) {
      return List.of();
    }
    try (var connection = combatDb.open()) {
      var groups = SdbSectorReader.waveGroups(connection, boundStage, FALLBACK_SECTOR.get());
      return planAdditionalNpcPop(payload, groups);
    } catch (java.sql.SQLException failure) {
      throw new IllegalStateException("Cannot read the room wave catalog", failure);
    }
  }

  public int nextWaveSerial() {
    return waveSerials.next();
  }

  public void noteWaveSerial(int actorSerial) {
    waveSerials.emitted(actorSerial);
  }

  public int waveSpawnedCount() {
    return waveSerials.publishedCount();
  }

  public void resetWaveSerials() {
    waveSerials.clearSector();
  }

  public synchronized Map<Integer, byte[]> takeWaveBodies() {
    return detachedWaveReplies == null ? new LinkedHashMap<>() : detachedWaveReplies.takeBodies();
  }

  public synchronized byte[] takeF8ec() {
    return detachedWaveReplies == null ? null : detachedWaveReplies.takeAck();
  }

  public synchronized void setWavePlayer(int actorSerial) {
    if (detachedWaveReplies != null) {
      detachedWaveReplies.owner = actorSerial;
    }
  }

  public synchronized int wavePlayerSerial() {
    return detachedWaveReplies == null ? 0 : detachedWaveReplies.owner;
  }

  public static byte[] buildCreatePopInfoNpc(
      int spawnIndex,
      int actorSerial,
      int stageMasterSerial,
      long currentHealth,
      long maximumHealth) {
    return NpcSpawnCodec.encode(
        new NpcSpawnCodec.CreatePopInfoNpc(
            spawnIndex,
            actorSerial,
            stageMasterSerial,
            ThreadLocalRandom.current().nextInt(),
            -1,
            maximumHealth,
            currentHealth,
            null,
            NpcSpawnCodec.Buffs.empty(),
            Map.of()));
  }
}
