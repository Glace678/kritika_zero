/* 【模块职责】为本房间的额外实体分配序号并记录成功发布的波次角色。
 * 【上游入口与下游输出】StageWaveRuntime 发布后记账；战斗、塔和服务 NPC 共用相同序号。
 * 【线程模型与不变量】房间事件循环唯一可写；跨线程只读已发布总数；清扇区不回卷序号。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只记录已注册角色，不替代波次资格、脚本许可或原回包顺序。
 */

package org.jfzr.session;

import java.util.HashSet;
import java.util.Set;

public final class StageWaveSerials {
  private final Runnable requireOwner;
  private final Set<Integer> spawned = new HashSet<>();
  private int last = Integer.getInteger("jfzr.waveSerialStart", 505800);
  private volatile int publishedCount;

  StageWaveSerials(Runnable requireOwner) {
    this.requireOwner = requireOwner;
  }

  public static StageWaveSerials offline() {
    Thread owner = Thread.currentThread();
    return new StageWaveSerials(() -> {
      if (Thread.currentThread() != owner) {
        throw new IllegalStateException("Offline wave serials belong to their defining thread");
      }
    });
  }

  public int next() {
    requireOwner.run();
    return ++last;
  }

  public void emitted(int serial) {
    requireOwner.run();
    synchronized (spawned) {
      if (spawned.add(serial)) {
        publishedCount = spawned.size();
      }
    }
  }

  public boolean contains(int serial) {
    requireOwner.run();
    synchronized (spawned) {
      return spawned.contains(serial);
    }
  }

  public int publishedCount() {
    return publishedCount;
  }

  public void clearSector() {
    requireOwner.run();
    synchronized (spawned) {
      spawned.clear();
      publishedCount = 0;
    }
  }

  void retire() {
    synchronized (spawned) {
      spawned.clear();
      publishedCount = 0;
    }
  }
}
