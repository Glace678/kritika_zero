// 【模块职责】以会话内存态权威保存角色传送门位置效果，并对高频交替踏入/离开执行防抖抑制。
// 【上游入口与下游输出】房间移动调用 store、active、forget 与 clearCharacter；零 SQLite 读写。
// 【线程模型与不变量】单角色原子更新；迟到离门不抹除新门；旧会话关闭不清除重连会话状态。
// 【安全修改指南】调整防抖窗口或交叠离门语义后运行 StageWarpPresenceBoundaryRegression 核对。
package org.jfzr.handler;

import java.lang.ref.WeakReference;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.handler.StageSectorRouter.WarpGateState;
import org.jfzr.session.Session;

final class StageWarpPresence {
  static final long MIN_FLIP_INTERVAL_MS = 250L;

  private record Presence(WeakReference<Session> owner, WarpGateState state) {}

  private record Debounce(
      WeakReference<Session> owner,
      String stageId,
      String sectorId,
      boolean lastStepIn,
      long lastAcceptedAtMs,
      long suppressedUntilMs) {}

  private record CharacterPresence(
      Presence active, Presence lastExit, Debounce debounce, long transitions) {}

  private static final ConcurrentHashMap<Long, CharacterPresence> PRESENCES =
      new ConcurrentHashMap<>();

  private StageWarpPresence() {}

  static WarpGateState active(long characterId, String stage, String sector) {
    CharacterPresence entry = PRESENCES.get(characterId);
    if (entry == null || entry.active() == null) {
      return null;
    }
    Presence presence = entry.active();
    if (!isActiveValid(presence, characterId)) {
      PRESENCES.computeIfPresent(
          characterId, (id, current) -> clearStaleActive(current, presence));
      return null;
    }
    WarpGateState state = presence.state();
    boolean matched =
        Objects.equals(state.stageId(), stage) && Objects.equals(state.sectorId(), sector);
    return matched ? state : null;
  }

  static void forget(Session owner) {
    if (owner == null || owner.characterId() <= 0L) {
      return;
    }
    long characterId = owner.characterId();
    PRESENCES.computeIfPresent(characterId, (id, entry) -> pruneForOwner(entry, owner));
  }

  static void clearCharacter(Database database, Session owner) {
    forget(owner);
  }

  static boolean store(Database database, Session owner, WarpGateState state) {
    if (owner == null || state == null || state.characterId() <= 0L) {
      return false;
    }
    boolean[] accepted = new boolean[1];
    PRESENCES.compute(
        state.characterId(), (id, current) -> applyStore(current, owner, state, accepted));
    return accepted[0];
  }

  static long transitionCount(long characterId) {
    CharacterPresence entry = PRESENCES.get(characterId);
    return entry == null ? 0L : entry.transitions();
  }

  private static CharacterPresence applyStore(
      CharacterPresence current, Session owner, WarpGateState state, boolean[] accepted) {
    Debounce debounce = current == null ? null : current.debounce();
    long nowMs = state.updatedAtMillis();
    if (isSuppressionActive(debounce, owner, state, nowMs)) {
      accepted[0] = false;
      return current;
    }
    if (isConfirmedDuplicate(current, owner, state)) {
      accepted[0] = true;
      return current;
    }
    if (isRapidFlip(debounce, owner, state, nowMs)) {
      accepted[0] = false;
      Debounce updated =
          new Debounce(
              debounce.owner(),
              debounce.stageId(),
              debounce.sectorId(),
              debounce.lastStepIn(),
              debounce.lastAcceptedAtMs(),
              debounce.lastAcceptedAtMs() + MIN_FLIP_INTERVAL_MS);
      return new CharacterPresence(
          current.active(), current.lastExit(), updated, current.transitions());
    }
    accepted[0] = true;
    return commitTransition(current, owner, state, nowMs);
  }

  private static CharacterPresence commitTransition(
      CharacterPresence current, Session owner, WarpGateState state, long nowMs) {
    WeakReference<Session> ownerRef = new WeakReference<>(owner);
    Presence nextActive;
    Presence nextLastExit;
    if (state.stepIn()) {
      nextActive = new Presence(ownerRef, state);
      nextLastExit = null;
    } else {
      Presence prevActive = current == null ? null : current.active();
      boolean eraseActive = prevActive != null && leaving(prevActive, owner, state);
      nextActive = eraseActive ? null : prevActive;
      nextLastExit = new Presence(ownerRef, state);
    }
    Debounce nextDebounce =
        new Debounce(ownerRef, state.stageId(), state.sectorId(), state.stepIn(), nowMs, 0L);
    long nextTransitions = (current == null ? 0L : current.transitions()) + 1L;
    return new CharacterPresence(nextActive, nextLastExit, nextDebounce, nextTransitions);
  }

