// 【模块职责】协调共享密室无锁 CAS 门禁/宝箱状态机、SQLite 幂等账本事务、掉落分配、全队广播与风控上报。
// 【上游入口与下游输出】L016SecretRoomRouter 与测试入口调用；下游复用 PartyDungeonSync、FairPlayReportBridge 与 L016 账本/广播组件。
// 【线程模型与不变量】无阻塞房间锁；严禁持 Party 锁写库或发包；事务异常原子回退 CLAIMING->UNLOCKED；运行结束与 TTL 双重回收。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更状态跃迁、回退或风控口径后必须复跑 L016PartyConcurrentLootTest。

package org.jfzr.expansion.l016;

import java.sql.Connection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016SharedRoomState.ChestClaimRecord;
import org.jfzr.expansion.l016.L016SharedRoomState.ChestState;
import org.jfzr.expansion.l016.L016SharedRoomState.DoorState;
import org.jfzr.expansion.l016.L016SharedRunKeyResolver.ResolvedRunKey;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.ChestRule;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.LootEntry;
import org.jfzr.expansion.l016.L016StageEasterEggCatalog.Rect2D;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Lock-free CAS coordinator backed by SQLite idempotency ledger and party-wide broadcasts. */
public final class L016SecretRoomCoordinator implements PartyDungeonSync.DungeonEventListener {
  private static final Logger log = LoggerFactory.getLogger(L016SecretRoomCoordinator.class);
  public static final long DEFAULT_ROOM_TTL_NS = 30L * 60_000_000_000L;
  public static final float DEFAULT_POSITION_TOLERANCE = 4.5F;
  private static final long SWEEP_INTERVAL_NS = 60_000_000_000L;

  public enum DoorStatus {
    UNLOCKED_NOW,
    ALREADY_UNLOCKED,
    REJECTED_NO_RUN,
    REJECTED_INVALID_INPUT
  }

  public record DoorTriggerResult(
      DoorStatus status, String sharedRunKey, String sectorId, int broadcastedCount) {}

  public enum ChestStatus {
    CLAIMED_NOW,
    ALREADY_CLAIMED,
    REJECTED_DOOR_LOCKED,
    REJECTED_NO_RUN,
    REJECTED_INVALID_INPUT,
    FAILED_ROLLED_BACK
  }

  public record ChestOpenRequest(String sectorId, String chestId, String itemId, int quantity) {}

  public record ChestOpenResult(
      ChestStatus status,
      String sharedRunKey,
      String sectorId,
      String chestId,
      int openerCharId,
      PartyDungeonSync.DropAssignment dropAssignment,
      int broadcastedCount) {}

  @FunctionalInterface
  public interface RewardSettlementCallback {
    void settle(Connection conn, ResolvedRunKey runKey, ChestOpenRequest request, Session opener)
        throws Exception;
  }

  private final Database database;
  private final PartyRuntimeService partyService;
  private final L016ChestLedgerStore ledgerStore;
  private final L016PartyRoomBroadcaster broadcaster;
  private final L016StageEasterEggCatalog catalog;
  private final RewardSettlementCallback defaultRewardCallback;
  private final L016RunMembershipRegistry membershipRegistry;
  private final LongSupplier clockNs;
  private final LongSupplier clockMs;
  private final long roomTtlNs;
  private final float positionTolerance;
  private final ConcurrentHashMap<String, L016SharedRoomState> rooms = new ConcurrentHashMap<>();
  private final AtomicLong lastSweepNs = new AtomicLong(0L);

  public L016SecretRoomCoordinator(
      Database database,
      PartyRuntimeService partyService,
      L016ChestLedgerStore ledgerStore,
      L016PartyRoomBroadcaster broadcaster) {
    this(
        database,
        partyService,
        ledgerStore,
        broadcaster,
        System::nanoTime,
        System::currentTimeMillis,
        DEFAULT_ROOM_TTL_NS);
  }

