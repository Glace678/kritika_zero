// 【模块职责】旁观自有权威道场每个已结束的 tick，并把匿名样本交单独写线程。
// 【上下游】只接创建时已存在的角色与怪物；写本工程 KD2，不读账户、原版技能或网络报文。
// 【不变量】所有者线程绝不等待压缩；队列满或 I/O 失败时停止录制，不延迟/改变道场。
// 【修改指南】记录的血量、警告和坐标均属独立教学；没有 MP、技能 ID 或暴击证据就保留 UNKNOWN。
package org.jfzr.feature.dojo;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.*;
import org.jfzr.feature.replay.MatchReplayArchiveService;
import org.jfzr.runtime.p18.ArenaPacketPool;

final class DojoReplayCapture {
  private static final int[][] END = new int[0][];
  private final ArrayBlockingQueue<int[][]> queue = new ArrayBlockingQueue<>(512);
  private final ArenaPacketPool framesPool;
  private final List<TieredMonsterBrain> tracks;
  private final int[] priorHp;
  private final Thread worker;
  private volatile Exception failed;
  private volatile boolean cancel;
  private int frames;

  DojoReplayCapture(SparringRoom room, Path target, Path zstd) throws IOException {
    tracks = List.copyOf(room.mobs);
    if (tracks.size() > 15) {
      throw new IOException("at most fifteen observed dojo NPCs");
    }
    priorHp = new int[tracks.size() + 1];
    framesPool = new ArenaPacketPool(512, priorHp.length, 11);
    priorHp[0] = room.player.hp;
    for (int i = 0; i < tracks.size(); i++) {
      priorHp[i + 1] = tracks.get(i).health;
    }
    var sink =
        new MatchReplayArchiveService(
            target, zstd, MatchReplayArchiveService.Source.OBSERVED_DOJO, 20, priorHp.length);
    worker = Thread.ofVirtual().name("p18-replay-zstd").start(() -> drain(sink));
  }

  private void drain(MatchReplayArchiveService sink) {
    try (sink) {
      while (true) {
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
      failed = e;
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

  void observe(SparringRoom room) {
    if (failed != null || cancel) {
      return;
    }
    int[][] a = framesPool.tryBorrow();
    if (a == null) {
      failed = new IOException("recording pool exhausted; match unaffected");
      cancel = true;
      return;
    }
    int flags = room.player.guard ? 1 : 0;
    if (room.player.side != 0) {
      flags |= 2;
    }
    sample(a[0], 0, room.player.at, room.player.hp, flags);
    for (int i = 0; i < tracks.size(); i++) {
      var mob = tracks.get(i);
      sample(a[i + 1], i + 1, mob.at, mob.health, mob.plan == null ? 0 : 4);
    }
    if (!queue.offer(a)) {
      framesPool.release(a);
      failed = new IOException("recording queue full; match unaffected");
      cancel = true;
      return;
    }
    frames++;
  }

  private void sample(int[] a, int track, DojoSpace.Point p, int hp, int flags) {
    Arrays.fill(a, MatchReplayArchiveService.UNKNOWN);
    a[0] = (int) Math.round(p.x() * 1000);
    a[1] = (int) Math.round(p.y() * 1000);
    a[2] = (int) Math.round(p.z() * 1000);
    a[5] = hp;
    a[8] = Math.max(0, priorHp[track] - hp);
    a[9] = flags;
    priorHp[track] = hp;
  }

  int finish() throws IOException {
    try {
      if (!worker.isAlive() && failed != null) {
        throw new IOException("recording failed", failed);
      }
      if (!queue.offer(END, 2, TimeUnit.SECONDS)) {
        throw new IOException("could not finish replay");
      }
      worker.join(8500);
      if (worker.isAlive()) {
        throw new IOException("recorder did not finish");
      }
      if (failed != null) {
        throw new IOException("recording failed", failed);
      }
      return frames;
    } catch (IOException failure) {
      abort();
      throw failure;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      abort();
      throw new IOException("interrupted replay finish", e);
    }
  }

  void abort() {
    cancel = true;
    int[][] frame;
    while ((frame = queue.poll()) != null) {
      if (frame != END) {
        framesPool.release(frame);
      }
    }
    queue.offer(END);
  }
}
