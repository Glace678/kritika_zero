/* 【模块职责】为本房间的额外实体分配序号并记录成功发布的波次角色。
 * 【上游入口与下游输出】StageWaveRuntime 发布后记账；战斗、塔和服务 NPC 共用相同序号。
 * 【线程模型与不变量】房间事件循环唯一可写；跨线程只读已发布总数；清扇区不回卷序号。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只记录已注册角色，不替代波次资格、脚本许可或原回包顺序。
 */

package org.jfzr.session;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class StageWaveSerials {
  private final Runnable requireOwner;
  private final Set<Integer> spawned = ConcurrentHashMap.newKeySet();
  private int last = Integer.getInteger("jfzr.waveSerialStart", 505800);
  private volatile int publishedCount;
  private volatile boolean retired;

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

  public boolean isRetired() {
    return retired;
  }

  void retire() {
    retired = true;
    spawned.clear();
    publishedCount = 0;
  }

  public int next() {
    if (retired) {
      throw new IllegalStateException("Wave serials retired");
    }
    requireOwner.run();
    if (retired) {
      throw new IllegalStateException("Wave serials retired");
    }
    if (last == Integer.MAX_VALUE) {
      throw new IllegalStateException("Wave serial space exhausted");
    }
    return ++last;
  }

  public void emitted(int serial) {
    if (retired) {
      return;
    }
    requireOwner.run();
    if (retired) {
      return;
    }
    synchronized (spawned) {
      if (spawned.add(serial)) {
        publishedCount = spawned.size();
      }
    }
  }

  public boolean contains(int serial) {
    if (retired) {
      return false;
    }
    requireOwner.run();
    if (retired) {
      return false;
    }
    synchronized (spawned) {
      return spawned.contains(serial);
    }
  }

  public int publishedCount() {
    return publishedCount;
  }

  public void clearSector() {
    if (retired) {
      return;
    }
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
