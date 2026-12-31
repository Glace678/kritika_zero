// 【模块职责】旁观自有权威道场每个已结束的 tick，并把匿名样本交单独写线程。
// 【上下游】只接创建时已存在的角色与怪物；写本工程 KD2，不读账户、原版技能或网络报文。
// 【不变量】所有者线程绝不等待压缩；队列满或 I/O 失败时停止录制，不延迟/改变道场。
// 【修改指南】记录的血量、警告和坐标均属独立教学；没有 MP、技能 ID 或暴击证据就保留 UNKNOWN。
package org.jfzr.feature.dojo;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.*;
import org.jfzr.feature.replay.MatchReplayArchiveService;
import org.jfzr.runtime.p18.ArenaPacketPool;

final class DojoReplayCapture {
  static final int MAX_DOJO_FRAMES = 72_000;
  private static final double MAX_ABS_COORD = 1000.0;
  private static final int[][] END = new int[0][];
  private final ArrayBlockingQueue<int[][]> queue = new ArrayBlockingQueue<>(512);
  private final ArenaPacketPool framesPool;
  private final SparringRoom sourceRoom;
  private final List<TieredMonsterBrain> tracks;
  private final int[] priorHp;
  final Thread worker;
  private volatile Exception failed;
  private volatile boolean cancel;
  private long lastObservedTick;
  private int frames;

  DojoReplayCapture(SparringRoom room, Path target, Path zstd) throws IOException {
    sourceRoom = Objects.requireNonNull(room, "sparring room required");
    if (room.tick < 0) {
      throw new IllegalArgumentException("non-negative starting tick required");
    }
    Objects.requireNonNull(room.player, "sparring room player required");
    if (room.player.hp < 0) {
      throw new IllegalArgumentException("non-negative initial player HP required");
    }
    tracks = List.copyOf(room.mobs);
    if (tracks.size() > 15) {
      throw new IOException("at most fifteen observed dojo NPCs");
    }
    priorHp = new int[tracks.size() + 1];
    priorHp[0] = room.player.hp;
    for (int i = 0; i < tracks.size(); i++) {
      int hp = tracks.get(i).health;
      if (hp < 0) {
        throw new IllegalArgumentException("non-negative initial NPC HP required");
      }
      priorHp[i + 1] = hp;
    }
    lastObservedTick = room.tick;
    framesPool = new ArenaPacketPool(512, priorHp.length, 11);
    var sink =
        new MatchReplayArchiveService(
            target, zstd, MatchReplayArchiveService.Source.OBSERVED_DOJO, 20, priorHp.length);
    worker = Thread.ofVirtual().name("p18-replay-zstd").start(() -> drain(sink));
  }

  private void drain(MatchReplayArchiveService sink) {
    try (sink) {
      while (!cancel) {
        int[][] q = queue.take();
        if (q == END) {
          break;
        }
        if (!appendBorrowed(sink, q)) {
          return;
        }
      }
      if (!cancel && failed == null) {
        sink.seal();
      }
    } catch (IOException | InterruptedException | RuntimeException e) {
      if (failed == null) {
        failed = e;
      }
      cancel = true;
    } finally {
      releaseQueuedFrames();
    }
  }

  private boolean appendBorrowed(MatchReplayArchiveService sink, int[][] frame) throws IOException {
    try {
      if (cancel) {
        return false;
      }
      sink.append(frame);
      return true;
    } finally {
      framesPool.release(frame);
    }
  }

  private void fail(String message) {
    if (failed == null) {
      failed = new IOException(message);
    }
    cancel = true;
  }

  private void releaseQueuedFrames() {
    int[][] q;
    while ((q = queue.poll()) != null) {
      if (q != END) {
        framesPool.release(q);
      }
    }
  }

  private boolean validateObservation(SparringRoom room) {
    if (room != sourceRoom) {
      fail("observed room does not match bound sparring room");
      return false;
    }
    if (room.tick <= 0 || room.tick <= lastObservedTick) {
      fail("non-monotonic dojo replay tick: " + room.tick + " <= " + lastObservedTick);
      return false;
    }
    if (frames >= MAX_DOJO_FRAMES) {
      fail("dojo replay frame limit reached");
      return false;
    }
    if (room.player == null) {
      fail("missing sparring room player");
      return false;
    }
    return true;
  }

  private boolean sampleRoom(SparringRoom room, int[][] a) {
    int flags = room.player.guard ? 1 : 0;
    if (room.player.side != 0) {
      flags |= 2;
    }
    if (!sample(a[0], 0, room.player.at, room.player.hp, flags)) {
      return false;
    }
    for (int i = 0; i < tracks.size(); i++) {
      var mob = tracks.get(i);
      if (!sample(a[i + 1], i + 1, mob.at, mob.health, mob.plan == null ? 0 : 4)) {
        return false;
      }
    }
    return true;
  }

  void observe(SparringRoom room) {
    if (failed != null || cancel || !validateObservation(room)) {
      return;
    }
    int[][] a = framesPool.tryBorrow();
    if (a == null) {
      fail("recording pool exhausted; match unaffected");
      return;
    }
    if (!sampleRoom(room, a)) {
      framesPool.release(a);
      fail("invalid dojo replay sample; match unaffected");
      return;
    }
    if (!queue.offer(a)) {
      framesPool.release(a);
      fail("recording queue full; match unaffected");
      return;
    }
    lastObservedTick = room.tick;
    frames++;
  }

  private static boolean validCoord(double value) {
    return Double.isFinite(value) && Math.abs(value) <= MAX_ABS_COORD;
  }

  private boolean sample(int[] a, int track, DojoSpace.Point p, int hp, int flags) {
    if (p == null || hp < 0 || !validCoord(p.x()) || !validCoord(p.y()) || !validCoord(p.z())) {
      return false;
    }
    Arrays.fill(a, MatchReplayArchiveService.UNKNOWN);
    a[0] = (int) Math.round(p.x() * 1000.0);
    a[1] = (int) Math.round(p.y() * 1000.0);
    a[2] = (int) Math.round(p.z() * 1000.0);
    a[5] = hp;
    a[8] = Math.max(0, priorHp[track] - hp);
    a[9] = flags;
    priorHp[track] = hp;
    return true;
  }

  int finish() throws IOException {
    if (failed != null || cancel) {
      abort();
      throw new IOException("recording failed", failed);
    }
    try {
      if (!queue.offer(END, 2, TimeUnit.SECONDS)) {
        abort();
        throw new IOException("could not finish replay");
      }
      worker.join(8500);
      if (worker.isAlive()) {
        throw new IOException("recorder did not finish");
      }
      if (failed != null || cancel) {
        abort();
        throw new IOException("recording failed", failed);
      }
      return frames;
    } catch (IOException failure) {
      abort();
      throw failure;
    } catch (InterruptedException e) {
      abort();
      Thread.currentThread().interrupt();
      throw new IOException("interrupted replay finish", e);
    }
  }

  void abort() {
    cancel = true;
    releaseQueuedFrames();
    queue.offer(END);
    if (worker.isAlive()) {
      worker.interrupt();
      try {
        worker.join(2_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    releaseQueuedFrames();
  }
}