  private static boolean isSuppressionActive(
      Debounce debounce, Session owner, WarpGateState state, long nowMs) {
    if (!isSameContext(debounce, owner, state) || debounce.suppressedUntilMs() <= 0L) {
      return false;
    }
    return nowMs >= debounce.lastAcceptedAtMs() && nowMs < debounce.suppressedUntilMs();
  }

  private static boolean isRapidFlip(
      Debounce debounce, Session owner, WarpGateState state, long nowMs) {
    if (!isSameContext(debounce, owner, state) || debounce.lastStepIn() == state.stepIn()) {
      return false;
    }
    long elapsed = nowMs - debounce.lastAcceptedAtMs();
    return elapsed >= 0L && elapsed < MIN_FLIP_INTERVAL_MS;
  }

  private static boolean isSameContext(Debounce debounce, Session owner, WarpGateState state) {
    return debounce != null
        && debounce.owner().get() == owner
        && Objects.equals(debounce.stageId(), state.stageId())
        && Objects.equals(debounce.sectorId(), state.sectorId());
  }

  private static boolean isConfirmedDuplicate(
      CharacterPresence current, Session owner, WarpGateState state) {
    if (current == null) {
      return false;
    }
    if (state.stepIn()) {
      return sameConfirmed(current.active(), owner, state);
    }
    Presence active = current.active();
    if (active != null && leaving(active, owner, state)) {
      return false;
    }
    return sameConfirmed(current.lastExit(), owner, state);
  }

  private static boolean sameConfirmed(Presence presence, Session owner, WarpGateState state) {
    if (presence == null || presence.owner().get() != owner) {
      return false;
    }
    if (owner.characterId() != state.characterId()
        || !Objects.equals(state.stageId(), owner.currentStage())
        || !Objects.equals(state.sectorId(), owner.combatSector())) {
      return false;
    }
    WarpGateState confirmed = presence.state();
    return Objects.equals(confirmed.stageId(), state.stageId())
        && Objects.equals(confirmed.sectorId(), state.sectorId())
        && Objects.equals(confirmed.gateId(), state.gateId())
        && Objects.equals(confirmed.locationEffect(), state.locationEffect());
  }

  private static boolean leaving(Presence current, Session owner, WarpGateState exit) {
    WarpGateState active = current.state();
    return current.owner().get() == owner
        && Objects.equals(active.stageId(), exit.stageId())
        && Objects.equals(active.sectorId(), exit.sectorId())
        && Objects.equals(active.gateId(), exit.gateId());
  }

  private static boolean isActiveValid(Presence presence, long characterId) {
    Session owner = presence.owner().get();
    WarpGateState state = presence.state();
    return owner != null
        && owner.characterId() == characterId
        && Objects.equals(state.stageId(), owner.currentStage())
        && Objects.equals(state.sectorId(), owner.combatSector());
  }

  private static CharacterPresence clearStaleActive(
      CharacterPresence current, Presence staleActive) {
    if (current.active() != staleActive) {
      return current;
    }
    if (current.lastExit() == null && current.debounce() == null) {
      return null;
    }
    return new CharacterPresence(null, current.lastExit(), current.debounce(), current.transitions());
  }

  private static CharacterPresence pruneForOwner(CharacterPresence entry, Session owner) {
    Presence active = belongsToOrCollected(entry.active(), owner) ? null : entry.active();
    Presence lastExit = belongsToOrCollected(entry.lastExit(), owner) ? null : entry.lastExit();
    Debounce debounce =
        debounceBelongsToOrCollected(entry.debounce(), owner) ? null : entry.debounce();
    if (active == null && lastExit == null && debounce == null) {
      return null;
    }
    return new CharacterPresence(active, lastExit, debounce, entry.transitions());
  }

  private static boolean belongsToOrCollected(Presence presence, Session owner) {
    if (presence == null) {
      return true;
    }
    Session currentOwner = presence.owner().get();
    return currentOwner == null || currentOwner == owner;
  }

  private static boolean debounceBelongsToOrCollected(Debounce debounce, Session owner) {
    if (debounce == null) {
      return true;
    }
    Session currentOwner = debounce.owner().get();
    return currentOwner == null || currentOwner == owner;
  }
}