  public L016SecretRoomCoordinator(
      Database database,
      PartyRuntimeService partyService,
      L016ChestLedgerStore ledgerStore,
      L016PartyRoomBroadcaster broadcaster,
      LongSupplier clockNs,
      LongSupplier clockMs,
      long roomTtlNs) {
    this(
        database,
        partyService,
        ledgerStore,
        broadcaster,
        null,
        null,
        null,
        clockNs,
        clockMs,
        roomTtlNs,
        DEFAULT_POSITION_TOLERANCE);
  }

  public L016SecretRoomCoordinator(
      Database database,
      PartyRuntimeService partyService,
      L016ChestLedgerStore ledgerStore,
      L016PartyRoomBroadcaster broadcaster,
      L016StageEasterEggCatalog catalog,
      RewardSettlementCallback defaultRewardCallback) {
    this(
        database,
        partyService,
        ledgerStore,
        broadcaster,
        catalog,
        defaultRewardCallback,
        null,
        System::nanoTime,
        System::currentTimeMillis,
        DEFAULT_ROOM_TTL_NS,
        DEFAULT_POSITION_TOLERANCE);
  }

  public L016SecretRoomCoordinator(
      Database database,
      PartyRuntimeService partyService,
      L016ChestLedgerStore ledgerStore,
      L016PartyRoomBroadcaster broadcaster,
      L016StageEasterEggCatalog catalog,
      RewardSettlementCallback defaultRewardCallback,
      L016RunMembershipRegistry membershipRegistry,
      LongSupplier clockNs,
      LongSupplier clockMs,
      long roomTtlNs,
      float positionTolerance) {
    this.database = database;
    this.partyService = partyService;
    this.ledgerStore = ledgerStore == null ? new L016ChestLedgerStore() : ledgerStore;
    this.broadcaster = broadcaster;
    this.catalog = catalog;
    this.defaultRewardCallback = defaultRewardCallback;
    this.clockNs = clockNs == null ? System::nanoTime : clockNs;
    this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    this.roomTtlNs = roomTtlNs > 0L ? roomTtlNs : DEFAULT_ROOM_TTL_NS;
    this.positionTolerance =
        Float.isFinite(positionTolerance) && positionTolerance >= 0.0F
            ? positionTolerance
            : DEFAULT_POSITION_TOLERANCE;
    this.membershipRegistry =
        membershipRegistry != null
            ? membershipRegistry
            : new L016RunMembershipRegistry(this.clockNs, this.roomTtlNs);
  }

  public DoorTriggerResult triggerSecretDoor(Session session, String sectorId) {
    if (sectorId == null || sectorId.isBlank()) {
      return new DoorTriggerResult(DoorStatus.REJECTED_INVALID_INPUT, "", "", 0);
    }
    ResolvedRunKey runKey =
        L016SharedRunKeyResolver.resolve(partyService, session, membershipRegistry);
    if (runKey == null) {
      return new DoorTriggerResult(DoorStatus.REJECTED_NO_RUN, "", sectorId, 0);
    }
    L016SharedRoomState room = acquireRoom(runKey.sharedRunKey());
    AtomicReference<DoorState> slot = room.doorSlot(sectorId);
    if (!slot.compareAndSet(DoorState.LOCKED, DoorState.UNLOCKED)) {
      return new DoorTriggerResult(DoorStatus.ALREADY_UNLOCKED, runKey.sharedRunKey(), sectorId, 0);
    }
    int sent =
        broadcaster == null
            ? 0
            : broadcaster.broadcastDoorUnlocked(partyService, runKey, session, sectorId);
    return new DoorTriggerResult(DoorStatus.UNLOCKED_NOW, runKey.sharedRunKey(), sectorId, sent);
  }

