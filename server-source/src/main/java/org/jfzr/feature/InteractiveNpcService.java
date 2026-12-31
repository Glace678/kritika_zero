/* 【模块职责】维护房间级互动 NPC 机关内存互斥锁、服务端按压时长裁决与超时回收。
 * 【上游入口与下游输出】P12ProgressionMiscService 派发 0x29DD/0x3366；核验通过后写 P12WaveStateDao。
 * 【线程模型与不变量】WeakHashMap 仅作单房索引，单机关状态在 ConcurrentHashMap.compute 内原子转移，锁外落库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更时长窗口或状态转移后运行 InteractiveNpcMutexRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import io.netty.channel.Channel;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;
import org.jfzr.social.community.SocialBody;

/**
 * Room-scoped in-memory mutex and server-authoritative hold-duration verifier for interactive NPC
 * mechanisms ({@code 0x29DD} press -> {@code 0x64E7}, {@code 0x3366} release -> {@code 0x2601}).
 */
public final class InteractiveNpcService {
  public static final long DEFAULT_JUST_TIME_MIN_MS = 500L;
  public static final long DEFAULT_JUST_TIME_MAX_MS = 2_500L;
  public static final long DEFAULT_LOCK_TTL_MS = 10_000L;

  private static final Map<StageRoom, ConcurrentHashMap<Integer, LockEntry>> ROOM_LOCKS =
      new WeakHashMap<>();

  public record LockEntry(
      int npcSerial,
      int ownerCharacterId,
      int ownerSerial,
      long pressedAtMs,
      long expiresAtMs,
      WeakReference<Session> ownerSessionRef) {
    public LockEntry(
        int npcSerial,
        int ownerCharacterId,
        int ownerSerial,
        long pressedAtMs,
        long expiresAtMs) {
      this(npcSerial, ownerCharacterId, ownerSerial, pressedAtMs, expiresAtMs, null);
    }
  }

  public record PressOutcome(boolean accepted, int npcSerial, int activateOwner) {}

  public record ReleaseOutcome(
      boolean accepted, int justTimeResult, int npcSerial, int activateOwner) {}

  private InteractiveNpcService() {}

  public static void handle(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    handle(
        stateDao,
        characterId,
        clientSession,
        opcode,
        packet,
        overrides,
        System::currentTimeMillis);
  }

  public static void handle(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides,
      LongSupplier clockMs) {
    int npcSerial;
    try {
      npcSerial = parseNpcSerial(clientSession, packet);
    } catch (BusinessRejectionException rejected) {
      reject(overrides, 0);
      return;
    }
    if (npcSerial <= 0) {
      reject(overrides, 0);
      return;
    }
    StageRoom room = resolveBoundRoom(characterId, clientSession);
    if (room == null) {
      reject(overrides, npcSerial);
      return;
    }
    int ownerSerial = clientSession.playerSerial();
    if (opcode == P12ProgressionMiscService.OP_PRESS_INTERACTIVE_NPC) {
      PressOutcome outcome =
          press(room, characterId, ownerSerial, npcSerial, clockMs, clientSession);
      overrides.put("Result", outcome.accepted() ? 0 : 1);
      overrides.put("NpcSerial", outcome.npcSerial());
      overrides.put("ActivateOwner", outcome.activateOwner());
      return;
    }
    if (opcode == P12ProgressionMiscService.OP_RELEASE_INTERACTIVE_NPC) {
      ReleaseOutcome outcome =
          release(room, stateDao, characterId, ownerSerial, npcSerial, clockMs);
      overrides.put("Result", outcome.accepted() ? 0 : 1);
      overrides.put("JustTimeResult", outcome.justTimeResult());
      overrides.put("NpcSerial", outcome.npcSerial());
      overrides.put("ActivateOwner", outcome.activateOwner());
      return;
    }
    reject(overrides, npcSerial);
  }

  public static PressOutcome press(
      StageRoom room, int characterId, int ownerSerial, int npcSerial, LongSupplier clockMs) {
    return press(room, characterId, ownerSerial, npcSerial, clockMs, null);
  }

  public static PressOutcome press(
      StageRoom room,
      int characterId,
      int ownerSerial,
      int npcSerial,
      LongSupplier clockMs,
      Session ownerSession) {
    Objects.requireNonNull(room, "room");
    Objects.requireNonNull(clockMs, "clockMs");
    if (characterId <= 0 || ownerSerial <= 0 || npcSerial <= 0) {
      return new PressOutcome(false, Math.max(0, npcSerial), 0);
    }
    long nowMs = clockMs.getAsLong();
    ConcurrentHashMap<Integer, LockEntry> locks = roomLocks(room, true);
    WeakReference<Session> sessionRef =
        ownerSession == null ? null : new WeakReference<>(ownerSession);
    PressOutcome[] result = new PressOutcome[1];
    locks.compute(
        npcSerial,
        (serial, existing) -> {
          if (isLockStale(room, existing, nowMs)) {
            long expiresAtMs = nowMs + DEFAULT_LOCK_TTL_MS;
            result[0] = new PressOutcome(true, serial, ownerSerial);
            return new LockEntry(serial, characterId, ownerSerial, nowMs, expiresAtMs, sessionRef);
          }
          result[0] = new PressOutcome(false, serial, existing.ownerSerial());
          return existing;
        });
    return result[0];
  }

