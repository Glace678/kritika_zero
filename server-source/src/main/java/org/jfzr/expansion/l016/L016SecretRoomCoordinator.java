// 【模块职责】协调共享密室无锁 CAS 门禁/宝箱状态机、SQLite 幂等账本事务、掉落分配、全队广播与风控上报。
// 【上游入口与下游输出】L016SecretRoomRouter 与测试入口调用；下游复用 PartyDungeonSync、FairPlayReportBridge 与 L016 账本/广播组件。
// 【线程模型与不变量】无阻塞房间锁；严禁持 Party 锁写库或发包；事务异常原子回退 CLAIMING->UNLOCKED；运行结束与 TTL 双重回收。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更状态跃迁、回退或风控口径后必须复跑 L016PartyConcurrentLootTest。

package org.jfzr.expansion.l016;

import java.sql.Connection;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.expansion.l016.L016SharedRoomState.ChestClaimRecord;
import org.jfzr.expansion.l016.L016SharedRoomState.ChestState;
import org.jfzr.expansion.l016.L016SharedRoomState.DoorState;
import org.jfzr.expansion.l016.L016SharedRunKeyResolver.ResolvedRunKey;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.UniversalStageCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Lock-free CAS coordinator backed by SQLite idempotency ledger and party-wide broadcasts. */
public final class L016SecretRoomCoordinator implements PartyDungeonSync.DungeonEventListener {
  private static final Logger log = LoggerFactory.getLogger(L016SecretRoomCoordinator.class);
  public static final long DEFAULT_ROOM_TTL_NS = 30L * 60_000_000_000L;
  public static final int DEFAULT_MAX_ACTIVE_ROOMS = 4096;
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

  @FunctionalInterface
  public interface SectorValidator {
    boolean isValidSector(Session session, String sectorId);
  }

  public static final SectorValidator DEFAULT_SECTOR_VALIDATOR =
      L016SecretRoomCoordinator::isDefaultValidSector;

  private final Database database;
  private final PartyRuntimeService partyService;
  private final L016ChestLedgerStore ledgerStore;
  private final L016PartyRoomBroadcaster broadcaster;
  private final LongSupplier clockNs;
  private final LongSupplier clockMs;
  private final long roomTtlNs;
  private final long sweepIntervalNs;
  private final SectorValidator sectorValidator;
  private final int maxActiveRooms;
  private final int maxDoorSlots;
  private final int maxChestSlots;
  private final int maxReplayEntries;
  private final ConcurrentHashMap<String, L016SharedRoomState> rooms = new ConcurrentHashMap<>();
  private final AtomicLong lastSweepNs = new AtomicLong(Long.MIN_VALUE);

