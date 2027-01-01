// 【模块职责】维护副本/队伍共享实例的 4 类彩蛋状态机，消除单 Session 隔离导致的并发翻倍风险。
// 【上游入口与下游输出】L016SecretRoomEngine 在运行期查询与原子推进门禁、雕像、乱入及宝箱状态；与 PartyDungeonSync 共享键对齐。
// 【线程模型与不变量】全部状态跃迁在 ConcurrentHashMap.compute 临界区内原子完成；单向状态机不可回退。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改状态跃迁规则后运行 L016SecretRoomEngineTest 与 L016RedTeamSecurityTest（4 线程并发用例）。

package org.jfzr.expansion.l016;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.session.Session;

/** Thread-safe shared dungeon/party run state machine for L016 easter eggs. */
public final class L016SharedRunState {
  public enum DoorStatus {
    LOCKED,
    UNLOCKED
  }

  public enum StatueStatus {
    PENDING,
    SPAWNED,
    DESTROYED
  }

  public enum IntrusionStatus {
    PENDING,
    TRIGGERED,
    REWARDED
  }

  public enum ChestStatus {
    LOCKED,
    OPENED
  }

  private static final class RunInstance {
    final ConcurrentHashMap<String, DoorStatus> plates = new ConcurrentHashMap<>();
    final Set<Integer> unlockedGates = ConcurrentHashMap.newKeySet();
    final Set<Integer> removedDoorBlockers = ConcurrentHashMap.newKeySet();
    final Set<String> unlockedSecretSectors = ConcurrentHashMap.newKeySet();
    final ConcurrentHashMap<Integer, StatueStatus> statues = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, IntrusionStatus> intrusions = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, ChestStatus> chests = new ConcurrentHashMap<>();
  }

  private final ConcurrentHashMap<String, RunInstance> runs = new ConcurrentHashMap<>();

  public static String resolveRunKey(String partySharedRunId, Session session) {
    if (partySharedRunId != null && !partySharedRunId.isBlank()) {
      return partySharedRunId.trim();
    }
    if (session != null) {
      String dungeonRun = session.dungeonRunId();
      if (dungeonRun != null && !dungeonRun.isBlank()) {
        return dungeonRun.trim();
      }
      if (session.characterId() > 0) {
        return "SOLO:" + session.characterId();
      }
    }
    throw new IllegalArgumentException("Missing shared run key or active session");
  }

  private RunInstance instanceOf(String sharedRunId) {
    if (sharedRunId == null || sharedRunId.isBlank()) {
      throw new IllegalArgumentException("sharedRunId must not be blank");
    }
    return runs.computeIfAbsent(sharedRunId, ignored -> new RunInstance());
  }

  public boolean tryUnlockPlateDoor(
      String sharedRunId, String sectorId, String eventId, int warpGateId, int blockerBoxId) {
    RunInstance run = instanceOf(sharedRunId);
    String key = sectorId + ":" + eventId;
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.plates.compute(
        key,
        (k, prev) -> {
          if (prev == DoorStatus.UNLOCKED) {
            return DoorStatus.UNLOCKED;
          }
          transitioned.set(true);
          run.unlockedGates.add(warpGateId);
          run.removedDoorBlockers.add(blockerBoxId);
          return DoorStatus.UNLOCKED;
        });
    return transitioned.get();
  }

  public DoorStatus plateStatus(String sharedRunId, String sectorId, String eventId) {
    RunInstance run = runs.get(sharedRunId);
    if (run == null) {
      return DoorStatus.LOCKED;
    }
    return run.plates.getOrDefault(sectorId + ":" + eventId, DoorStatus.LOCKED);
  }

  public void rollbackPlateDoor(
      String sharedRunId, String sectorId, String eventId, int warpGateId, int blockerBoxId) {
    RunInstance run = runs.get(sharedRunId);
    if (run == null) {
      return;
    }
    String key = sectorId + ":" + eventId;
    run.plates.compute(
        key,
        (k, prev) -> {
          if (prev != DoorStatus.UNLOCKED) {
            return prev;
          }
          run.unlockedGates.remove(warpGateId);
          run.removedDoorBlockers.remove(blockerBoxId);
          return null;
        });
  }

  public boolean isDoorBlockerRemoved(String sharedRunId, int blockerBoxId) {
    RunInstance run = runs.get(sharedRunId);
    return run != null && run.removedDoorBlockers.contains(blockerBoxId);
  }

  public boolean tryMarkStatueSpawned(String sharedRunId, int statueSerial) {
    RunInstance run = instanceOf(sharedRunId);
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.statues.compute(
        statueSerial,
        (k, prev) -> {
          if (prev != null && prev != StatueStatus.PENDING) {
            return prev;
          }
          transitioned.set(true);
          return StatueStatus.SPAWNED;
        });
    return transitioned.get();
  }

