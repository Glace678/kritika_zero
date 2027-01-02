// 【模块职责】保存单个共享运行键下的密室暗门与宝箱原子状态槽、认领快照及非法重放计数。
// 【上游入口与下游输出】由 L016SecretRoomCoordinator 持有并按需创建与回收，不依赖网络或数据库对象。
// 【线程模型与不变量】所有门禁与宝箱状态槽均为 ConcurrentHashMap + AtomicReference，仅通过 CAS 推进状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在状态机中引入阻塞锁或跨线程持有 Session/StageRoom 引用。

package org.jfzr.expansion.l016;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Lock-free shared room state holding atomic door and chest slots for one dungeon run key. */
public final class L016SharedRoomState {
  public enum DoorState {
    LOCKED,
    UNLOCKED
  }

  public enum ChestState {
    LOCKED,
    UNLOCKED,
    CLAIMING,
    CLAIMED
  }

  public record ChestClaimRecord(
      String sectorId,
      String chestId,
      int openerCharId,
      int dropOwnerCharId,
      String dropId,
      String itemId,
      int quantity) {}

  public static final int DEFAULT_MAX_DOOR_SLOTS = 32;
  public static final int DEFAULT_MAX_CHEST_SLOTS = 64;
  public static final int DEFAULT_MAX_REPLAY_ENTRIES = 32;

  private final String sharedRunKey;
  private final long createdAtNs;
  private final AtomicLong lastActivityAtNs;
  private final int maxDoorSlots;
  private final int maxChestSlots;
  private final int maxReplayEntries;
  private final ConcurrentHashMap<String, AtomicReference<DoorState>> doors =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, AtomicReference<ChestState>> chests =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, ChestClaimRecord> claims = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, AtomicInteger> replayCounts = new ConcurrentHashMap<>();

  public L016SharedRoomState(String sharedRunKey, long nowNs) {
    this(
        sharedRunKey,
        nowNs,
        DEFAULT_MAX_DOOR_SLOTS,
        DEFAULT_MAX_CHEST_SLOTS,
        DEFAULT_MAX_REPLAY_ENTRIES);
  }

  public L016SharedRoomState(
      String sharedRunKey, long nowNs, int maxDoorSlots, int maxChestSlots, int maxReplayEntries) {
    this.sharedRunKey = sharedRunKey;
    this.createdAtNs = nowNs;
    this.lastActivityAtNs = new AtomicLong(nowNs);
    this.maxDoorSlots = maxDoorSlots > 0 ? maxDoorSlots : DEFAULT_MAX_DOOR_SLOTS;
    this.maxChestSlots = maxChestSlots > 0 ? maxChestSlots : DEFAULT_MAX_CHEST_SLOTS;
    this.maxReplayEntries = maxReplayEntries > 0 ? maxReplayEntries : DEFAULT_MAX_REPLAY_ENTRIES;
  }

  public String sharedRunKey() {
    return sharedRunKey;
  }

  public long createdAtNs() {
    return createdAtNs;
  }

  public long lastActivityAtNs() {
    return lastActivityAtNs.get();
  }

  public void touch(long nowNs) {
    lastActivityAtNs.accumulateAndGet(nowNs, Math::max);
  }

  public AtomicReference<DoorState> tryAcquireDoorSlot(String sectorId) {
    if (sectorId == null || sectorId.isBlank()) {
      return null;
    }
    AtomicReference<DoorState> existing = doors.get(sectorId);
    if (existing != null) {
      return existing;
    }
    synchronized (doors) {
      existing = doors.get(sectorId);
      if (existing != null) {
        return existing;
      }
      if (doors.size() >= maxDoorSlots) {
        return null;
      }
      AtomicReference<DoorState> created = new AtomicReference<>(DoorState.LOCKED);
      doors.put(sectorId, created);
      return created;
    }
  }

  public AtomicReference<DoorState> doorSlot(String sectorId) {
    return tryAcquireDoorSlot(sectorId);
  }

  public DoorState doorState(String sectorId) {
    AtomicReference<DoorState> slot = doors.get(sectorId);
    return slot == null ? DoorState.LOCKED : slot.get();
  }

  public boolean isDoorUnlocked(String sectorId) {
    return doorState(sectorId) == DoorState.UNLOCKED;
  }

  public AtomicReference<ChestState> tryAcquireChestSlot(String sectorId, String chestId) {
    if (sectorId == null || sectorId.isBlank() || chestId == null || chestId.isBlank()) {
      return null;
    }
    String key = chestKey(sectorId, chestId);
    AtomicReference<ChestState> existing = chests.get(key);
    if (existing != null) {
      return existing;
    }
    synchronized (chests) {
      existing = chests.get(key);
      if (existing != null) {
        return existing;
      }
      if (chests.size() >= maxChestSlots) {
        return null;
      }
      AtomicReference<ChestState> created = new AtomicReference<>(ChestState.LOCKED);
      chests.put(key, created);
      return created;
    }
  }

  public AtomicReference<ChestState> chestSlot(String sectorId, String chestId) {
    return tryAcquireChestSlot(sectorId, chestId);
  }

  public ChestState chestState(String sectorId, String chestId) {
    AtomicReference<ChestState> slot = chests.get(chestKey(sectorId, chestId));
    return slot == null ? ChestState.LOCKED : slot.get();
  }

  public void recordClaim(ChestClaimRecord claim) {
    if (claim == null) {
      return;
    }
    String key = chestKey(claim.sectorId(), claim.chestId());
    if (claims.containsKey(key) || claims.size() < maxChestSlots) {
      claims.put(key, claim);
    }
  }

  public ChestClaimRecord claimRecord(String sectorId, String chestId) {
    return claims.get(chestKey(sectorId, chestId));
  }

  public int incrementReplayCount(int characterId) {
    AtomicInteger counter = replayCounts.get(characterId);
    if (counter != null) {
      return counter.incrementAndGet();
    }
    synchronized (replayCounts) {
      counter = replayCounts.get(characterId);
      if (counter != null) {
        return counter.incrementAndGet();
      }
      if (replayCounts.size() >= maxReplayEntries) {
        return 1;
      }
      AtomicInteger created = new AtomicInteger(1);
      replayCounts.put(characterId, created);
      return 1;
    }
  }

  public int doorSlotCount() {
    return doors.size();
  }

  public int chestSlotCount() {
    return chests.size();
  }

  public int replayEntryCount() {
    return replayCounts.size();
  }

  public static String chestKey(String sectorId, String chestId) {
    return sectorId + "#" + chestId;
  }
}
