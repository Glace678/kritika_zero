/* 【模块职责】确定性战斗时空黑匣服务：环形帧快照录制、任意帧 T 瞬时倒带、反事实分叉与幽灵镜像导出。
 * 【上游入口与下游输出】按 sessionId 记录固定上限的帧状态快照，输出倒带起点与幽灵陪练回放带。
 * 【线程模型与不变量】单会话独立加锁，严格限制每会话容量（默认 600 帧），防止内存无界增长。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅用于练习房/单人复盘与幽灵镜像，禁止改写联机正式战斗历史。
 */

package org.jfzr.feature.zenith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class TimeTravelBlackboxService {
  public record TickFrame(
      long tick,
      double playerX,
      double playerZ,
      int playerHp,
      int bossHp,
      int inputWord,
      long stateHash) {}

  public record GhostTape(String sessionId, long startTick, long endTick, List<TickFrame> frames) {}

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
  private final Map<String, RingLog> logs = new ConcurrentHashMap<>();

  public TimeTravelBlackboxService(int maxFramesPerSession) {
    this.maxFramesPerSession = Math.max(16, Math.min(3600, maxFramesPerSession));
  }

  public void record(String sessionId, TickFrame frame) {
    RingLog log = logs.computeIfAbsent(sessionId, k -> new RingLog(maxFramesPerSession));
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
    if (logs.putIfAbsent(branchSessionId, branch) != null) {
      throw new IllegalArgumentException("Choose a fresh practice branch name");
    }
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

  /** 固定匿名双席、独立离线所有者。没有接受正式房间、外部状态、账号或存档的构造路径。 */
  public org.jfzr.pvp.arena.PracticeTimebox openLocalPractice() {
    return new org.jfzr.pvp.arena.PracticeTimebox();
  }

  public boolean closePractice(String sessionId) {
    return logs.remove(sessionId) != null;
  }

  private RingLog require(String sessionId) {
    RingLog log = logs.get(sessionId);
    if (log == null) {
      throw new IllegalStateException("Unknown blackbox session: " + sessionId);
    }
    return log;
  }
}