  public boolean tryDestroyStatue(
      String sharedRunId, int statueSerial, int hiddenWarpGateId, String targetSecretSectorId) {
    RunInstance run = instanceOf(sharedRunId);
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.statues.compute(
        statueSerial,
        (k, prev) -> {
          if (prev != StatueStatus.SPAWNED) {
            return prev;
          }
          transitioned.set(true);
          run.unlockedGates.add(hiddenWarpGateId);
          if (targetSecretSectorId != null && !targetSecretSectorId.isBlank()) {
            run.unlockedSecretSectors.add(targetSecretSectorId);
          }
          return StatueStatus.DESTROYED;
        });
    return transitioned.get();
  }

  public boolean isGateUnlocked(String sharedRunId, int warpGateId) {
    RunInstance run = runs.get(sharedRunId);
    return run != null && run.unlockedGates.contains(warpGateId);
  }

  public void rollbackStatueDestroyed(
      String sharedRunId, int statueSerial, int hiddenWarpGateId, String targetSecretSectorId) {
    RunInstance run = runs.get(sharedRunId);
    if (run == null) {
      return;
    }
    run.statues.compute(
        statueSerial,
        (k, prev) -> {
          if (prev != StatueStatus.DESTROYED) {
            return prev;
          }
          run.unlockedGates.remove(hiddenWarpGateId);
          if (targetSecretSectorId != null && !targetSecretSectorId.isBlank()) {
            run.unlockedSecretSectors.remove(targetSecretSectorId);
          }
          return StatueStatus.SPAWNED;
        });
  }

  public StatueStatus statueStatus(String sharedRunId, int statueSerial) {
    RunInstance run = runs.get(sharedRunId);
    if (run == null) {
      return StatueStatus.PENDING;
    }
    return run.statues.getOrDefault(statueSerial, StatueStatus.PENDING);
  }

  public boolean isSecretSectorUnlocked(String sharedRunId, String secretSectorId) {
    RunInstance run = runs.get(sharedRunId);
    return run != null && run.unlockedSecretSectors.contains(secretSectorId);
  }

  public boolean tryTriggerIntrusion(String sharedRunId, String intrusionId) {
    RunInstance run = instanceOf(sharedRunId);
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.intrusions.compute(
        intrusionId,
        (k, prev) -> {
          if (prev != null && prev != IntrusionStatus.PENDING) {
            return prev;
          }
          transitioned.set(true);
          return IntrusionStatus.TRIGGERED;
        });
    return transitioned.get();
  }

  public boolean tryRewardIntrusion(String sharedRunId, String intrusionId) {
    RunInstance run = instanceOf(sharedRunId);
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.intrusions.compute(
        intrusionId,
        (k, prev) -> {
          if (prev != IntrusionStatus.TRIGGERED) {
            return prev;
          }
          transitioned.set(true);
          return IntrusionStatus.REWARDED;
        });
    return transitioned.get();
  }

  public IntrusionStatus intrusionStatus(String sharedRunId, String intrusionId) {
    RunInstance run = runs.get(sharedRunId);
    if (run == null) {
      return IntrusionStatus.PENDING;
    }
    return run.intrusions.getOrDefault(intrusionId, IntrusionStatus.PENDING);
  }

  public void rollbackIntrusionTriggered(String sharedRunId, String intrusionId) {
    RunInstance run = runs.get(sharedRunId);
    if (run == null) {
      return;
    }
    run.intrusions.compute(
        intrusionId, (k, prev) -> prev == IntrusionStatus.TRIGGERED ? null : prev);
  }

  public void rollbackIntrusionRewarded(String sharedRunId, String intrusionId) {
    RunInstance run = runs.get(sharedRunId);
    if (run == null) {
      return;
    }
    run.intrusions.compute(
        intrusionId,
        (k, prev) -> prev == IntrusionStatus.REWARDED ? IntrusionStatus.TRIGGERED : prev);
  }

  public boolean tryClaimChest(String sharedRunId, String sectorId, String chestId) {
    RunInstance run = instanceOf(sharedRunId);
    String key = sectorId + ":" + chestId;
    AtomicBoolean transitioned = new AtomicBoolean(false);
    run.chests.compute(
        key,
        (k, prev) -> {
          if (prev == ChestStatus.OPENED) {
            return ChestStatus.OPENED;
          }
          transitioned.set(true);
          return ChestStatus.OPENED;
        });
    return transitioned.get();
  }

  public void rollbackChestClaim(String sharedRunId, String sectorId, String chestId) {
    RunInstance run = runs.get(sharedRunId);
    if (run != null) {
      run.chests.remove(sectorId + ":" + chestId, ChestStatus.OPENED);
    }
  }

  public void clearRun(String sharedRunId) {
    if (sharedRunId != null) {
      runs.remove(sharedRunId);
    }
  }

  public void clearAll() {
    runs.clear();
  }
}
