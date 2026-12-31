// 【模块职责】管理怪物掉落生成、复入恢复和地面拾取发布。
// 【上游入口与下游输出】GameHandler 注入移动、出生或拾取消息；结合房间击杀、掉落与背包 DAO 返回拾取结果。
// 【线程模型与不变量】目标按当前角色与地面记录验证；只有领取成功才同步移除及背包变更。
// 【安全修改指南（供人类与轻量 AI 阅读）】掉落配置缺失不猜奖励；回归重复拾取、背包满和复入恢复。

package org.jfzr.game;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.Connection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MonsterLootSync {
  private static final Logger log = LoggerFactory.getLogger(MonsterLootSync.class);
  private static final double MAX_MONSTER_STEP_HORIZONTAL = 350.0;
  private static final double MAX_MONSTER_STEP_VERTICAL = 250.0;
  private static final double MAX_MONSTER_ANCHOR_DRIFT_HORIZONTAL = 1200.0;
  private static final double MAX_MONSTER_ANCHOR_DRIFT_VERTICAL = 300.0;
  private static final double MAX_PLAYER_BURST_HORIZONTAL = 450.0;
  private static final double MAX_PLAYER_SPEED_HORIZONTAL = 1280.0;
  private static final double MAX_PLAYER_BURST_VERTICAL = 300.0;
  private static final double MAX_PLAYER_SPEED_VERTICAL = 600.0;
  private static final double MAX_MOTION_DT_SECONDS = 2.0;
  private static final long MOVEMENT_VIOLATION_COOLDOWN_MS = 3000L;

  private static final Map<Session, SessionGuard> GUARDS =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static volatile LongSupplier clock = System::currentTimeMillis;

  private static final class SessionGuard {
    int characterId;
    String runId;
    String sectorId;
    final Map<Integer, float[]> spawnAnchors = new HashMap<>();
    final Map<Integer, float[]> verifiedMonsterPositions = new HashMap<>();
    float[] lastPlayerPos;
    long lastPlayerMs;
    double horizontalBudget = MAX_PLAYER_BURST_HORIZONTAL;
    double verticalBudget = MAX_PLAYER_BURST_VERTICAL;
    long movementViolationUntilMs;
  }

  private MonsterLootSync() {}

  static void setClockForTest(LongSupplier testClock) {
    clock = testClock == null ? System::currentTimeMillis : testClock;
  }

  static void resetClockForTest() {
    clock = System::currentTimeMillis;
  }

  private static long nowMs() {
    return clock.getAsLong();
  }

  public static void notePosition(Session clientSession, Packet packet) {
    if (clientSession == null || clientSession.villageEntry()
        || packet == null || !LootPositionCodec.supports(packet.opcode())) {
      return;
    }
    SessionGuard guard = guardFor(clientSession);
    long nowMs = nowMs();
    seedPlayerBaselineIfMissing(guard, clientSession, nowMs);
    try {
      boolean allowPlayerUpdate = isAuthorizedPlayerMovementOpcode(packet.opcode());
      for (LootPositionCodec.Position current : LootPositionCodec.read(packet.opcode(), packet.body())) {
        if (clientSession.playerSerial() > 0 && current.serial() == clientSession.playerSerial()) {
          if (allowPlayerUpdate) {
            observePlayerPosition(guard, clientSession, current.vector(), nowMs);
          }
        } else if (clientSession.questNpcId(current.serial()) != null) {
          observeMonsterPosition(guard, clientSession, current.serial(), current.vector());
        }
      }
    } catch (IllegalArgumentException ex) {
      log.warn("[loot-position] Ignored invalid native report op={} length={}: {}",
          Integer.toHexString(packet.opcode()), packet.bodyLength(), ex.getMessage());
    }
  }

  public static void noteSpawn(GameContext gameContext, Session clientSession, Packet packet) {
    if (clientSession == null || clientSession.villageEntry()
        || packet == null || (packet.opcode() != 63236 && packet.opcode() != 27988)) {
      return;
    }
    seedPlayerBaselineIfMissing(guardFor(clientSession), clientSession, nowMs());
    try {
      if (packet.opcode() == 27988) {
        noteWaveLootPosition(gameContext, clientSession, packet);
      } else {
        notePopLootPosition(gameContext, clientSession, packet);
      }
    } catch (Exception failure) {
      log.warn("[loot] Missing actor geometry serial/scene: {}", failure.toString());
    }
  }

  public static void drain(GameContext gameContext, Session clientSession) {
    List<Integer> deaths = clientSession.takeLootDeaths();
    if (deaths.isEmpty() || clientSession.villageEntry()
        || clientSession.characterId() <= 0 || clientSession.dungeonRunId() == null) {
      return;
    }
    SessionGuard guard = guardFor(clientSession);
    MonsterLootDao loot = new MonsterLootDao(gameContext.database());
    for (int serial : deaths) {
      String npc = clientSession.questNpcId(serial);
      if (NpcClassifier.kindOf(npc) != NpcClassifier.Kind.HOSTILE
          || clientSession.isTrialMentor(serial)) {
        continue;
      }
      float[] position = verifiedMonsterPosition(guard, serial);
      if (position == null) {
        log.warn("[loot] No verified position for dead actor {} {}", serial, npc);
        continue;
      }
      publishLootDeath(gameContext, clientSession, loot, serial, npc, position);
    }
  }

  private static void noteWaveLootPosition(
      GameContext gameContext, Session clientSession, Packet packet) throws Exception {
    PacketReader packetReader = new PacketReader(packet.body());
    for (int index = 0; index < 4; index++) {
      QuestCodec.readString(packetReader);
    }
    int pos = packetReader.position();
    ByteBuffer buffer = ByteBuffer.wrap(packet.body()).order(ByteOrder.LITTLE_ENDIAN);
    recordSpawnAnchor(clientSession, buffer.getInt(pos),
        new float[] {buffer.getFloat(pos + 52), height(gameContext, clientSession), buffer.getFloat(pos + 56)});
  }

  private static void notePopLootPosition(
      GameContext gameContext, Session clientSession, Packet packet) throws Exception {
    PacketReader reader = new PacketReader(packet.body());
    int ordinal = (int) reader.u32();
    int serial = (int) reader.u32();
    try (Connection connection = gameContext.database().open()) {
      long sectorRow = SdbSectorReader.sectorRowId(
          connection, clientSession.currentStage(), clientSession.combatSector());
      SdbSectorReader.Pop pop = SdbSectorReader.popInfos(connection, sectorRow).stream()
          .filter(inputPop -> inputPop.ordinal() == ordinal).findFirst().orElse(null);
      String text = pop == null ? null : pop.position();
      if (text == null) {
        SdbSectorReader.WaveEntry waveEntry = SdbSectorReader
            .waveGroups(connection, clientSession.currentStage(), clientSession.combatSector())
            .stream().flatMap(group -> group.entries().stream())
            .filter(entry -> entry.registryIndex() == ordinal).findFirst().orElse(null);
        if (waveEntry == null) {
          return;
        }
        text = waveEntry.position();
        clientSession.questNpc(serial, waveEntry.npcId());
      }
      double[] amounts = SdbSectorReader.parseVec(text);
      if (amounts != null && amounts.length == 2) {
        recordSpawnAnchor(clientSession, serial,
            new float[] {(float) amounts[0], height(gameContext, clientSession), (float) amounts[1]});
      }
    }
  }

  public static String resolveAndConsumeIntrusionDrop(
      org.jfzr.data.Database database, Session clientSession, String defeatedNpcId) {
    if (database == null || clientSession == null || clientSession.characterId() <= 0) {
      return "";
    }
    P12WaveStateDao stateDao = new P12WaveStateDao(database);
    return StageLobbyStateStore.consumeRunIntrusionDrop(
        stateDao, clientSession.characterId(), clientSession, defeatedNpcId);
  }

  private static void publishLootDeath(GameContext gameContext, Session clientSession,
      MonsterLootDao monsterLootDao, int number, String questNpcId, float[] floatArray) {
    try {
      String intrusionDropId =
          resolveAndConsumeIntrusionDrop(gameContext.database(), clientSession, questNpcId);
      List currentEntries = monsterLootDao.death((long) clientSession.characterId(),
          clientSession.dungeonRunId(), clientSession.currentStage(),
          gameContext.stageLicenses().difficulty(clientSession.dungeonDifficulty()),
          clientSession.combatSector(), number, questNpcId,
          floatArray[0], floatArray[1], floatArray[2]);
      emit(gameContext, clientSession, currentEntries);
      log.info("[loot] CN death run={} sector={} npc={} serial={} drops={} intrusionDrop={}",
          clientSession.dungeonRunId(), clientSession.combatSector(),
          questNpcId, number, currentEntries.size(), intrusionDropId);
    } catch (Exception failure) {
      log.error("[loot] CN drop configuration failed stage={} npc={}",
          clientSession.currentStage(), questNpcId, failure);
      gameContext.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("当前怪物掉落配置不完整，请联系管理员核对中国版掉落表")));
    }
  }

  public static void restore(GameContext context, Session session) {
    if (session.characterId() <= 0 || session.villageEntry() || session.dungeonRunId() == null) {
      return;
    }
    var loot = new MonsterLootDao(context.database());
    emit(context, session,
        loot.ground((long) session.characterId(), session.dungeonRunId(), session.combatSector()));
  }

  public static void purgeRunIfChanged(
      GameContext context, long characterId, String previousRunId, String nextRunId) {
    if (context == null || characterId <= 0L
        || previousRunId == null || previousRunId.isBlank()
        || previousRunId.equals(nextRunId)) {
      return;
    }
    try {
      new MonsterLootDao(context.database()).purgeRun(characterId, previousRunId);
    } catch (RuntimeException failure) {
      log.warn("[loot] purge run failed char={} run={}: {}",
          characterId, previousRunId, failure.getMessage());
    }
  }

  public static void purgeCharacterSafely(GameContext context, long characterId) {
    if (context != null) {
      purgeCharacterSafely(context.database(), characterId);
    }
  }

  public static void purgeCharacterSafely(org.jfzr.data.Database database, long characterId) {
    if (database == null || characterId <= 0L) {
      return;
    }
    try {
      new MonsterLootDao(database).purgeCharacter(characterId);
    } catch (RuntimeException failure) {
      log.warn("[loot] purge character failed char={}: {}", characterId, failure.getMessage());
    }
  }

  public static void purgeExpiredCharactersSafely(org.jfzr.data.Database database) {
    if (database == null) {
      return;
    }
    try {
      int deleted = new MonsterLootDao(database).purgeStaleCharacters();
      if (deleted > 0) {
        log.info("[loot] purged {} stale character loot rows on startup", deleted);
      }
    } catch (RuntimeException failure) {
      log.warn("[loot] startup purge stale characters failed: {}", failure.getMessage());
    }
  }

  private static void emit(GameContext context, Session session, List<MonsterLootDao.Ground> ground) {
    var unsent = ground.stream().filter(drop -> !session.lootActorSent(drop.serial())).toList();
    if (unsent.isEmpty()) {
      return;
    }
    byte[] payload = GroundDropFrames.encode(context.database(), session.playerSerial(), unsent);
    context.sendPacket(session, new Packet(GroundLootCodec.DROP, payload));
    unsent.forEach(drop -> session.markLootActorSent(drop.serial()));
  }

  public static void pickup(GameContext gameContext, QuestSync quests, Session clientSession, byte[] payload) {
    int number;
    try {
      number = GroundLootCodec.request(payload);
    } catch (IllegalArgumentException illegalArgumentException) {
      return;
    }

    int owner = clientSession.characterId();
    if (owner <= 0 || clientSession.villageEntry() || clientSession.dungeonRunId() == null) {
      rejectPickup(gameContext, clientSession, number, 2);
      return;
    }
    if (clientSession.combatPlayerHp() == 0.0) {
      rejectPickup(gameContext, clientSession, number, 1);
      return;
    }
    if (!clientSession.lootActorSent(number)) {
      log.warn("[loot] pickup rejected unseen actor character={} serial={}", owner, number);
      rejectPickup(gameContext, clientSession, number, 2);
      return;
    }
    float[] position = clientSession.scenePosition();
    if (!FairPlayReportBridge.isWithinBounds(position)) {
      log.warn("[loot] pickup rejected invalid scene position character={} serial={}", owner, number);
      rejectPickup(gameContext, clientSession, number, 2);
      return;
    }
    SessionGuard guard = guardFor(clientSession);
    long nowMs = nowMs();
    if (!isPickupMotionAuthorized(guard, clientSession, owner, number, position, nowMs)) {
      rejectPickup(gameContext, clientSession, number, 2);
      return;
    }

    MonsterLootDao.Claim claim;
    try {
      claim = new MonsterLootDao(gameContext.database())
          .claim(owner, clientSession.dungeonRunId(), clientSession.combatSector(), number,
              position[0], position[1], position[2]);
    } catch (IllegalStateException failure) {
      log.warn("[loot] pickup failed character={} serial={} cause={}",
          clientSession.characterId(), number, failure.getMessage());
      rejectPickup(gameContext, clientSession, number, 2);
      return;
    }

    if (claim.result() == 0) {
      synchronized (guard) {
        if (guard.lastPlayerPos == null && nowMs >= guard.movementViolationUntilMs) {
          guard.lastPlayerPos = position.clone();
          guard.lastPlayerMs = nowMs;
          guard.horizontalBudget = MAX_PLAYER_BURST_HORIZONTAL;
          guard.verticalBudget = MAX_PLAYER_BURST_VERTICAL;
        }
      }
    }
    publishPickupResult(gameContext, quests, clientSession, owner, number, claim);
  }

  private static SessionGuard guardFor(Session session) {
    SessionGuard guard = GUARDS.computeIfAbsent(session, ignored -> new SessionGuard());
    int characterId = session.characterId();
    String runId = session.dungeonRunId();
    String sectorId = session.combatSector();
    synchronized (guard) {
      if (guard.characterId != characterId || !Objects.equals(guard.runId, runId)
          || !Objects.equals(guard.sectorId, sectorId)) {
        guard.characterId = characterId;
        guard.runId = runId;
        guard.sectorId = sectorId;
        guard.spawnAnchors.clear();
        guard.verifiedMonsterPositions.clear();
        guard.lastPlayerPos = null;
        guard.lastPlayerMs = 0L;
        guard.horizontalBudget = MAX_PLAYER_BURST_HORIZONTAL;
        guard.verticalBudget = MAX_PLAYER_BURST_VERTICAL;
        guard.movementViolationUntilMs = 0L;
      }
    }
    return guard;
  }

  private static void recordSpawnAnchor(Session session, int serial, float[] position) {
    if (!FairPlayReportBridge.isWithinBounds(position)) {
      log.warn("[loot-position] Ignored invalid spawn anchor serial={} char={}",
          serial, session.characterId());
      return;
    }
    SessionGuard guard = guardFor(session);
    synchronized (guard) {
      guard.spawnAnchors.put(serial, position.clone());
      guard.verifiedMonsterPositions.put(serial, position.clone());
    }
    session.lootPosition(serial, position);
  }

  private static float[] verifiedMonsterPosition(SessionGuard guard, int serial) {
    synchronized (guard) {
      float[] verified = guard.verifiedMonsterPositions.get(serial);
      if (FairPlayReportBridge.isWithinBounds(verified)) {
        return verified.clone();
      }
      float[] anchor = guard.spawnAnchors.get(serial);
      if (FairPlayReportBridge.isWithinBounds(anchor)) {
        return anchor.clone();
      }
      return null;
    }
  }

  private static void seedPlayerBaselineIfMissing(SessionGuard guard, Session session, long nowMs) {
    float[] current = session.scenePosition();
    if (!FairPlayReportBridge.isWithinBounds(current) || hasMovementViolation(guard, session, nowMs)) {
      return;
    }
    synchronized (guard) {
      if (guard.lastPlayerPos == null && nowMs >= guard.movementViolationUntilMs) {
        guard.lastPlayerPos = current.clone();
        guard.lastPlayerMs = nowMs;
        guard.horizontalBudget = MAX_PLAYER_BURST_HORIZONTAL;
        guard.verticalBudget = MAX_PLAYER_BURST_VERTICAL;
      }
    }
  }

  private static void observePlayerPosition(
      SessionGuard guard, Session session, float[] candidate, long nowMs) {
    if (!FairPlayReportBridge.isWithinBounds(candidate) || hasMovementViolation(guard, session, nowMs)) {
      return;
    }
    synchronized (guard) {
      if (nowMs < guard.movementViolationUntilMs) {
        return;
      }
      if (guard.lastPlayerPos == null) {
        guard.lastPlayerPos = candidate.clone();
        guard.lastPlayerMs = nowMs;
        guard.horizontalBudget = MAX_PLAYER_BURST_HORIZONTAL;
        guard.verticalBudget = MAX_PLAYER_BURST_VERTICAL;
        return;
      }
      if (!consumePlayerStep(guard, candidate, nowMs)) {
        latchMovementViolationLocked(guard, nowMs);
        log.warn("[loot-position] Rejected player teleport observation char={} dist={}",
            session.characterId(), planarDistance(guard.lastPlayerPos, candidate));
      }
    }
  }

  private static void observeMonsterPosition(
      SessionGuard guard, Session session, int serial, float[] candidate) {
    if (!FairPlayReportBridge.isWithinBounds(candidate)) {
      log.warn("[loot-position] Rejected non-finite/out-of-bounds monster position serial={}", serial);
      return;
    }
    synchronized (guard) {
      float[] anchor = guard.spawnAnchors.get(serial);
      if (anchor == null) {
        log.warn("[loot-position] Rejected unanchored monster position serial={} char={}",
            serial, session.characterId());
        return;
      }
      float[] verified = guard.verifiedMonsterPositions.get(serial);
      float[] base = FairPlayReportBridge.isWithinBounds(verified) ? verified : anchor;
      double stepH = planarDistance(base, candidate);
      double stepV = Math.abs((double) candidate[1] - base[1]);
      double driftH = planarDistance(anchor, candidate);
      double driftV = Math.abs((double) candidate[1] - anchor[1]);
      if (stepH > MAX_MONSTER_STEP_HORIZONTAL || stepV > MAX_MONSTER_STEP_VERTICAL
          || driftH > MAX_MONSTER_ANCHOR_DRIFT_HORIZONTAL
          || driftV > MAX_MONSTER_ANCHOR_DRIFT_VERTICAL) {
        log.warn("[loot-position] Rejected abnormal monster move serial={} stepH={} stepV={} driftH={} driftV={}",
            serial, stepH, stepV, driftH, driftV);
        return;
      }
      guard.verifiedMonsterPositions.put(serial, candidate.clone());
    }
    session.lootPosition(serial, candidate);
  }

  private static boolean isPickupMotionAuthorized(
      SessionGuard guard, Session session, int owner, int serial, float[] position, long nowMs) {
    if (hasMovementViolation(guard, session, nowMs)) {
      log.warn("[loot] pickup rejected fairplay movement violation character={} serial={} signal={}",
          owner, serial, FairPlayReportBridge.lastMovementSignal(session).kind());
      return false;
    }
    synchronized (guard) {
      if (nowMs < guard.movementViolationUntilMs) {
        return false;
      }
      if (guard.lastPlayerPos == null) {
        if (!FairPlayReportBridge.isWithinBounds(session.scenePosition())) {
          log.warn("[loot] pickup rejected missing player baseline character={} serial={}",
              owner, serial);
          return false;
        }
        return true;
      }
      if (!consumePlayerStep(guard, position, nowMs)) {
        latchMovementViolationLocked(guard, nowMs);
        log.warn("[loot] pickup rejected teleport displacement character={} serial={} dist={}",
            owner, serial, planarDistance(guard.lastPlayerPos, position));
        return false;
      }
    }
    return true;
  }

  private static boolean isAuthorizedPlayerMovementOpcode(int opcode) {
    return opcode == VillagePositionStream.OP_POSITION_SYNC
        || opcode == VillagePositionStream.OP_ACTION_SYNC
        || opcode == VillagePositionStream.OP_DIRECTION_SYNC;
  }

  private static boolean hasMovementViolation(SessionGuard guard, Session session, long nowMs) {
    boolean bridgeViolation = isMovementViolationSignal(FairPlayReportBridge.lastSignal(session))
        || FairPlayReportBridge.hasActiveMovementViolation(
            session, nowMs, MOVEMENT_VIOLATION_COOLDOWN_MS);
    synchronized (guard) {
      if (bridgeViolation) {
        latchMovementViolationLocked(guard, nowMs);
        return true;
      }
      return nowMs < guard.movementViolationUntilMs;
    }
  }

  private static boolean isMovementViolationSignal(Signal signal) {
    if (signal == null || signal.allowedEvent()) {
      return false;
    }
    Signal.Kind kind = signal.kind();
    return kind == Signal.Kind.DISCONTINUITY
        || kind == Signal.Kind.SPEED
        || kind == Signal.Kind.GEOMETRY
        || kind == Signal.Kind.FLIGHT;
  }

  private static void latchMovementViolationLocked(SessionGuard guard, long nowMs) {
    long until = nowMs + MOVEMENT_VIOLATION_COOLDOWN_MS;
    if (until > guard.movementViolationUntilMs) {
      guard.movementViolationUntilMs = until;
    }
  }

  private static boolean consumePlayerStep(SessionGuard guard, float[] current, long nowMs) {
    double dtSec =
        Math.min(MAX_MOTION_DT_SECONDS, Math.max(0.0, (nowMs - guard.lastPlayerMs) / 1000.0));
    double nextHBudget =
        Math.min(
            MAX_PLAYER_BURST_HORIZONTAL,
            guard.horizontalBudget + MAX_PLAYER_SPEED_HORIZONTAL * dtSec);
    double nextVBudget =
        Math.min(
            MAX_PLAYER_BURST_VERTICAL,
            guard.verticalBudget + MAX_PLAYER_SPEED_VERTICAL * dtSec);
    double horizontal = planarDistance(guard.lastPlayerPos, current);
    double vertical = Math.abs((double) current[1] - guard.lastPlayerPos[1]);
    if (!Double.isFinite(horizontal)
        || !Double.isFinite(vertical)
        || horizontal > nextHBudget
        || vertical > nextVBudget) {
      return false;
    }
    guard.horizontalBudget = Math.max(0.0, nextHBudget - horizontal);
    guard.verticalBudget = Math.max(0.0, nextVBudget - vertical);
    guard.lastPlayerPos = current.clone();
    guard.lastPlayerMs = Math.max(guard.lastPlayerMs, nowMs);
    return true;
  }

  private static double planarDistance(float[] a, float[] b) {
    return Math.hypot((double) b[0] - a[0], (double) b[2] - a[2]);
  }

  private static void rejectPickup(GameContext gameContext, Session clientSession, int number, int code) {
    gameContext.sendPacket(clientSession, new Packet(51373, GroundLootCodec.result(number, code)));
  }

  private static void publishPickupResult(GameContext gameContext, QuestSync quests,
      Session clientSession, int owner, int number, MonsterLootDao.Claim claim) {
    for (FeatureDb.InventoryChange inventoryChange : claim.changes()) {
      gameContext.sendPacket(clientSession, new Packet(60812, BackpackSender.buildAcquired(inventoryChange)));
    }
    if (claim.afterGold() != claim.beforeGold()) {
      CharacterDao.Character currentCharacter =
          gameContext.characters().findById((long) clientSession.characterId());
      gameContext.sendRaw(clientSession, new Packet(9317, ProgressionSync.playerInfo(
          currentCharacter.name(), 3, claim.afterGold(), claim.beforeGold(), 1)));
    }
    gameContext.sendPacket(clientSession, new Packet(51373, GroundLootCodec.result(number, claim.result())));
    if (claim.result() == 0) {
      gameContext.sendPacket(clientSession, new Packet(63424, GroundLootCodec.remove(number)));
      quests.publishCommittedQuestChanges(clientSession, owner, claim.changedQuests());
    }
    log.info("[loot] pickup character={} serial={} result={} replay={}",
        clientSession.characterId(), number, claim.result(), claim.replay());
  }

  private static float height(GameContext context, Session session) throws java.sql.SQLException {
    try (var db = context.database().open();
        var find = db.prepareStatement("SELECT SectorCenterPosition FROM Sector WHERE row_id=?")) {
      find.setLong(1, SdbSectorReader.sectorRowId(db, session.currentStage(), session.combatSector()));
      try (var rows = find.executeQuery()) {
        if (rows.next()) {
          var center = SdbSectorReader.parseVec(rows.getString(1));
          if (center != null && center.length == 3 && Float.isFinite((float) center[1])) {
            return (float) center[1];
          }
        }
      }
    }
    // Only the cosmetic vertical drop location falls back, never loot, owner, or pickup permission.
    float[] position = session.scenePosition();
    if (position != null && position.length >= 2 && Float.isFinite(position[1])) {
      return position[1];
    }
    return 0.0F;
  }
}