  public ChestOpenResult openSecretChest(
      Session session, ChestOpenRequest request, RewardSettlementCallback rewardCallback) {
    if (!isValidRequest(request, catalog != null)) {
      if (session != null) {
        reportProtocolAnomaly(session, 1);
      }
      return rejectedChest(ChestStatus.REJECTED_INVALID_INPUT, "", request, session);
    }
    ResolvedRunKey runKey =
        L016SharedRunKeyResolver.resolve(partyService, session, membershipRegistry);
    if (runKey == null) {
      if (session != null) {
        reportProtocolAnomaly(session, 1);
      }
      return rejectedChest(ChestStatus.REJECTED_NO_RUN, "", request, session);
    }
    ChestOpenRequest effectiveRequest = request;
    if (catalog != null) {
      effectiveRequest = resolveAuthoritativeRequest(session, runKey, request);
      if (effectiveRequest == null) {
        reportProtocolAnomaly(session, 1);
        return rejectedChest(
            ChestStatus.REJECTED_INVALID_INPUT, runKey.sharedRunKey(), request, session);
      }
    }
    L016SharedRoomState room = acquireRoom(runKey.sharedRunKey());
    if (!room.isDoorUnlocked(effectiveRequest.sectorId())) {
      reportProtocolAnomaly(session, room.incrementReplayCount(session.characterId()));
      return rejectedChest(
          ChestStatus.REJECTED_DOOR_LOCKED, runKey.sharedRunKey(), effectiveRequest, session);
    }
    AtomicReference<ChestState> chestSlot =
        room.chestSlot(effectiveRequest.sectorId(), effectiveRequest.chestId());
    chestSlot.compareAndSet(ChestState.LOCKED, ChestState.UNLOCKED);
    if (!chestSlot.compareAndSet(ChestState.UNLOCKED, ChestState.CLAIMING)) {
      if (chestSlot.get() == ChestState.CLAIMED) {
        reportProtocolAnomaly(session, room.incrementReplayCount(session.characterId()));
      }
      return rejectedChest(
          ChestStatus.ALREADY_CLAIMED, runKey.sharedRunKey(), effectiveRequest, session);
    }
    RewardSettlementCallback effectiveCallback =
        rewardCallback != null ? rewardCallback : defaultRewardCallback;
    return settleWinningClaim(session, runKey, room, chestSlot, effectiveRequest, effectiveCallback);
  }

  private ChestOpenRequest resolveAuthoritativeRequest(
      Session session, ResolvedRunKey runKey, ChestOpenRequest request) {
    if (session == null || runKey == null || request == null) {
      return null;
    }
    String stageId = session.currentStage();
    String combatSector = session.combatSector();
    if (stageId == null || stageId.isBlank() || combatSector == null || combatSector.isBlank()) {
      return null;
    }
    if (!combatSector.equals(request.sectorId())) {
      return null;
    }
    if (runKey.partyMode()
        && runKey.stageId() != null
        && !runKey.stageId().isBlank()
        && !runKey.stageId().equals(stageId)) {
      return null;
    }
    ChestRule rule = catalog.findChest(stageId, request.sectorId(), request.chestId());
    if (rule == null || !isWithinInteractionArea(rule.interactionArea(), session.scenePosition())) {
      return null;
    }
    LootEntry primaryDrop = selectPrimaryDrop(rule);
    if (primaryDrop == null) {
      return null;
    }
    return new ChestOpenRequest(
        request.sectorId(), request.chestId(), primaryDrop.itemId(), primaryDrop.count());
  }

  private boolean isWithinInteractionArea(Rect2D area, float[] pos) {
    if (area == null || pos == null || pos.length < 3) {
      return false;
    }
    float x = pos[0];
    float z = pos[2];
    if (!Float.isFinite(x) || !Float.isFinite(z)) {
      return false;
    }
    return x >= area.minX() - positionTolerance
        && x <= area.maxX() + positionTolerance
        && z >= area.minZ() - positionTolerance
        && z <= area.maxZ() + positionTolerance;
  }

  public static LootEntry selectPrimaryDrop(ChestRule rule) {
    if (rule == null || rule.drops() == null || rule.drops().isEmpty()) {
      return null;
    }
    List<LootEntry> drops = rule.drops();
    LootEntry fallback = null;
    for (LootEntry entry : drops) {
      if (entry == null
          || entry.itemId() == null
          || entry.itemId().isBlank()
          || entry.count() <= 0) {
        continue;
      }
      if (fallback == null) {
        fallback = entry;
      }
      if (!"Gold".equals(entry.itemId())) {
        return entry;
      }
    }
    return fallback;
  }

