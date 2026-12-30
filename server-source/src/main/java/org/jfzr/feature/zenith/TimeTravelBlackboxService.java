/* 【模块职责】确定性战斗时空黑匣服务：环形帧快照录制、任意帧 T 瞬时倒带、反事实分叉与幽灵镜像导出。
 * 【上游入口与下游输出】按 sessionId 记录固定上限的帧状态快照，输出倒带起点与幽灵陪练回放带。
 * 【线程模型与不变量】单会话独立加锁，严格限制每会话容量（默认 600 帧），防止内存无界增长。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅用于练习房/单人复盘与幽灵镜像，禁止改写联机正式战斗历史。
 */

package org.jfzr.feature.zenith;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class TimeTravelBlackboxService {
  public static final int DEFAULT_MAX_SESSIONS = 256;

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
    int head, size;

    RingLog(int capacity) {
      slots = new TickFrame[capacity];
    }

    TickFrame at(int index) {
      return slots[(head + index) % slots.length];
    }

    void append(TickFrame f) {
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
      int lo = 0, hi = size;
      while (lo < hi) {
        int mid = (lo + hi) >>> 1;
        if (at(mid).tick() <= target) {
          lo = mid + 1;
        }
        else {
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
  private final Map<String, RingLog> logs = new ConcurrentHashMap<>();
  private final Deque<String> sessionOrder = new ArrayDeque<>();
  private final Object capacityLock = new Object();

  public TimeTravelBlackboxService(int maxFramesPerSession) {
    this(maxFramesPerSession, DEFAULT_MAX_SESSIONS);
  }

  public TimeTravelBlackboxService(int maxFramesPerSession, int maxSessions) {
    this.maxFramesPerSession = Math.max(16, Math.min(3600, maxFramesPerSession));
    this.maxSessions = Math.max(1, Math.min(4096, maxSessions));
  }

  public int maxFramesPerSession() {
    return maxFramesPerSession;
  }

  public int maxSessions() {
    return maxSessions;
  }

  public int sessionCount() {
    return logs.size();
  }

  public int frameCount(String sessionId) {
    RingLog log = require(sessionId);
    synchronized (log) {
      return log.size;
    }
  }

  public void record(String sessionId, TickFrame frame) {
    validateSessionId(sessionId);
    if (frame == null) {
      throw new IllegalArgumentException("TickFrame must not be null");
    }
    if (!Double.isFinite(frame.playerX()) || !Double.isFinite(frame.playerZ())) {
      throw new IllegalArgumentException("TickFrame coordinates must be finite");
    }
    if (frame.playerHp() < 0 || frame.bossHp() < 0) {
      throw new IllegalArgumentException("TickFrame HP values must be non-negative");
    }
    RingLog log = getOrCreateLog(sessionId);
    synchronized (log) {
      log.append(frame);
    }
  }

  public TickFrame rewind(String sessionId, long targetTick) {
    RingLog log = require(sessionId);
    synchronized (log) {
      return log.rewindTo(targetTick);
    }
  }

  public GhostTape forkCounterfactual(
      String sourceSessionId, String branchSessionId, long forkTick) {
    validateSessionId(branchSessionId);
    RingLog src = require(sourceSessionId);
    List<TickFrame> prefix;
    synchronized (src) {
      prefix = src.prefix(forkTick);
    }
    if (prefix.isEmpty()) {
      throw new IllegalArgumentException("No frames at or before fork tick " + forkTick);
    }
    RingLog branch = new RingLog(maxFramesPerSession);
    prefix.forEach(branch::append);
    registerBranch(branchSessionId, branch, sourceSessionId);
    return new GhostTape(
        branchSessionId, prefix.getFirst().tick(), prefix.getLast().tick(), List.copyOf(prefix));
  }

  public GhostTape exportGhostTape(String sessionId) {
    RingLog log = require(sessionId);
    synchronized (log) {
      List<TickFrame> copy = List.copyOf(log.prefix(Long.MAX_VALUE));
      long start = copy.isEmpty() ? 0L : copy.getFirst().tick();
      long end = copy.isEmpty() ? 0L : copy.getLast().tick();
      return new GhostTape(sessionId, start, end, copy);
    }
  }

  public ReadOnlyReplay openReadOnlyReplay(String sessionId) {
    GhostTape tape = exportGhostTape(sessionId);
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
    synchronized (capacityLock) {
      sessionOrder.remove(sessionId);
      return logs.remove(sessionId) != null;
    }
  }

  private RingLog getOrCreateLog(String sessionId) {
    RingLog existing = logs.get(sessionId);
    if (existing != null) {
      return existing;
    }
    synchronized (capacityLock) {
      RingLog again = logs.get(sessionId);
      if (again != null) {
        return again;
      }
      evictOldestIfFull(null);
      RingLog created = new RingLog(maxFramesPerSession);
      logs.put(sessionId, created);
      sessionOrder.addLast(sessionId);
      return created;
    }
  }

  private void registerBranch(String branchSessionId, RingLog branch, String protectedSessionId) {
    synchronized (capacityLock) {
      if (logs.containsKey(branchSessionId)) {
        throw new IllegalArgumentException("Choose a fresh practice branch name");
      }
      evictOldestIfFull(protectedSessionId);
      logs.put(branchSessionId, branch);
      sessionOrder.addLast(branchSessionId);
    }
  }

  private void evictOldestIfFull(String protectedSessionId) {
    while (logs.size() >= maxSessions && !sessionOrder.isEmpty()) {
      String candidate = sessionOrder.pollFirst();
      if (candidate == null) {
        break;
      }
      if (candidate.equals(protectedSessionId)) {
        if (sessionOrder.isEmpty()) {
          sessionOrder.addLast(candidate);
          throw new IllegalStateException("Blackbox session capacity reached");
        }
        sessionOrder.addLast(candidate);
        continue;
      }
      logs.remove(candidate);
    }
  }

  private static void validateSessionId(String sessionId) {
    if (sessionId == null || sessionId.isBlank()) {
      throw new IllegalArgumentException("Blackbox sessionId must not be blank");
    }
  }

  private RingLog require(String sessionId) {
    RingLog log = logs.get(sessionId);
    if (log == null) {
      throw new IllegalStateException("Unknown blackbox session: " + sessionId);
    }
    return log;
  }
}
