/* 【模块职责】确定性战斗时空黑匣服务：环形帧快照录制、任意帧 T 瞬时倒带、反事实分叉与幽灵镜像导出。
 * 【上游入口与下游输出】按 ownerId+sessionId 记录固定上限帧快照，提供配额隔离、只读封存与幽灵回放带导出。
 * 【线程模型与不变量】单会话独立加锁、配额与淘汰由 capacityLock 串行化；封存状态不可逆且严格校验归属。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅用于练习房/单人复盘与幽灵镜像，禁止跨账号访问或倒带覆写只读/封存会话。
 */

package org.jfzr.feature.zenith;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class TimeTravelBlackboxService {
  public static final int DEFAULT_MAX_SESSIONS = 256;
  public static final int DEFAULT_MAX_SESSIONS_PER_OWNER = 8;
  private static final String ANONYMOUS_OWNER = new String("\0anonymous-practice");

  public enum SessionMode {
    PRACTICE_MUTABLE,
    READ_ONLY_ARCHIVE
  }

  public record TickFrame(
      long tick,
      double playerX,
      double playerZ,
      int playerHp,
      int bossHp,
      int inputWord,
      long stateHash) {}

  public record GhostTape(String sessionId, long startTick, long endTick, List<TickFrame> frames) {
    public GhostTape {
      frames = frames == null ? null : Collections.unmodifiableList(new ArrayList<>(frames));
    }
  }

  public static final class ReadOnlyReplay {
    private final String sessionId;
    private final List<TickFrame> frames;
    private final long digest;

    ReadOnlyReplay(String sessionId, List<TickFrame> frames) {
      this.sessionId = sessionId;
      this.frames = List.copyOf(frames);
      this.digest = computeDigest(this.frames);
    }

    public String sessionId() {
      return sessionId;
    }

    public int size() {
      return frames.size();
    }

    public long digest() {
      return digest;
    }

    public List<TickFrame> frames() {
      return frames;
    }

    public TickFrame frameAt(int index) {
      return frames.get(index);
    }

    public TickFrame frameAtOrBefore(long targetTick) {
      int lo = 0;
      int hi = frames.size();
      while (lo < hi) {
        int mid = (lo + hi) >>> 1;
        if (frames.get(mid).tick() <= targetTick) {
          lo = mid + 1;
        } else {
          hi = mid;
        }
      }
      int found = lo - 1;
      if (found < 0) {
        throw new IllegalArgumentException("No frame at or before tick " + targetTick);
      }
      return frames.get(found);
    }
  }

  private static final class RingLog {
    final TickFrame[] slots;
    final String ownerId;
    final SessionMode mode;
    volatile boolean sealed;
    int head;
    int size;

    RingLog(int capacity, String ownerId, SessionMode mode) {
      this.slots = new TickFrame[capacity];
      this.ownerId = ownerId;
      this.mode = mode;
    }

    TickFrame at(int index) {
      return slots[(head + index) % slots.length];
    }

    void append(TickFrame f) {
      if (sealed) {
        throw new IllegalStateException("Blackbox session is sealed read-only");
      }
      if (size > 0 && f.tick() <= at(size - 1).tick()) {
        throw new IllegalArgumentException("Ticks must strictly increase");
      }
      if (size == slots.length) {
        slots[head] = null;
        head = (head + 1) % slots.length;
        size--;
      }
      slots[(head + size) % slots.length] = f;
      size++;
    }

    int floor(long target) {
      int lo = 0;
      int hi = size;
      while (lo < hi) {
        int mid = (lo + hi) >>> 1;
        if (at(mid).tick() <= target) {
          lo = mid + 1;
        } else {
          hi = mid;
        }
      }
      return lo - 1;
    }

    List<TickFrame> prefix(long target) {
      int end = floor(target);
      var out = new ArrayList<TickFrame>(end + 1);
      for (int i = 0; i <= end; i++) {
        out.add(at(i));
      }
      return out;
    }

    TickFrame rewindTo(long targetTick) {
      if (mode == SessionMode.READ_ONLY_ARCHIVE || sealed) {
        throw new IllegalStateException("Cannot rewind read-only or sealed blackbox session");
      }
      int found = floor(targetTick);
      if (found < 0) {
        throw new IllegalArgumentException("Tick not retained in blackbox: " + targetTick);
      }
      while (size > found + 1) {
        slots[(head + size - 1) % slots.length] = null;
        size--;
      }
      return at(found);
    }
  }

  private final int maxFramesPerSession;
  private final int maxSessions;
  private final int maxSessionsPerOwner;
  private final Map<String, RingLog> logs = new ConcurrentHashMap<>();
  private final Deque<String> sessionOrder = new ArrayDeque<>();
  private final Map<String, Deque<String>> ownerOrders = new HashMap<>();
  private final Object capacityLock = new Object();

  public TimeTravelBlackboxService(int maxFramesPerSession) {
    this(maxFramesPerSession, DEFAULT_MAX_SESSIONS, DEFAULT_MAX_SESSIONS_PER_OWNER);
  }

  public TimeTravelBlackboxService(int maxFramesPerSession, int maxSessions) {
    this(maxFramesPerSession, maxSessions, DEFAULT_MAX_SESSIONS_PER_OWNER);
  }

  public TimeTravelBlackboxService(
      int maxFramesPerSession, int maxSessions, int maxSessionsPerOwner) {
    this.maxFramesPerSession = Math.max(16, Math.min(3600, maxFramesPerSession));
    this.maxSessions = Math.max(1, Math.min(4096, maxSessions));
    this.maxSessionsPerOwner = Math.max(1, Math.min(this.maxSessions, maxSessionsPerOwner));
  }

  public int maxFramesPerSession() {
    return maxFramesPerSession;
  }

  public int maxSessions() {
    return maxSessions;
  }

  public int maxSessionsPerOwner() {
    return maxSessionsPerOwner;
  }

  public int sessionCount() {
    return logs.size();
  }

  public int ownerSessionCount(String ownerId) {
    validateOwnerId(ownerId);
    synchronized (capacityLock) {
      Deque<String> owned = ownerOrders.get(ownerId);
      return owned == null ? 0 : owned.size();
    }
  }

  public int frameCount(String sessionId) {
    return frameCount(ANONYMOUS_OWNER, sessionId);
  }

  public int frameCount(String ownerId, String sessionId) {
    validateOwnerId(ownerId);
    RingLog log = requireOwned(ownerId, sessionId);
    synchronized (log) {
      return log.size;
    }
  }

  public void openSession(String ownerId, String sessionId, SessionMode mode) {
    validateOwnerId(ownerId);
    validateSessionId(sessionId);
    if (mode == null) {
      throw new IllegalArgumentException("Blackbox SessionMode must not be null");
    }
    synchronized (capacityLock) {
      RingLog existing = logs.get(sessionId);
      if (existing != null) {
        verifyOwner(existing, ownerId, sessionId);
        if (existing.sealed || existing.mode != mode) {
          throw new IllegalStateException("Cannot reopen sealed or mismatched session: " + sessionId);
        }
        return;
      }
      insertSessionLocked(ownerId, sessionId, new RingLog(maxFramesPerSession, ownerId, mode), null);
    }
  }

  public void record(String sessionId, TickFrame frame) {
    record(ANONYMOUS_OWNER, sessionId, frame);
  }

  public void record(String ownerId, String sessionId, TickFrame frame) {
    validateOwnerId(ownerId);
    validateSessionId(sessionId);
    validateFrame(frame);
    RingLog log = getOrCreateLog(ownerId, sessionId);
    synchronized (log) {
      log.append(frame);
    }
  }

  public TickFrame rewind(String sessionId, long targetTick) {
    return rewind(ANONYMOUS_OWNER, sessionId, targetTick);
  }

  public TickFrame rewind(String ownerId, String sessionId, long targetTick) {
    validateOwnerId(ownerId);
    RingLog log = requireOwned(ownerId, sessionId);
    synchronized (log) {
      return log.rewindTo(targetTick);
    }
  }

  public void sealReadOnly(String ownerId, String sessionId) {
    validateOwnerId(ownerId);
    validateSessionId(sessionId);
    RingLog log = requireOwned(ownerId, sessionId);
    synchronized (log) {
      log.sealed = true;
    }
  }

  public GhostTape forkCounterfactual(
      String sourceSessionId, String branchSessionId, long forkTick) {
    return forkCounterfactual(ANONYMOUS_OWNER, sourceSessionId, branchSessionId, forkTick);
  }

  public GhostTape forkCounterfactual(
      String ownerId, String sourceSessionId, String branchSessionId, long forkTick) {
    validateOwnerId(ownerId);
    validateSessionId(branchSessionId);
    RingLog src = requireOwned(ownerId, sourceSessionId);
    List<TickFrame> prefix;
    boolean readOnlyBranch;
    synchronized (src) {
      prefix = src.prefix(forkTick);
      readOnlyBranch = src.mode == SessionMode.READ_ONLY_ARCHIVE || src.sealed;
    }
    if (prefix.isEmpty()) {
      throw new IllegalArgumentException("No frames at or before fork tick " + forkTick);
    }
    SessionMode branchMode =
        readOnlyBranch ? SessionMode.READ_ONLY_ARCHIVE : SessionMode.PRACTICE_MUTABLE;
    RingLog branch = new RingLog(maxFramesPerSession, ownerId, branchMode);
    prefix.forEach(branch::append);
    if (readOnlyBranch) {
      branch.sealed = true;
    }
    registerBranch(ownerId, branchSessionId, branch, sourceSessionId);
    return new GhostTape(
        branchSessionId, prefix.getFirst().tick(), prefix.getLast().tick(), List.copyOf(prefix));
  }

  public GhostTape exportGhostTape(String sessionId) {
    return exportGhostTape(ANONYMOUS_OWNER, sessionId);
  }

  public GhostTape exportGhostTape(String ownerId, String sessionId) {
    validateOwnerId(ownerId);
    RingLog log = requireOwned(ownerId, sessionId);
    synchronized (log) {
      List<TickFrame> copy = List.copyOf(log.prefix(Long.MAX_VALUE));
      long start = copy.isEmpty() ? 0L : copy.getFirst().tick();
      long end = copy.isEmpty() ? 0L : copy.getLast().tick();
      return new GhostTape(sessionId, start, end, copy);
    }
  }

  public ReadOnlyReplay openReadOnlyReplay(String sessionId) {
    return openReadOnlyReplay(ANONYMOUS_OWNER, sessionId);
  }

  public ReadOnlyReplay openReadOnlyReplay(String ownerId, String sessionId) {
    GhostTape tape = exportGhostTape(ownerId, sessionId);
    return new ReadOnlyReplay(tape.sessionId(), tape.frames());
  }

  public static boolean verifyTapeConsistency(GhostTape tape) {
    if (tape == null || tape.frames() == null) {
      return false;
    }
    List<TickFrame> frames = tape.frames();
    if (frames.isEmpty()) {
      return tape.startTick() == 0L && tape.endTick() == 0L;
    }
    TickFrame first = frames.getFirst();
    TickFrame last = frames.getLast();
    if (!isValidFrame(first) || !isValidFrame(last)) {
      return false;
    }
    if (tape.startTick() != first.tick() || tape.endTick() != last.tick()) {
      return false;
    }
    TickFrame prev = first;
    for (int i = 1; i < frames.size(); i++) {
      TickFrame curr = frames.get(i);
      if (!isValidFrame(curr) || curr.tick() <= prev.tick()) {
        return false;
      }
      prev = curr;
    }
    return true;
  }

  public static long computeDigest(List<TickFrame> frames) {
    if (frames == null) {
      throw new IllegalArgumentException("TickFrame list must not be null");
    }
    long h = 0x9E3779B97F4A7C15L;
    for (TickFrame f : frames) {
      if (f == null) {
        throw new IllegalArgumentException("TickFrame must not be null");
      }
      h = mix64(h, f.tick());
      h = mix64(h, canonicalDoubleBits(f.playerX()));
      h = mix64(h, canonicalDoubleBits(f.playerZ()));
      h = mix64(h, f.playerHp());
      h = mix64(h, f.bossHp());
      h = mix64(h, f.inputWord());
      h = mix64(h, f.stateHash());
    }
    return mix64(h, frames.size());
  }

  private static boolean isValidFrame(TickFrame frame) {
    return frame != null
        && Double.isFinite(frame.playerX())
        && Double.isFinite(frame.playerZ())
        && frame.playerHp() >= 0
        && frame.bossHp() >= 0;
  }

  private static long canonicalDoubleBits(double v) {
    return v == 0.0 ? Double.doubleToLongBits(0.0) : Double.doubleToLongBits(v);
  }

  private static long mix64(long h, long v) {
    long z = (h + 0x9E3779B97F4A7C15L) ^ v;
    z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
    z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
    return z ^ (z >>> 31);
  }

  /** 固定匿名双席、独立离线所有者。没有接受正式房间、外部状态、账号或存档的构造路径。 */
  public org.jfzr.pvp.arena.PracticeTimebox openLocalPractice() {
    return new org.jfzr.pvp.arena.PracticeTimebox();
  }

  public boolean closePractice(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      return false;
    }
    return closePractice(ANONYMOUS_OWNER, sessionId);
  }

  public boolean closePractice(String ownerId, String sessionId) {
    validateOwnerId(ownerId);
    validateSessionId(sessionId);
    synchronized (capacityLock) {
      RingLog existing = logs.get(sessionId);
      if (existing == null) {
        return false;
      }
      verifyOwner(existing, ownerId, sessionId);
      if (existing.sealed || existing.mode == SessionMode.READ_ONLY_ARCHIVE) {
        throw new IllegalStateException(
            "Cannot close read-only or sealed blackbox session: " + sessionId);
      }
      logs.remove(sessionId);
      sessionOrder.remove(sessionId);
      removeFromOwnerOrder(ownerId, sessionId);
      return true;
    }
  }

  private RingLog getOrCreateLog(String ownerId, String sessionId) {
    RingLog existing = logs.get(sessionId);
    if (existing != null) {
      verifyOwner(existing, ownerId, sessionId);
      return existing;
    }
    synchronized (capacityLock) {
      RingLog again = logs.get(sessionId);
      if (again != null) {
        verifyOwner(again, ownerId, sessionId);
        return again;
      }
      RingLog created = new RingLog(maxFramesPerSession, ownerId, SessionMode.PRACTICE_MUTABLE);
      insertSessionLocked(ownerId, sessionId, created, null);
      return created;
    }
  }

  private void registerBranch(
      String ownerId, String branchSessionId, RingLog branch, String protectedSessionId) {
    synchronized (capacityLock) {
      RingLog existing = logs.get(branchSessionId);
      if (existing != null) {
        verifyOwner(existing, ownerId, branchSessionId);
        throw new IllegalArgumentException("Choose a fresh practice branch name");
      }
      insertSessionLocked(ownerId, branchSessionId, branch, protectedSessionId);
    }
  }

  private void insertSessionLocked(
      String ownerId, String sessionId, RingLog log, String protectedSessionId) {
    Deque<String> owned = ownerOrders.get(ownerId);
    while (owned != null && owned.size() >= maxSessionsPerOwner) {
      String victim =
          pollEvictable(owned, protectedSessionId, "Blackbox owner session quota reached");
      sessionOrder.remove(victim);
      logs.remove(victim);
    }
    while (logs.size() >= maxSessions && !sessionOrder.isEmpty()) {
      String victim =
          pollEvictable(sessionOrder, protectedSessionId, "Blackbox session capacity reached");
      RingLog removed = logs.remove(victim);
      if (removed != null) {
        removeFromOwnerOrder(removed.ownerId, victim);
      }
    }
    logs.put(sessionId, log);
    sessionOrder.addLast(sessionId);
    ownerOrders.computeIfAbsent(ownerId, ignored -> new ArrayDeque<>()).addLast(sessionId);
  }

  private static String pollEvictable(
      Deque<String> queue, String protectedSessionId, String errMsg) {
    int remaining = queue.size();
    while (remaining-- > 0) {
      String candidate = queue.pollFirst();
      if (candidate == null) {
        break;
      }
      if (!candidate.equals(protectedSessionId)) {
        return candidate;
      }
      queue.addLast(candidate);
    }
    throw new IllegalStateException(errMsg);
  }

  private void removeFromOwnerOrder(String ownerId, String sessionId) {
    Deque<String> owned = ownerOrders.get(ownerId);
    if (owned != null && owned.remove(sessionId) && owned.isEmpty()) {
      ownerOrders.remove(ownerId);
    }
  }

  private static void validateFrame(TickFrame frame) {
    if (frame == null) {
      throw new IllegalArgumentException("TickFrame must not be null");
    }
    if (!Double.isFinite(frame.playerX()) || !Double.isFinite(frame.playerZ())) {
      throw new IllegalArgumentException("TickFrame coordinates must be finite");
    }
    if (frame.playerHp() < 0 || frame.bossHp() < 0) {
      throw new IllegalArgumentException("TickFrame HP values must be non-negative");
    }
  }

  private static void validateOwnerId(String ownerId) {
    if (ownerId == ANONYMOUS_OWNER) {
      return;
    }
    if (ownerId == null || ownerId.isBlank() || ownerId.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("Blackbox ownerId must not be blank");
    }
  }

  private static void validateSessionId(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      throw new IllegalArgumentException("Blackbox sessionId must not be blank");
    }
  }

  private static void verifyOwner(RingLog log, String ownerId, String sessionId) {
    if (!log.ownerId.equals(ownerId)) {
      throw new SecurityException("Blackbox session access denied: " + sessionId);
    }
  }

  private RingLog requireOwned(String ownerId, String sessionId) {
    validateSessionId(sessionId);
    RingLog log = logs.get(sessionId);
    if (log == null) {
      throw new IllegalStateException("Unknown blackbox session: " + sessionId);
    }
    verifyOwner(log, ownerId, sessionId);
    return log;
  }
}
