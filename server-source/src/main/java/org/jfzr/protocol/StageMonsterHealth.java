/*
 * 【模块职责】管理房间真实怪物的最大、当前生命值及扇区级清除。
 * 【上游入口与下游输出】StageCombatState 出生、命中与脚本退休调用，观察者读取单实体不可变值。
 * 【线程模型与不变量】只允许房间所有者更新；每次发布一个不可变实体；清除时一次换表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】生命值存储不授权命中或死亡；退休仍须通过原许可。
 */
package org.jfzr.protocol;

import java.util.concurrent.ConcurrentHashMap;

final class StageMonsterHealth {
  private static final Vital ABSENT = new Vital(-1., -1.);
  private final Runnable owner;
  private volatile ConcurrentHashMap<Integer, Vital> values = new ConcurrentHashMap<>();

  private record Vital(double maximum, double remaining) {}

  StageMonsterHealth(Runnable owner) {
    this.owner = owner;
  }

  void requireOwner() {
    owner.run();
  }

  double remaining(int serial) {
    return values.getOrDefault(serial, ABSENT).remaining();
  }

  double maximum(int serial) {
    double hp = values.getOrDefault(serial, ABSENT).maximum();
    return Double.isFinite(hp) && hp > 0. ? hp : -1.;
  }

  void setRemaining(int serial, double hp) {
    requireOwner();
    var prior = values.getOrDefault(serial, ABSENT);
    values.put(serial, new Vital(prior.maximum(), hp));
  }

  void setMaximum(int serial, double hp) {
    requireOwner();
    var prior = values.getOrDefault(serial, ABSENT);
    values.put(serial, new Vital(hp, prior.remaining()));
  }

  void retire(int serial) {
    requireOwner();
    values.remove(serial);
  }

  void clearRemaining() {
    requireOwner();
    var next = new ConcurrentHashMap<Integer, Vital>();
    for (var entry : values.entrySet()) {
      double maximum = entry.getValue().maximum();
      if (Double.isFinite(maximum) && maximum > 0.) {
        next.put(entry.getKey(), new Vital(maximum, -1.));
      }
    }
    values = next;
  }

  void clearSector() {
    requireOwner();
    values = new ConcurrentHashMap<>();
  }
}