  private ChestOpenResult settleWinningClaim(
      Session session,
      ResolvedRunKey runKey,
      L016SharedRoomState room,
      AtomicReference<ChestState> chestSlot,
      ChestOpenRequest request,
      RewardSettlementCallback rewardCallback) {
    String dropId = buildDropId(runKey.sharedRunKey(), request.sectorId(), request.chestId());
    String lootRuleName = resolveLootRuleName(runKey);
    L016ChestLedgerStore.LedgerEntry entry =
        new L016ChestLedgerStore.LedgerEntry(
            runKey.sharedRunKey(),
            request.sectorId(),
            request.chestId(),
            session.characterId(),
            runKey.partySerial(),
            dropId,
            lootRuleName,
            clockMs.getAsLong());
    try {
      // Phase 1: DB write transaction only (zero PartyDungeonSync lock nesting).
      L016ChestLedgerStore.InsertOutcome outcome =
          ledgerStore.insertAndSettle(
              database,
              entry,
              conn -> executeDbSettlement(conn, runKey, request, session, rewardCallback));
      if (!outcome.inserted()) {
        chestSlot.set(ChestState.CLAIMED);
        return rejectedChest(ChestStatus.ALREADY_CLAIMED, runKey.sharedRunKey(), request, session);
      }
    } catch (Exception ex) {
      chestSlot.compareAndSet(ChestState.CLAIMING, ChestState.UNLOCKED);
      log.warn(
          "[l016] chest ledger transaction rolled back for run={} sector={} chest={}: {}",
          runKey.sharedRunKey(),
          request.sectorId(),
          request.chestId(),
          ex.getMessage());
      return rejectedChest(ChestStatus.FAILED_ROLLED_BACK, runKey.sharedRunKey(), request, session);
    }
    // Phase 2: Post-commit memory state & PartyDungeonSync drop assignment outside DB WriteTxn.
    PartyDungeonSync.DropAssignment dropAssignment = null;
    if (runKey.partyMode() && partyService != null && partyService.dungeonSync() != null) {
      dropAssignment =
          partyService
              .dungeonSync()
              .assignDrop(
                  runKey.partySerial(),
                  dropId,
                  request.itemId(),
                  request.quantity(),
                  session.characterId());
    }
    return finalizeClaimedChest(session, runKey, room, chestSlot, request, dropId, dropAssignment);
  }

  private void executeDbSettlement(
      Connection conn,
      ResolvedRunKey runKey,
      ChestOpenRequest request,
      Session opener,
      RewardSettlementCallback rewardCallback)
      throws Exception {
    if (conn == null || runKey == null || request == null || opener == null) {
      throw new IllegalStateException("invalid settlement context");
    }
    if (rewardCallback != null) {
      rewardCallback.settle(conn, runKey, request, opener);
    }
  }

  private ChestOpenResult finalizeClaimedChest(
      Session session,
      ResolvedRunKey runKey,
      L016SharedRoomState room,
      AtomicReference<ChestState> chestSlot,
      ChestOpenRequest request,
      String dropId,
      PartyDungeonSync.DropAssignment dropAssignment) {
    chestSlot.set(ChestState.CLAIMED);
    int ownerCharId =
        dropAssignment == null ? session.characterId() : dropAssignment.ownerCharId();
    ChestClaimRecord claim =
        new ChestClaimRecord(
            request.sectorId(),
            request.chestId(),
            session.characterId(),
            ownerCharId,
            dropId,
            request.itemId(),
            request.quantity());
    room.recordClaim(claim);
    int sent =
        broadcaster == null
            ? 0
            : broadcaster.broadcastChestClaimed(partyService, runKey, session, claim);
    return new ChestOpenResult(
        ChestStatus.CLAIMED_NOW,
        runKey.sharedRunKey(),
        request.sectorId(),
        request.chestId(),
        session.characterId(),
        dropAssignment,
        sent);
  }

  private void reportProtocolAnomaly(Session session, int replayCount) {
    FairPlayReportBridge.checkProtocolMessage(
        database,
        session,
        EconomyAndProtocolValidator.Scene.STAGE,
        EconomyAndProtocolValidator.Scene.STAGE,
        replayCount,
        0L);
  }