  public L016SecretRoomCoordinator(
      Database database,
      PartyRuntimeService partyService,
      L016ChestLedgerStore ledgerStore,
      L016PartyRoomBroadcaster broadcaster) {
    this(
        database, partyService, ledgerStore, broadcaster,
        System::nanoTime, System::currentTimeMillis, DEFAULT_ROOM_TTL_NS);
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
        database, partyService, ledgerStore, broadcaster,
        clockNs, clockMs, roomTtlNs, DEFAULT_SECTOR_VALIDATOR, DEFAULT_MAX_ACTIVE_ROOMS);
  }

  public L016SecretRoomCoordinator(
      Database database,
      PartyRuntimeService partyService,
      L016ChestLedgerStore ledgerStore,
      L016PartyRoomBroadcaster broadcaster,
      LongSupplier clockNs,
      LongSupplier clockMs,
      long roomTtlNs,
      SectorValidator sectorValidator,
      int maxActiveRooms) {
    this(
        database, partyService, ledgerStore, broadcaster, clockNs, clockMs, roomTtlNs,
        sectorValidator, maxActiveRooms,
        L016SharedRoomState.DEFAULT_MAX_DOOR_SLOTS,
        L016SharedRoomState.DEFAULT_MAX_CHEST_SLOTS,
        L016SharedRoomState.DEFAULT_MAX_REPLAY_ENTRIES);
  }

  public L016SecretRoomCoordinator(
      Database database,
      PartyRuntimeService partyService,
      L016ChestLedgerStore ledgerStore,
      L016PartyRoomBroadcaster broadcaster,
      LongSupplier clockNs,
      LongSupplier clockMs,
      long roomTtlNs,
      SectorValidator sectorValidator,
      int maxActiveRooms,
      int maxDoorSlots,
      int maxChestSlots,
      int maxReplayEntries) {
    this.database = database;
    this.partyService = partyService;
    this.ledgerStore = ledgerStore == null ? new L016ChestLedgerStore() : ledgerStore;
    this.broadcaster = broadcaster;
    this.clockNs = clockNs == null ? System::nanoTime : clockNs;
    this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
    this.roomTtlNs = roomTtlNs > 0L ? roomTtlNs : DEFAULT_ROOM_TTL_NS;
    this.sweepIntervalNs = Math.min(SWEEP_INTERVAL_NS, Math.max(1L, this.roomTtlNs / 2L));
    this.sectorValidator = sectorValidator == null ? DEFAULT_SECTOR_VALIDATOR : sectorValidator;
    this.maxActiveRooms = maxActiveRooms > 0 ? maxActiveRooms : DEFAULT_MAX_ACTIVE_ROOMS;
    this.maxDoorSlots = maxDoorSlots > 0 ? maxDoorSlots : L016SharedRoomState.DEFAULT_MAX_DOOR_SLOTS;
    this.maxChestSlots =
        maxChestSlots > 0 ? maxChestSlots : L016SharedRoomState.DEFAULT_MAX_CHEST_SLOTS;
    this.maxReplayEntries =
        maxReplayEntries > 0 ? maxReplayEntries : L016SharedRoomState.DEFAULT_MAX_REPLAY_ENTRIES;
  }

  public DoorTriggerResult triggerSecretDoor(Session session, String sectorId) {
    if (sectorId == null || sectorId.isBlank() || !sectorValidator.isValidSector(session, sectorId)) {
      return new DoorTriggerResult(DoorStatus.REJECTED_INVALID_INPUT, "", "", 0);
    }
    ResolvedRunKey runKey = L016SharedRunKeyResolver.resolve(partyService, session);
    if (runKey == null) {
      return new DoorTriggerResult(DoorStatus.REJECTED_NO_RUN, "", sectorId, 0);
    }
    L016SharedRoomState room = acquireRoom(runKey.sharedRunKey());
    AtomicReference<DoorState> slot = room.tryAcquireDoorSlot(sectorId);
    if (slot == null) {
      return new DoorTriggerResult(DoorStatus.REJECTED_INVALID_INPUT, runKey.sharedRunKey(), sectorId, 0);
    }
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
    if (!isValidRequest(request) || !sectorValidator.isValidSector(session, request.sectorId())) {
      return rejectedChest(ChestStatus.REJECTED_INVALID_INPUT, "", request, session);
    }
    ResolvedRunKey runKey = L016SharedRunKeyResolver.resolve(partyService, session);
    if (runKey == null) {
      return rejectedChest(ChestStatus.REJECTED_NO_RUN, "", request, session);
    }
    L016SharedRoomState room = acquireRoom(runKey.sharedRunKey());
    if (!room.isDoorUnlocked(request.sectorId())) {
      reportProtocolAnomaly(session, room.incrementReplayCount(session.characterId()));
      return rejectedChest(
          ChestStatus.REJECTED_DOOR_LOCKED, runKey.sharedRunKey(), request, session);
    }
    AtomicReference<ChestState> chestSlot =
        room.tryAcquireChestSlot(request.sectorId(), request.chestId());
    if (chestSlot == null) {
      return rejectedChest(
          ChestStatus.REJECTED_INVALID_INPUT, runKey.sharedRunKey(), request, session);
    }
    chestSlot.compareAndSet(ChestState.LOCKED, ChestState.UNLOCKED);
    if (!chestSlot.compareAndSet(ChestState.UNLOCKED, ChestState.CLAIMING)) {
      if (chestSlot.get() == ChestState.CLAIMED) {
        reportProtocolAnomaly(session, room.incrementReplayCount(session.characterId()));
      }
      return rejectedChest(ChestStatus.ALREADY_CLAIMED, runKey.sharedRunKey(), request, session);
    }
    return settleWinningClaim(session, runKey, room, chestSlot, request, rewardCallback);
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
    AtomicReference<PartyDungeonSync.DropAssignment> dropHolder = new AtomicReference<>();
    try {
      L016ChestLedgerStore.InsertOutcome outcome =
          ledgerStore.insertAndSettle(
              database,
              entry,
              conn ->
                  executeSettlement(
                      conn, runKey, request, session, dropId, rewardCallback, dropHolder));
      if (!outcome.inserted()) {
        chestSlot.set(ChestState.CLAIMED);
        return rejectedChest(ChestStatus.ALREADY_CLAIMED, runKey.sharedRunKey(), request, session);
      }
      return finalizeClaimedChest(session, runKey, room, chestSlot, request, dropId, dropHolder.get());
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
  }

  private void executeSettlement(
      Connection conn,
      ResolvedRunKey runKey,
      ChestOpenRequest request,
      Session opener,
      String dropId,
      RewardSettlementCallback rewardCallback,
      AtomicReference<PartyDungeonSync.DropAssignment> dropHolder)
      throws Exception {
    if (conn == null || runKey == null || request == null || opener == null) {
      throw new IllegalStateException("invalid settlement context");
    }
    if (rewardCallback != null) {
      rewardCallback.settle(conn, runKey, request, opener);
    }
    if (runKey.partyMode() && partyService != null) {
      PartyDungeonSync.DropAssignment assigned =
          partyService
              .dungeonSync()
              .assignDrop(
                  runKey.partySerial(),
                  dropId,
                  request.itemId(),
                  request.quantity(),
                  opener.characterId());
      dropHolder.set(assigned);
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
    if (!rooms.containsKey(sharedRunKey) && rooms.size() >= maxActiveRooms) {
      sweepExpired(nowNs);
      evictRoomsUntilBelow(maxActiveRooms, sharedRunKey);
    }
    L016SharedRoomState room =
        rooms.computeIfAbsent(
            sharedRunKey,
            key ->
                new L016SharedRoomState(
                    key, nowNs, maxDoorSlots, maxChestSlots, maxReplayEntries));
    room.touch(nowNs);
    if (rooms.size() > maxActiveRooms) {
      evictRoomsUntilBelow(maxActiveRooms + 1, sharedRunKey);
    }
    return room;
  }

  private void maybeSweepExpired(long nowNs) {
    long previous = lastSweepNs.get();
    if (previous == Long.MIN_VALUE) {
      lastSweepNs.compareAndSet(Long.MIN_VALUE, nowNs);
      return;
    }
    if (nowNs - previous < sweepIntervalNs) {
      return;
    }
    if (lastSweepNs.compareAndSet(previous, nowNs)) {
      sweepExpired(nowNs);
    }
  }

  private void sweepExpired(long nowNs) {
    rooms.entrySet().removeIf(e -> nowNs - e.getValue().lastActivityAtNs() >= roomTtlNs);
  }

  private void evictRoomsUntilBelow(int targetExclusive, String protectedKey) {
    L016BoundedMapSupport.evictOldestUntilBelow(
        rooms, maxActiveRooms, targetExclusive, protectedKey, L016SharedRoomState::lastActivityAtNs);
  }

  public static boolean isDefaultValidSector(Session session, String sectorId) {
    if (session == null || sectorId == null || sectorId.isBlank()) {
      return false;
    }
    WaveSpawner.View view = WaveSpawner.view();
    UniversalStageCatalog catalog = view == null ? null : view.catalog();
    if (catalog != null && !catalog.activeStages().isEmpty()) {
      String stageId = session.currentStage();
      if (stageId == null || stageId.isBlank()) {
        return false;
      }
      try {
        StageGraph graph = catalog.stage(stageId);
        return graph != null && graph.sectors().containsKey(sectorId);
      } catch (IllegalArgumentException ex) {
        log.warn(
            "[l016] Ambiguous stage ID during secret-room sector validation stage={} sector={}: {}",
            stageId,
            sectorId,
            ex.getMessage());
        return false;
      }
    }
    String combatSector = session.combatSector();
    return combatSector != null && !combatSector.isBlank() && combatSector.equals(sectorId);
  }

  @Override
  public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
    evictRun(run);
  }

  @Override
  public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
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

  public int doorSlotCount(String sharedRunKey) {
    L016SharedRoomState room = rooms.get(sharedRunKey);
    return room == null ? 0 : room.doorSlotCount();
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

  public static String buildDropId(String sharedRunKey, String sectorId, String chestId) {
    return "l016:" + sharedRunKey + ":" + sectorId + ":" + chestId;
  }

  private static boolean isValidRequest(ChestOpenRequest request) {
    return request != null
        && request.sectorId() != null
        && !request.sectorId().isBlank()
        && request.chestId() != null
        && !request.chestId().isBlank()
        && request.itemId() != null
        && !request.itemId().isBlank()
        && request.quantity() > 0;
  }

  private static ChestOpenResult rejectedChest(
      ChestStatus status, String sharedRunKey, ChestOpenRequest request, Session session) {
    String sector = request == null ? "" : request.sectorId();
    String chest = request == null ? "" : request.chestId();
    int charId = session == null ? 0 : session.characterId();
    return new ChestOpenResult(status, sharedRunKey, sector, chest, charId, null, 0);
  }
}
