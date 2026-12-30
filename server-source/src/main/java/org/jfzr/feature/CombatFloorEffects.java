// 【模块职责】解除已记录的状态并维护地面效果的位置、有效期和计数。
// 【上游入口与下游输出】P12CombatReports 分派已声明操作后传入包读取器与对应角色状态。
// 【线程模型与不变量】复用同一 BuffTickScheduler；只在动作生效时累加对应统计。
// 【安全修改指南（供人类与轻量 AI 阅读）】回归核对添加、移除和更新三种地面效果与状态清除，不改伤害或持续时间。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.combat.BuffTickScheduler;
import org.jfzr.feature.P12CombatReports.ActorReportState;
import org.jfzr.protocol.PacketReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class CombatFloorEffects {
  private static final Logger log = LoggerFactory.getLogger(CombatFloorEffects.class);
  private static final int MAX_FLOOR_ID_LENGTH = 128;
  private static final long OWNERSHIP_WARN_INTERVAL_MS = 5_000L;
  private static final AtomicLong LAST_OWNERSHIP_WARN_MS = new AtomicLong(0L);

  private CombatFloorEffects() {}

  static void warnOwnershipMismatch(int opcode, int sessionOwner, int packetOwner) {
    long nowMs = System.currentTimeMillis();
    long prev = LAST_OWNERSHIP_WARN_MS.get();
    if (nowMs - prev >= OWNERSHIP_WARN_INTERVAL_MS
        && LAST_OWNERSHIP_WARN_MS.compareAndSet(prev, nowMs)) {
      log.warn(
          "[combat] Rejected buff/floor uplink opcode={} due to owner mismatch (session={}, packet={})",
          opcode, sessionOwner, packetOwner);
    }
  }

  static void applyDetachById(
      PacketReader r, int ownerSerial, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (r.remaining() < 6) {
      return;
    }
    int target = (int) r.u32();
    if (target != ownerSerial) {
      warnOwnershipMismatch(P12CombatReports.OP_DETACH_BY_ID, ownerSerial, target);
      return;
    }
    String id = CombatReportValues.readWstr(r);
    int count = r.remaining() >= 2 ? r.u16() : 1;
    state.buffDetachCount += buffs.detachById(ownerSerial, id, Math.max(1, count), nowMs);
  }

  static void applyDetachByCategory(
      PacketReader r, int ownerSerial, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (r.remaining() < 6) {
      return;
    }
    int target = (int) r.u32();
    if (target != ownerSerial) {
      warnOwnershipMismatch(P12CombatReports.OP_DETACH_BY_CAT, ownerSerial, target);
      return;
    }
    String cat = CombatReportValues.readWstr(r);
    state.buffDetachCount += buffs.detachByCategory(ownerSerial, cat, nowMs);
  }

  static void applyRemoveFloor(
      PacketReader r, int ownerSerial, ActorReportState state, BuffTickScheduler buffs) {
    if (r.remaining() < 8) {
      return;
    }
    int owner = (int) r.u32();
    int floorSerial = (int) r.u32();
    if (owner != ownerSerial) {
      warnOwnershipMismatch(P12CombatReports.OP_REMOVE_FLOOR, ownerSerial, owner);
      return;
    }
    if (buffs.removeFloor(ownerSerial, floorSerial)) {
      state.floorOpCount++;
    }
  }

  static void applyAddFloor(
      PacketReader r, int ownerSerial, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (r.remaining() < 12) {
      return;
    }
    int owner = (int) r.u32();
    int serial = (int) r.u32();
    if (owner != ownerSerial) {
      warnOwnershipMismatch(P12CombatReports.OP_ADD_FLOOR, ownerSerial, owner);
      return;
    }
    String floorId = readBoundedFloorId(r);
    if (floorId == null) {
      return;
    }
    float dur = r.remaining() >= 4 ? CombatReportValues.readF32(r) : 10.0F;
    if (!Float.isFinite(dur) || dur <= 0.0F) {
      return;
    }
    long durationMs = (long) (dur * 1000.0F);
    if (durationMs <= 0L || durationMs > BuffTickScheduler.MAX_FLOOR_DURATION_MS) {
      return;
    }
    long endMs = saturatingAdd(nowMs, durationMs);
    if (buffs.tryAddFloor(new BuffTickScheduler.FloorEffect(
        ownerSerial, serial, floorId, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 1.0F, endMs, true))) {
      state.floorOpCount++;
    }
  }

  static void applyChangeFloor(
      PacketReader r, int ownerSerial, ActorReportState state, BuffTickScheduler buffs) {
    if (r.remaining() < 32) {
      return;
    }
    int owner = (int) r.u32();
    int serial = (int) r.u32();
    if (owner != ownerSerial) {
      warnOwnershipMismatch(P12CombatReports.OP_CHANGE_FLOOR, ownerSerial, owner);
      return;
    }
    float px = CombatReportValues.readF32(r), py = CombatReportValues.readF32(r), pz = CombatReportValues.readF32(r);
    float dx = CombatReportValues.readF32(r), dy = CombatReportValues.readF32(r), dz = CombatReportValues.readF32(r);
    if (buffs.updateFloor(ownerSerial, serial, px, py, pz, dx, dy, dz)) {
      state.floorOpCount++;
    }
  }

  private static String readBoundedFloorId(PacketReader r) {
    if (r.remaining() < 2) {
      return null;
    }
    int units = r.u16();
    if (units <= 0 || units > MAX_FLOOR_ID_LENGTH + 1 || units * 2 > r.remaining()) {
      return null;
    }
    byte[] raw = r.bytes(units * 2);
    int len = raw.length >= 2 && raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0
        ? raw.length - 2 : raw.length;
    String value = new String(raw, 0, len, StandardCharsets.UTF_16LE);
    if (value.isBlank() || value.length() > MAX_FLOOR_ID_LENGTH) {
      return null;
    }
    return value;
  }

  private static long saturatingAdd(long base, long delta) {
    long sum = base + delta;
    if (((base ^ sum) & (delta ^ sum)) < 0L) {
      return delta >= 0L ? Long.MAX_VALUE : Long.MIN_VALUE;
    }
    return sum;
  }
}
