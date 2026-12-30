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
  private static final int ADD_FLOOR_TAIL_BYTES_EMPTY_POINTS = 77;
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
    String id = CombatReportValues.readWstrStrict(r);
    if (id == null) {
      return;
    }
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
    String cat = CombatReportValues.readWstrStrict(r);
    if (cat == null) {
      return;
    }
    state.buffDetachCount += buffs.detachByCategory(ownerSerial, cat, nowMs);
  }

  static void applyRemoveFloor(
      PacketReader r, int ownerSerial, ActorReportState state, BuffTickScheduler buffs) {
    if (r.remaining() < 12) {
      return;
    }
    r.u32();
    int creator = (int) r.u32();
    int floorSerial = (int) r.u32();
    if (creator != ownerSerial) {
      warnOwnershipMismatch(P12CombatReports.OP_REMOVE_FLOOR, ownerSerial, creator);
      return;
    }
    if (buffs.removeFloor(ownerSerial, floorSerial)) {
      state.floorOpCount++;
    }
  }

  static void applyAddFloor(
      PacketReader r, int ownerSerial, ActorReportState state, BuffTickScheduler buffs, long nowMs) {
    if (r.remaining() < 18) {
      return;
    }
    r.u32();
    int creator = (int) r.u32();
    int serial = (int) r.u32();
    if (creator != ownerSerial) {
      warnOwnershipMismatch(P12CombatReports.OP_ADD_FLOOR, ownerSerial, creator);
      return;
    }
    r.u32();
    String infoId = readBoundedFloorId(r);
    if (infoId == null || r.remaining() < ADD_FLOOR_TAIL_BYTES_EMPTY_POINTS) {
      return;
    }
    r.u32();
    r.u32();
    long floorPointCount = r.u32();
    if (floorPointCount != 0L) {
      log.warn(
          "[combat] Rejected OP_ADD_FLOOR with unsupported non-empty FloorPoints count={} for creator={}",
          floorPointCount,
          creator);
      return;
    }
    r.bytes(24);
    float[] pos = P12CombatReports.readVec3(r);
    float[] dir = P12CombatReports.readVec3(r);
    r.bytes(13);
    float dur = CombatReportValues.readFiniteF32(r);
    if (!CombatReportValues.isFiniteVec3(pos)
        || !CombatReportValues.isFiniteVec3(dir)
        || !Float.isFinite(dur)
        || dur <= 0.0F) {
      return;
    }
    long durationMs = (long) (dur * 1000.0F);
    if (durationMs <= 0L || durationMs > BuffTickScheduler.MAX_FLOOR_DURATION_MS) {
      return;
    }
    long endMs = saturatingAdd(nowMs, durationMs);
    if (buffs.tryAddFloor(
        new BuffTickScheduler.FloorEffect(
            ownerSerial,
            serial,
            infoId,
            pos[0],
            pos[1],
            pos[2],
            dir[0],
            dir[1],
            dir[2],
            endMs,
            true))) {
      state.floorOpCount++;
    }
  }

  static void applyChangeFloor(
      PacketReader r, int ownerSerial, ActorReportState state, BuffTickScheduler buffs) {
    if (r.remaining() < 36) {
      return;
    }
    r.u32();
    int creator = (int) r.u32();
    int serial = (int) r.u32();
    if (creator != ownerSerial) {
      warnOwnershipMismatch(P12CombatReports.OP_CHANGE_FLOOR, ownerSerial, creator);
      return;
    }
    float[] pos = P12CombatReports.readVec3(r);
    float[] dir = P12CombatReports.readVec3(r);
    if (!CombatReportValues.isFiniteVec3(pos) || !CombatReportValues.isFiniteVec3(dir)) {
      return;
    }
    if (buffs.updateFloor(ownerSerial, serial, pos[0], pos[1], pos[2], dir[0], dir[1], dir[2])) {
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
