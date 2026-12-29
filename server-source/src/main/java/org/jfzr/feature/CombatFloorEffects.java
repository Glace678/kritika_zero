// 【模块职责】解除已记录的状态并维护地面效果的位置、有效期和计数。
// 【上游入口与下游输出】P12CombatReports 分派已声明操作后传入包读取器与对应角色状态。
// 【线程模型与不变量】复用同一 BuffTickScheduler；只在动作生效时累加对应统计。
// 【安全修改指南（供人类与轻量 AI 阅读）】回归核对添加、移除和更新三种地面效果与状态清除，不改伤害或持续时间。

package org.jfzr.feature;

import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.feature.P12CombatReports.ActorReportState;
import org.jfzr.protocol.PacketReader;

final class CombatFloorEffects {
  private CombatFloorEffects() {}

  static void applyDetachById(
      PacketReader r, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (r.remaining() < 6) {
      return;
    }
    int target = (int) r.u32();
    String id = CombatReportValues.readWstr(r);
    int count = r.remaining() >= 2 ? r.u16() : 1;
    state.buffDetachCount += buffs.detachById(target, id, Math.max(1, count), nowMs);
  }

  static void applyDetachByCategory(
      PacketReader r, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (r.remaining() < 6) {
      return;
    }
    int target = (int) r.u32();
    String cat = CombatReportValues.readWstr(r);
    state.buffDetachCount += buffs.detachByCategory(target, cat, nowMs);
  }

  static void applyRemoveFloor(
      PacketReader r, ActorReportState state, BuffTickScheduler buffs) {
    if (r.remaining() >= 8 && buffs.removeFloor((int) r.u32(), (int) r.u32())) {
      state.floorOpCount++;
    }
  }

  static void applyAddFloor(
      PacketReader r, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (r.remaining() < 12) {
      return;
    }
    int owner = (int) r.u32();
    int serial = (int) r.u32();
    String floorId = r.remaining() >= 2 ? CombatReportValues.readWstr(r) : "";
    float dur = r.remaining() >= 4 ? CombatReportValues.readF32(r) : 10.0F;
    long endMs = dur > 0.0F ? nowMs + (long) (dur * 1000.0F) : Long.MAX_VALUE;
    buffs.addFloor(new BuffTickScheduler.FloorEffect(
        owner, serial, floorId, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, endMs, true));
    state.floorOpCount++;
  }

  static void applyChangeFloor(
      PacketReader r, ActorReportState state, BuffTickScheduler buffs) {
    if (r.remaining() < 32) {
      return;
    }
    int owner = (int) r.u32();
    int serial = (int) r.u32();
    float positionX = CombatReportValues.readF32(r);
    float positionY = CombatReportValues.readF32(r);
    float positionZ = CombatReportValues.readF32(r);
    float directionX = CombatReportValues.readF32(r);
    float directionY = CombatReportValues.readF32(r);
    float directionZ = CombatReportValues.readF32(r);
    if (buffs.updateFloor(owner, serial, positionX, positionY, positionZ,
        directionX, directionY, directionZ)) {
      state.floorOpCount++;
    }
  }
}
