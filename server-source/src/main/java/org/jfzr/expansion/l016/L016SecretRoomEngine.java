// 【模块职责】统一协调 L016 密室 4 类原版彩蛋状态机、内置物理暗门拦截、幂等账本与风控上报。
// 【上游入口与下游输出】L016ExpansionModule 转发运行期事件；输出标准 S2C 报文列表（0x7BCD/0x43D1/0x1DFB/0x6D54/0x75A0）并调用 FairPlayReportBridge。
// 【线程模型与不变量】所有实例状态由 L016SharedRunState 原子维护，落库由 L016ChestLootLedger 串行化；不依赖默认关闭的全局物理或风控开关。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验或报文顺序后必须同时运行 L016SecretRoomEngineTest 与 L016RedTeamSecurityTest。

package org.jfzr.expansion.l016;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016ChestLootLedger.ClaimOutcome;
import org.jfzr.expansion.l016.L016ChestLootLedger.ClaimRequest;
import org.jfzr.expansion.l016.L016ChestLootLedger.MemberLootTarget;
import org.jfzr.expansion.l016.L016ChestLootLedger.PersistedDrop;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.ChestRule;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.IntrusionRule;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.PressurePlateRule;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.StatueGateRule;
import org.jfzr.fairplay.EconomyAndProtocolValidator.Scene;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.physics.SweptColliderCCD;
import org.jfzr.physics.Vec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

/** Unified coordinator for the 4 L016 secret room and easter egg gameplay loops. */
public final class L016SecretRoomEngine {
  private static final Vec PLAYER_HALF_EXTENT = new Vec(12.0, 40.0, 12.0);
  private static final String EVENT_PLATE = "PLATE_DOOR";
  private static final String EVENT_STATUE = "STATUE_GATE";
  private static final String EVENT_INTRUSION = "INTRUSION_SPAWN";
  private static final String EVENT_INTRUSION_DROP = "INTRUSION_DROP";
  private static final String EVENT_CHEST = "SECRET_CHEST";

  public record EngineResult(
      boolean accepted,
      String reason,
      List<Packet> outboundPackets,
      List<PersistedDrop> persistedDrops) {
    public static EngineResult accepted(String reason, List<Packet> packets) {
      return new EngineResult(true, reason, List.copyOf(packets), List.of());
    }

    public static EngineResult accepted(
        String reason, List<Packet> packets, List<PersistedDrop> drops) {
      return new EngineResult(true, reason, List.copyOf(packets), List.copyOf(drops));
    }

    public static EngineResult rejected(String reason) {
      return new EngineResult(false, reason, List.of(), List.of());
    }
  }

  private final L016StageEasterEggCatalog catalog;
  private final L016SharedRunState runState;
  private final L016ChestLootLedger ledger;