  private String resolveLootRuleName(ResolvedRunKey runKey) {
    if (!runKey.partyMode() || partyService == null) {
      return "SOLO";
    }
    PartyDungeonSync.RunSnapshot snap = partyService.dungeonSync().snapshot(runKey.partySerial());
    if (snap == null || snap.lootRule() == null) {
      return "PARTY";
    }
    return snap.lootRule().name();
  }

  private L016SharedRoomState acquireRoom(String sharedRunKey) {
    long nowNs = clockNs.getAsLong();
    maybeSweepExpired(nowNs);
    L016SharedRoomState room =
        rooms.computeIfAbsent(sharedRunKey, key -> new L016SharedRoomState(key, nowNs));
    room.touch(nowNs);
    return room;
  }

  private void maybeSweepExpired(long nowNs) {
    membershipRegistry.maybeSweepExpired(nowNs);
    long previous = lastSweepNs.get();
    if (nowNs - previous < SWEEP_INTERVAL_NS) {
      return;
    }
    if (!lastSweepNs.compareAndSet(previous, nowNs)) {
      return;
    }
    rooms.entrySet().removeIf(e -> nowNs - e.getValue().lastActivityAtNs() >= roomTtlNs);
  }

  @Override
  public void onRunStarted(PartyDungeonSync.RunSnapshot run) {
    if (run == null || run.runId() == null || run.runId().isBlank()) {
      return;
    }
    membershipRegistry.bindPartyMembers(run);
  }

  @Override
  public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
    if (run != null && run.runId() != null && !run.runId().isBlank()) {
      membershipRegistry.bindPartyMembers(run);
      membershipRegistry.markRunCompleted(run.partySerial(), run.runId());
    }
    evictRun(run);
  }

  @Override
  public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
    if (run != null && run.runId() != null && !run.runId().isBlank()) {
      membershipRegistry.bindPartyMembers(run);
      membershipRegistry.markRunCompleted(run.partySerial(), run.runId());
    }
    evictRun(run);
  }

  public void evictRun(PartyDungeonSync.RunSnapshot run) {
    if (run == null || run.runId() == null || run.runId().isBlank()) {
      return;
    }
    rooms.remove(L016SharedRunKeyResolver.partyRunKey(run.partySerial(), run.runId()));
  }

  public void evictSharedRunKey(String sharedRunKey) {
    if (sharedRunKey != null && !sharedRunKey.isBlank()) {
      rooms.remove(sharedRunKey);
    }
  }

  public int activeRoomCount() {
    return rooms.size();
  }

  public DoorState doorState(String sharedRunKey, String sectorId) {
    L016SharedRoomState room = rooms.get(sharedRunKey);
    return room == null ? DoorState.LOCKED : room.doorState(sectorId);
  }

  public ChestState chestState(String sharedRunKey, String sectorId, String chestId) {
    L016SharedRoomState room = rooms.get(sharedRunKey);
    return room == null ? ChestState.LOCKED : room.chestState(sectorId, chestId);
  }

  public L016ChestLedgerStore ledgerStore() {
    return ledgerStore;
  }

  public L016RunMembershipRegistry membershipRegistry() {
    return membershipRegistry;
  }

  public static String buildDropId(String sharedRunKey, String sectorId, String chestId) {
    return "l016:" + sharedRunKey + ":" + sectorId + ":" + chestId;
  }

  private static boolean isValidRequest(ChestOpenRequest request, boolean authoritativeCatalog) {
    if (request == null
        || request.sectorId() == null
        || request.sectorId().isBlank()
        || request.chestId() == null
        || request.chestId().isBlank()) {
      return false;
    }
    if (authoritativeCatalog) {
      return true;
    }
    return request.itemId() != null && !request.itemId().isBlank() && request.quantity() > 0;
  }

  private static ChestOpenResult rejectedChest(
      ChestStatus status, String sharedRunKey, ChestOpenRequest request, Session session) {
    String sector = request == null ? "" : request.sectorId();
    String chest = request == null ? "" : request.chestId();
    int charId = session == null ? 0 : session.characterId();
    return new ChestOpenResult(status, sharedRunKey, sector, chest, charId, null, 0);
  }
}
