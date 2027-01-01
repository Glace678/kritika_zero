// 【模块职责】保存单个共享运行键下的密室暗门与宝箱原子状态槽、认领快照及非法重放计数。
// 【上游入口与下游输出】由 L016SecretRoomCoordinator 持有并按需创建与回收，不依赖网络或数据库对象。
// 【线程模型与不变量】所有门禁与宝箱状态槽均为 ConcurrentHashMap + AtomicReference，仅通过 CAS 推进状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在状态机中引入阻塞锁或跨线程持有 Session/StageRoom 引用。

package org.jfzr.expansion.l016;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lock-free shared room state holding atomic door and chest slots for one dungeon run key.
 *
 * @deprecated Superseded by {@link L016SharedRunState} in {@link L016SecretRoomEngine}.
 */
@Deprecated(forRemoval = true)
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

  private final String sharedRunKey;
  private final long createdAtNs;
  private final AtomicLong lastActivityAtNs;
  private final ConcurrentHashMap<String, AtomicReference<DoorState>> doors =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, AtomicReference<ChestState>> chests =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, ChestClaimRecord> claims = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<Integer, AtomicInteger> replayCounts = new ConcurrentHashMap<>();

  public L016SharedRoomState(String sharedRunKey, long nowNs) {
    this.sharedRunKey = sharedRunKey;
    this.createdAtNs = nowNs;
    this.lastActivityAtNs = new AtomicLong(nowNs);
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

  public AtomicReference<DoorState> doorSlot(String sectorId) {
    return doors.computeIfAbsent(sectorId, ignored -> new AtomicReference<>(DoorState.LOCKED));
  }

  public DoorState doorState(String sectorId) {
    AtomicReference<DoorState> slot = doors.get(sectorId);
    return slot == null ? DoorState.LOCKED : slot.get();
  }

  public boolean isDoorUnlocked(String sectorId) {
    return doorState(sectorId) == DoorState.UNLOCKED;
  }

  public AtomicReference<ChestState> chestSlot(String sectorId, String chestId) {
    String key = chestKey(sectorId, chestId);
    return chests.computeIfAbsent(key, ignored -> new AtomicReference<>(ChestState.LOCKED));
  }

  public ChestState chestState(String sectorId, String chestId) {
    AtomicReference<ChestState> slot = chests.get(chestKey(sectorId, chestId));
    return slot == null ? ChestState.LOCKED : slot.get();
  }

  public void recordClaim(ChestClaimRecord claim) {
    if (claim == null) {
      return;
    }
    claims.put(chestKey(claim.sectorId(), claim.chestId()), claim);
  }

  public ChestClaimRecord claimRecord(String sectorId, String chestId) {
    return claims.get(chestKey(sectorId, chestId));
  }

  public int incrementReplayCount(int characterId) {
    AtomicInteger counter =
        replayCounts.computeIfAbsent(characterId, ignored -> new AtomicInteger(0));
    return counter.incrementAndGet();
  }

  public static String chestKey(String sectorId, String chestId) {
    return sectorId + "#" + chestId;
  }
}