  public static ReleaseOutcome release(
      StageRoom room,
      P12WaveStateDao stateDao,
      int characterId,
      int ownerSerial,
      int npcSerial,
      LongSupplier clockMs) {
    Objects.requireNonNull(room, "room");
    Objects.requireNonNull(stateDao, "stateDao");
    Objects.requireNonNull(clockMs, "clockMs");
    if (characterId <= 0 || ownerSerial <= 0 || npcSerial <= 0) {
      return new ReleaseOutcome(false, 0, Math.max(0, npcSerial), 0);
    }
    ConcurrentHashMap<Integer, LockEntry> locks = roomLocks(room, false);
    if (locks == null) {
      return new ReleaseOutcome(false, 0, npcSerial, 0);
    }
    long nowMs = clockMs.getAsLong();
    ReleaseOutcome[] result = new ReleaseOutcome[1];
    locks.compute(
        npcSerial,
        (serial, existing) -> {
          if (existing == null) {
            result[0] = new ReleaseOutcome(false, 0, serial, 0);
            return null;
          }
          if (isLockStale(room, existing, nowMs)) {
            result[0] = new ReleaseOutcome(false, 0, serial, 0);
            return null;
          }
          if (existing.ownerSerial() != ownerSerial) {
            result[0] = new ReleaseOutcome(false, 0, serial, existing.ownerSerial());
            return existing;
          }
          int justTimeResult = evaluateJustTime(nowMs - existing.pressedAtMs());
          result[0] = new ReleaseOutcome(true, justTimeResult, serial, ownerSerial);
          return null;
        });
    ReleaseOutcome outcome = result[0];
    if (outcome.accepted()) {
      stateDao.upsertProgressionState(characterId, "interactive_npc", "USED", npcSerial);
    }
    return outcome;
  }

  public static void releaseRoom(StageRoom room) {
    if (room == null) {
      return;
    }
    synchronized (ROOM_LOCKS) {
      ROOM_LOCKS.remove(room);
    }
  }

  public static int releaseOwner(StageRoom room, int ownerSerial) {
    if (room == null || ownerSerial <= 0) {
      return 0;
    }
    ConcurrentHashMap<Integer, LockEntry> locks = roomLocks(room, false);
    if (locks == null) {
      return 0;
    }
    int[] removed = new int[1];
    for (Integer npcSerial : locks.keySet()) {
      locks.computeIfPresent(
          npcSerial,
          (serial, entry) -> {
            if (entry.ownerSerial() == ownerSerial) {
              removed[0]++;
              return null;
            }
            return entry;
          });
    }
    return removed[0];
  }

  /**
   * Releases all interactive NPC locks held by a disconnecting session.
   *
   * <p>Cross-boundary coordination item: {@code GameHandler.cleanupOnlineModesOnDisconnect} should
   * invoke {@code InteractiveNpcService.onDisconnect(session)} in a single line.
   */
  public static int onDisconnect(Session session) {
    if (session == null) {
      return 0;
    }
    int removed = 0;
    int ownerSerial = session.playerSerial();
    if (ownerSerial > 0) {
      removed += releaseOwner(session.stageRoom(), ownerSerial);
    }
    removed += releaseBySessionRef(session);
    return removed;
  }

  private static int releaseBySessionRef(Session session) {
    List<ConcurrentHashMap<Integer, LockEntry>> snapshot;
    synchronized (ROOM_LOCKS) {
      snapshot = new ArrayList<>(ROOM_LOCKS.values());
    }
    int[] removed = new int[1];
    for (ConcurrentHashMap<Integer, LockEntry> locks : snapshot) {
      for (Integer npcSerial : locks.keySet()) {
        locks.computeIfPresent(
            npcSerial,
            (serial, entry) -> {
              WeakReference<Session> ref = entry.ownerSessionRef();
              if (ref != null && ref.get() == session) {
                removed[0]++;
                return null;
              }
              return entry;
            });
      }
    }
    return removed[0];
  }

  private static boolean isLockStale(StageRoom room, LockEntry existing, long nowMs) {
    if (existing == null || nowMs >= existing.expiresAtMs()) {
      return true;
    }
    WeakReference<Session> ref = existing.ownerSessionRef();
    if (ref == null) {
      return false;
    }
    Session owner = ref.get();
    if (owner == null) {
      return true;
    }
    Channel channel = owner.channel();
    if (channel != null && !channel.isActive()) {
      return true;
    }
    return owner.stageRoom() != room;
  }

  private static int parseNpcSerial(Session clientSession, Packet packet) {
    SocialBody.require(packet != null, "missing interactive npc packet");
    Packet business = SocialBody.businessPacket(clientSession, packet);
    SocialBody body = new SocialBody(business);
    int npcSerial = body.number();
    body.done();
    return npcSerial;
  }

  private static StageRoom resolveBoundRoom(int characterId, Session clientSession) {
    if (characterId <= 0 || clientSession == null || characterId != clientSession.characterId()) {
      return null;
    }
    int playerSerial = clientSession.playerSerial();
    if (playerSerial <= 0) {
      return null;
    }
    StageRoom room = clientSession.stageRoom();
    if (room == null || room.combat().playerSerial() != playerSerial) {
      return null;
    }
    return room;
  }

  private static int evaluateJustTime(long elapsedMs) {
    if (elapsedMs >= DEFAULT_JUST_TIME_MIN_MS && elapsedMs <= DEFAULT_JUST_TIME_MAX_MS) {
      return 1;
    }
    return 0;
  }

  private static void reject(Map<String, Object> overrides, int npcSerial) {
    overrides.put("Result", 1);
    overrides.put("NpcSerial", npcSerial);
    overrides.put("ActivateOwner", 0);
    overrides.put("JustTimeResult", 0);
  }

  private static ConcurrentHashMap<Integer, LockEntry> roomLocks(StageRoom room, boolean create) {
    synchronized (ROOM_LOCKS) {
      ConcurrentHashMap<Integer, LockEntry> locks = ROOM_LOCKS.get(room);
      if (locks == null && create) {
        locks = new ConcurrentHashMap<>();
        ROOM_LOCKS.put(room, locks);
      }
      return locks;
    }
  }
}