  public L016SecretRoomEngine(
      L016StageEasterEggCatalog catalog,
      L016SharedRunState runState,
      L016ChestLootLedger ledger) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.runState = Objects.requireNonNull(runState, "runState");
    this.ledger = Objects.requireNonNull(ledger, "ledger");
  }

  public static L016SecretRoomEngine createOffline() {
    return new L016SecretRoomEngine(
        L016StageEasterEggCatalog.offlineFixture(),
        new L016SharedRunState(),
        new L016ChestLootLedger());
  }

  public L016StageEasterEggCatalog catalog() {
    return catalog;
  }

  public L016SharedRunState runState() {
    return runState;
  }

  public EngineResult onVerifiedPosition(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      float fromX,
      float fromY,
      float fromZ,
      float toX,
      float toY,
      float toZ) {
    String runKey = L016SharedRunState.resolveRunKey(partySharedRunId, session);
    List<PressurePlateRule> plates = catalog.pressurePlatesFor(stageId, sectorId);
    if (hitsClosedSecretDoor(runKey, plates, fromX, fromY, fromZ, toX, toY, toZ)) {
      FairPlayReportBridge.recordGeometryViolation(db, session);
      return EngineResult.rejected("CLOSED_SECRET_DOOR_COLLISION");
    }
    List<Packet> packets = new ArrayList<>();
    for (PressurePlateRule rule : plates) {
      if (!rule.triggerArea().contains(toX, toZ)) {
        continue;
      }
      boolean unlocked =
          runState.tryUnlockPlateDoor(
              runKey, sectorId, rule.eventId(), rule.warpGateId(), rule.doorBlocker().id());
      if (unlocked) {
        if (!persistPlateUnlock(db, runKey, sectorId, rule, session)) {
          continue;
        }
        packets.add(L016ProtocolCodec.encodeLocationConditionResult(0, rule.eventId()));
        packets.add(L016ProtocolCodec.encodeEnableWarpGate(rule.warpGateId()));
      }
    }
    return EngineResult.accepted(packets.isEmpty() ? "MOVED" : "PLATE_UNLOCKED", packets);
  }

  public EngineResult onLocationConditionHint(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String actualSectorId,
      String claimedSectorId,
      String claimedEventId) {
    boolean sectorMismatch =
        claimedSectorId != null
            && !claimedSectorId.isBlank()
            && !claimedSectorId.equals(actualSectorId);
    if (sectorMismatch || claimedEventId != null) {
      FairPlayReportBridge.checkProtocolMessage(db, session, Scene.STAGE, Scene.STAGE, 1L, 0L);
    }
    return EngineResult.rejected("BLIND_LOCATION_HINT_IGNORED");
  }

  public EngineResult spawnSectorStatues(
      String partySharedRunId, Session session, String stageId, String sectorId) {
    String runKey = L016SharedRunState.resolveRunKey(partySharedRunId, session);
    List<StatueGateRule> statues = catalog.statuesFor(stageId, sectorId);
    List<Packet> packets = new ArrayList<>();
    for (StatueGateRule rule : statues) {
      if (runState.tryMarkStatueSpawned(runKey, rule.statueSerial())) {
        packets.add(
            L016ProtocolCodec.encodeCreateStatue(
                rule.statueNpcId(),
                rule.sectorId(),
                rule.statueSerial(),
                rule.x(),
                rule.z(),
                rule.maxHp(),
                rule.level()));
      }
    }
    return EngineResult.accepted("STATUES_SPAWNED", packets);
  }

  public EngineResult onStatueDestroyed(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      int statueSerial) {
    String runKey = L016SharedRunState.resolveRunKey(partySharedRunId, session);
    StatueGateRule rule = catalog.findStatueBySerial(stageId, sectorId, statueSerial);
    if (rule == null) {
      return EngineResult.rejected("UNKNOWN_STATUE");
    }
    boolean destroyed =
        runState.tryDestroyStatue(
            runKey, statueSerial, rule.hiddenWarpGateId(), rule.targetSecretSectorId());
    if (!destroyed) {
      FairPlayReportBridge.checkProtocolMessage(db, session, Scene.STAGE, Scene.STAGE, 1L, 0L);
      return EngineResult.rejected("STATUE_NOT_ACTIVE_OR_ALREADY_DESTROYED");
    }
    try {
      if (db != null) {
        ledger.recordEventClaim(
            db, runKey, sectorId, EVENT_STATUE, String.valueOf(statueSerial), characterIdOf(session));
      }
    } catch (RuntimeException ex) {
      runState.rollbackStatueDestroyed(
          runKey, statueSerial, rule.hiddenWarpGateId(), rule.targetSecretSectorId());
      throw ex;
    }
    Packet enableGate = L016ProtocolCodec.encodeEnableWarpGate(rule.hiddenWarpGateId());
    return EngineResult.accepted("SECRET_GATE_UNLOCKED", List.of(enableGate));
  }

  public EngineResult onSectorChangeAttempt(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String targetSectorId) {
    String runKey = L016SharedRunState.resolveRunKey(partySharedRunId, session);
    StatueGateRule secretGate = catalog.findSecretGateForTarget(stageId, targetSectorId);
    if (secretGate == null) {
      return EngineResult.accepted("NORMAL_SECTOR_ALLOWED", List.of());
    }
    boolean unlocked =
        runState.isGateUnlocked(runKey, secretGate.hiddenWarpGateId())
            || runState.isSecretSectorUnlocked(runKey, targetSectorId);
    if (!unlocked) {
      FairPlayReportBridge.checkProtocolMessage(db, session, Scene.STAGE, Scene.STAGE, 1L, 0L);
      return EngineResult.rejected("SECRET_GATE_LOCKED");
    }
    return EngineResult.accepted("SECRET_SECTOR_ALLOWED", List.of());
  }

  public EngineResult onIntrusionRequest(
      Database db,
      Session session,
      String partySharedRunId,
      String stageId,
      String sectorId,
      String requestedId) {
    if (stageId == null || stageId.isBlank()) {
      return EngineResult.rejected("NOT_IN_COMBAT_STAGE");
    }
    IntrusionRule rule = catalog.findIntrusion(stageId, requestedId);
    if (rule == null) {
      return EngineResult.rejected("INTRUSION_RULE_NOT_FOUND");
    }
    String runKey = L016SharedRunState.resolveRunKey(partySharedRunId, session);
    if (!runState.tryTriggerIntrusion(runKey, rule.intrusionId())) {
      return EngineResult.rejected("INTRUSION_ALREADY_TRIGGERED");
    }
    try {
      if (db != null
          && !ledger.recordEventClaim(
              db, runKey, sectorId, EVENT_INTRUSION, rule.intrusionId(), characterIdOf(session))) {
        runState.rollbackIntrusionTriggered(runKey, rule.intrusionId());
        return EngineResult.rejected("INTRUSION_ALREADY_CLAIMED_IN_LEDGER");
      }
    } catch (RuntimeException ex) {
      runState.rollbackIntrusionTriggered(runKey, rule.intrusionId());
      throw ex;
    }
    int hash = L016ProtocolCodec.hashIntrusionId(rule.intrusionId());
    Packet notify = L016ProtocolCodec.encodeNotifyIntrusion(hash);
    Packet spawn =
        L016ProtocolCodec.encodeCreateIntrusionNpc(
            rule.npcId(),
            sectorId,
            rule.npcSerial(),
            rule.spawnX(),
            rule.spawnZ(),
            rule.maxHp(),
            rule.level());
    return EngineResult.accepted("INTRUSION_SPAWNED", List.of(notify, spawn));
  }

  public EngineResult onIntrusionNpcKilled(
      Database db, Session session, String partySharedRunId, String stageId, String sectorId,
      int npcSerial, float x, float y, float z) {
    return onIntrusionNpcKilled(
        db, session, partySharedRunId, stageId, sectorId, npcSerial, x, y, z, null);
  }

  public EngineResult onIntrusionNpcKilled(
      Database db, Session session, String partySharedRunId, String stageId, String sectorId,
      int npcSerial, float x, float y, float z, List<MemberLootTarget> recipients) {
    IntrusionRule rule = catalog.findIntrusionBySerial(stageId, npcSerial);
    if (rule == null) {
      return EngineResult.rejected("UNKNOWN_INTRUSION_NPC");
    }
    String runKey = L016SharedRunState.resolveRunKey(partySharedRunId, session);
    if (!runState.tryRewardIntrusion(runKey, rule.intrusionId())) {
      return EngineResult.rejected("INTRUSION_NOT_TRIGGERED_OR_ALREADY_REWARDED");
    }
    try {
      EngineResult settled =
          settleLedgerLoot(db, session, runKey, sectorId, EVENT_INTRUSION_DROP,
              rule.intrusionId(), npcSerial, x, y, z, rule.drops(), recipients);
      if (!settled.accepted()) {
        runState.rollbackIntrusionRewarded(runKey, rule.intrusionId());
      }
      return settled;
    } catch (RuntimeException ex) {
      runState.rollbackIntrusionRewarded(runKey, rule.intrusionId());
      throw ex;
    }
  }

  public EngineResult onChestOpen(
      Database db, Session session, String partySharedRunId, String stageId, String sectorId,
      String chestId, float playerX, float playerY, float playerZ) {
    return onChestOpen(
        db, session, partySharedRunId, stageId, sectorId, chestId, playerX, playerY, playerZ, null);
  }

  public EngineResult onChestOpen(
      Database db, Session session, String partySharedRunId, String stageId, String sectorId,
      String chestId, float playerX, float playerY, float playerZ,
      List<MemberLootTarget> recipients) {
    ChestRule rule = catalog.findChest(stageId, sectorId, chestId);
    if (rule == null) {
      FairPlayReportBridge.checkProtocolMessage(db, session, Scene.STAGE, Scene.STAGE, 1L, 0L);
      return EngineResult.rejected("UNKNOWN_CHEST");
    }
    String runKey = L016SharedRunState.resolveRunKey(partySharedRunId, session);
    boolean unlocked =
        runState.isGateUnlocked(runKey, rule.requiredGateId())
            || runState.isSecretSectorUnlocked(runKey, sectorId);
    if (!unlocked) {
      FairPlayReportBridge.checkProtocolMessage(db, session, Scene.STAGE, Scene.STAGE, 1L, 0L);
      return EngineResult.rejected("SECRET_ROOM_LOCKED");
    }
    if (!rule.interactionArea().contains(playerX, playerZ)) {
      FairPlayReportBridge.checkProtocolMessage(db, session, Scene.STAGE, Scene.STAGE, 1L, 0L);
      return EngineResult.rejected("CHEST_OUT_OF_RANGE");
    }
    if (!runState.tryClaimChest(runKey, sectorId, chestId)) {
      FairPlayReportBridge.checkProtocolMessage(db, session, Scene.STAGE, Scene.STAGE, 1L, 0L);
      return EngineResult.rejected("CHEST_ALREADY_OPENED");
    }
    try {
      EngineResult settled =
          settleLedgerLoot(
              db,
              session,
              runKey,
              sectorId,
              EVENT_CHEST,
              chestId,
              rule.sourceSerial(),
              playerX,
              playerY,
              playerZ,
              rule.drops(),
              recipients);
      if (!settled.accepted()) {
        FairPlayReportBridge.checkProtocolMessage(db, session, Scene.STAGE, Scene.STAGE, 1L, 0L);
      }
      return settled;
    } catch (RuntimeException ex) {
      runState.rollbackChestClaim(runKey, sectorId, chestId);
      throw ex;
    }
  }

  private EngineResult settleLedgerLoot(
      Database db, Session session, String runKey, String sectorId, String eventType,
      String targetId, int sourceSerial, float x, float y, float z,
      List<L016StageEasterEggCatalog.LootEntry> entries, List<MemberLootTarget> recipients) {
    long openerCharId = characterIdOf(session);
    String lootRunId = lootRunIdOf(runKey, session);
    ClaimRequest req =
        new ClaimRequest(runKey, lootRunId, sectorId, eventType, targetId, openerCharId,
            sourceSerial, x, y, z, recipients);
    ClaimOutcome outcome = ledger.claimAndPersistDrops(db, req, entries);
    if (!outcome.claimed()) {
      return EngineResult.rejected("ALREADY_CLAIMED_IN_LEDGER");
    }
    List<PersistedDrop> openerDrops = outcome.dropsForCharacter(openerCharId);
    List<PersistedDrop> wireSource = openerDrops.isEmpty() ? outcome.drops() : openerDrops;
    List<L016ProtocolCodec.GroundDropSpec> specs = new ArrayList<>(wireSource.size());
    for (PersistedDrop drop : wireSource) {
      specs.add(drop.toWireSpec());
    }
    int ownerSerial = session == null ? 0 : session.playerSerial();
    Packet dropPacket = L016ProtocolCodec.encodeGroundDrops(ownerSerial, specs);
    return EngineResult.accepted("LOOT_SETTLED", List.of(dropPacket), outcome.drops());
  }

  private boolean persistPlateUnlock(
      Database db, String runKey, String sectorId, PressurePlateRule rule, Session session) {
    if (db == null) {
      return true;
    }
    try {
      boolean recorded =
          ledger.recordEventClaim(
              db, runKey, sectorId, EVENT_PLATE, rule.eventId(), characterIdOf(session));
      if (!recorded) {
        runState.rollbackPlateDoor(
            runKey, sectorId, rule.eventId(), rule.warpGateId(), rule.doorBlocker().id());
      }
      return recorded;
    } catch (RuntimeException ex) {
      runState.rollbackPlateDoor(
          runKey, sectorId, rule.eventId(), rule.warpGateId(), rule.doorBlocker().id());
      throw ex;
    }
  }

  private boolean hitsClosedSecretDoor(
      String runKey,
      List<PressurePlateRule> plates,
      float fromX,
      float fromY,
      float fromZ,
      float toX,
      float toY,
      float toZ) {
    List<SweptColliderCCD.Box> activeBlockers = new ArrayList<>();
    for (PressurePlateRule rule : plates) {
      if (!runState.isDoorBlockerRemoved(runKey, rule.doorBlocker().id())) {
        activeBlockers.add(rule.doorBlocker());
      }
    }
    if (activeBlockers.isEmpty()) {
      return false;
    }
    Vec origin = new Vec(fromX, fromY, fromZ);
    Vec delta = new Vec((double) toX - fromX, (double) toY - fromY, (double) toZ - fromZ);
    return SweptColliderCCD.first(origin, delta, PLAYER_HALF_EXTENT, activeBlockers) != null;
  }

  private static long characterIdOf(Session session) {
    return session == null ? 1L : Math.max(1L, session.characterId());
  }

  private static String lootRunIdOf(String sharedRunId, Session session) {
    if (session != null && session.dungeonRunId() != null && !session.dungeonRunId().isBlank()) {
      return session.dungeonRunId().trim();
    }
    return sharedRunId;
  }
}
