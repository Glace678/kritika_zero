// 【模块职责】将已验证的怪物出生快照写成原有格式。
// 【上游入口与下游输出】NpcSpawnCodec 的普通刷怪入口传入坐标、状态与附加效果。
// 【线程模型与不变量】一个消息一个输出缓冲，不共享房间状态或 RNG。
// 【安全修改指南（供人类与轻量 AI 阅读）】用正常怪物及含状态的场景往返比对字段、长度和顺序。

package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

final class NpcSpawnWriter {
  final ByteArrayOutputStream out = new ByteArrayOutputStream();


  void u16(int u16Index) {
    this.out.write(u16Index);
    this.out.write(u16Index >>> 8);
  }

  void u32(int u32Index) {
    this.u16(u32Index);
    this.u16(u32Index >>> 16);
  }

  void i64(long i64Id) {
    this.u32((int) i64Id);
    this.u32((int) (i64Id >>> 32));
  }

  void bool(boolean enabled) {
    this.out.write(enabled ? 1 : 0);
  }

  void string(String stringKey) {
    NpcSpawnFieldRules.validString(stringKey);
    this.u16(stringKey.length() + 1);
    this.out.writeBytes(stringKey.getBytes(StandardCharsets.UTF_16LE));
    this.u16(0);
  }

  void f32(float amount) {
    NpcSpawnFieldRules.finite(amount);
    this.u32(Float.floatToRawIntBits(amount));
  }

  void vec(NpcSpawnCodec.Vec2 inputVec2) {
    this.f32(inputVec2.x());
    this.f32(inputVec2.z());
  }

  void vec(NpcSpawnCodec.Vec3 inputVec3) {
    this.f32(inputVec3.x());
    this.f32(inputVec3.y());
    this.f32(inputVec3.z());
  }

  void object(String objectKey, int objectIndex) {
    this.u16(NpcSpawnCodec.hash(objectKey));
    this.u16(objectIndex);
  }

  void emptyStatus() {
    this.object("Status", 38510);

    for (String text : NpcSpawnFieldRules.STATUS_CONTAINERS) {
      this.object(text, 14652);
      this.u32(0);
    }
  }

  void buffs(NpcSpawnCodec.Buffs inputBuffs) {
    this.object("Buffs", 28627);
    this.object("List", 14652);
    this.u32(inputBuffs.list().size());

    for (int currentIndex = 0; currentIndex < inputBuffs.list().size(); currentIndex++) {
      this.object("item_" + currentIndex, 32518);
      NpcSpawnCodec.BuffInstance buffInstance = inputBuffs.list().get(currentIndex);
      this.string(buffInstance.buffId());
      this.u32(buffInstance.level());
      this.u32(buffInstance.serial());
      this.u32(buffInstance.casterSerial());
      this.u32(buffInstance.casterOwnerSerial());
      this.u32(buffInstance.targetSerial());
      this.object("EndTime", 30425);
      this.i64(buffInstance.endTimeMicrosSince1400());
      this.f32(buffInstance.duration());
      this.u32(buffInstance.randomSeed());
    }

    this.u32(inputBuffs.nextSerial());
  }

  void bundle(Map<Integer, Double> lookup) {
    this.object("StatusBundle", 52878);
    this.u32(lookup.size());
    lookup.forEach(
        (number, doubleValue) -> {
          this.u32(number);
          this.i64(Double.doubleToRawLongBits(doubleValue));
        });
  }

  byte[] bytes() {
    return this.out.toByteArray();
  }
}
