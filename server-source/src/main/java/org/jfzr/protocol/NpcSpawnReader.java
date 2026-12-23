// 【模块职责】读取普通怪物出生字段、状态、附加效果及各字段位置。
// 【上游入口与下游输出】NpcSpawnCodec 解码两类创建消息时实例化本读取器。
// 【线程模型与不变量】每包一个游标，只读其输入；范围检查与字段消费顺序保持原样。
// 【安全修改指南（供人类与轻量 AI 阅读）】用正常波次、双向编解码及已知字段位置核对结果，不跳过既有检查。

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

final class NpcSpawnReader {
  private final byte[] body;
  private final List<NpcSpawnCodec.Field> fields = new ArrayList<>();
  private int pos;

  NpcSpawnReader(byte[] payload) {
    this.body = Objects.requireNonNull(payload);
  }

  IllegalArgumentException error(String errorKey) {
    return new IllegalArgumentException(errorKey + " at byte " + this.pos);
  }

  void need(int needIndex) {
    if (needIndex < 0 || needIndex > this.body.length - this.pos) {
      throw this.error("Truncated NPC packet");
    }
  }

  int raw16() {
    this.need(2);
    int number = this.body[this.pos] & 255 | (this.body[this.pos + 1] & 255) << 8;
    this.pos += 2;
    return number;
  }

  int raw32() {
    return this.raw16() | this.raw16() << 16;
  }

  long raw64() {
    return Integer.toUnsignedLong(this.raw32()) | Integer.toUnsignedLong(this.raw32()) << 32;
  }

  <T> T field(String fieldKey, String inputFieldKey, int fieldIndex, T entryValue) {
    this.fields.add(
        new NpcSpawnCodec.Field(
            fieldKey, inputFieldKey, fieldIndex, this.pos - fieldIndex, entryValue));
    return (T) entryValue;
  }

  int u32(String u32Key) {
    int number = this.pos;
    int currentRaw32 = this.raw32();
    this.field(u32Key, "u32", number, Integer.toUnsignedLong(currentRaw32));
    return currentRaw32;
  }

  int i32(String i32Key) {
    int number = this.pos;
    int currentRaw32 = this.raw32();
    return this.<Integer>field(i32Key, "i32", number, currentRaw32);
  }

  long i64(String i64Key) {
    int number = this.pos;
    return this.<Long>field(i64Key, "i64", number, this.raw64());
  }

  float rawFloat() {
    float intBitsToFloat = Float.intBitsToFloat(this.raw32());
    NpcSpawnFieldRules.finite(intBitsToFloat);
    return intBitsToFloat;
  }

  NpcSpawnCodec.Vec2 vec2(String vec2Key) {
    int number = this.pos;
    return this.field(
        vec2Key, "vec2f", number, new NpcSpawnCodec.Vec2(this.rawFloat(), this.rawFloat()));
  }

  NpcSpawnCodec.Vec3 vec3(String vec3Key) {
    int number = this.pos;
    return this.field(
        vec3Key,
        "vec3f",
        number,
        new NpcSpawnCodec.Vec3(this.rawFloat(), this.rawFloat(), this.rawFloat()));
  }

  boolean bool(String boolKey) {
    int number = this.pos;
    this.need(1);
    int currentNumber = this.body[this.pos++] & 255;
    if (currentNumber > 1) {
      throw this.error("Invalid boolean");
    } else {
      return this.<Boolean>field(boolKey, "bool", number, currentNumber == 1);
    }
  }

  String string(String stringKey) {
    int number = this.pos;
    int currentRaw16 = this.raw16();
    if (currentRaw16 == 0) {
      throw this.error("Missing wire string NUL");
    } else {
      this.need(currentRaw16 * 2);
      if (this.body[this.pos + currentRaw16 * 2 - 2] == 0
          && this.body[this.pos + currentRaw16 * 2 - 1] == 0) {
        String text =
            new String(this.body, this.pos, (currentRaw16 - 1) * 2, StandardCharsets.UTF_16LE);
        NpcSpawnFieldRules.validString(text);
        this.pos += currentRaw16 * 2;
        return this.field(stringKey, "wstring", number, text);
      } else {
        throw this.error("Missing wire string NUL");
      }
    }
  }

  void object(String objectKey, int objectIndex) {
    int number = this.pos;
    int currentRaw16 = this.raw16();
    int localRaw16 = this.raw16();
    if (currentRaw16 == NpcSpawnCodec.hash(objectKey) && localRaw16 == objectIndex) {
      this.fields.add(
          new NpcSpawnCodec.Field(objectKey + ".$fieldTag", "u16", number, 2, currentRaw16));
      this.fields.add(
          new NpcSpawnCodec.Field(objectKey + ".$typeTag", "u16", number + 2, 2, localRaw16));
    } else {
      throw this.error("Unexpected " + objectKey + " object header");
    }
  }

  void emptyStatus() {
    this.object("Status", 38510);

    for (String text : NpcSpawnFieldRules.STATUS_CONTAINERS) {
      this.object(text, 14652);
      if (this.u32("Status." + text + ".size") != 0) {
        throw this.error("Nonempty " + text + " requires a proven entry codec");
      }
    }
  }

  NpcSpawnCodec.Buffs buffs() {
    this.object("Buffs", 28627);
    this.object("List", 14652);
    int currentU32 = this.u32("Buffs.List.size");
    if (currentU32 >= 0 && currentU32 <= (this.body.length - this.pos) / 48) {
      ArrayList entries = new ArrayList();

      for (int currentIndex = 0; currentIndex < currentU32; currentIndex++) {
        this.object("item_" + currentIndex, 32518);
        String text = "Buffs.List[" + currentIndex + "].";
        String currentString = this.string(text + "BuffId");
        int localU32 = this.u32(text + "Level");
        int u322 = this.u32(text + "Serial");
        int u323 = this.u32(text + "CasterSerial");
        int u324 = this.u32(text + "CasterOwnerSerial");
        int u325 = this.u32(text + "TargetSerial");
        this.object("EndTime", 30425);
        long currentI64 = this.i64(text + "EndTime.MicrosecondsSince1400");
        int number = this.pos;
        float currentRawFloat = this.rawFloat();
        this.field(text + "Duration", "f32", number, currentRawFloat);
        int u326 = this.u32(text + "RandomSeed");
        entries.add(
            new NpcSpawnCodec.BuffInstance(
                currentString,
                localU32,
                u322,
                u323,
                u324,
                u325,
                currentI64,
                currentRawFloat,
                u326));
      }

      return new NpcSpawnCodec.Buffs(entries, this.u32("Buffs.NextSerial"));
    } else {
      throw this.error("Invalid BuffInstance count");
    }
  }

  Map<Integer, Double> bundle() {
    this.object("StatusBundle", 52878);
    int currentU32 = this.u32("StatusBundle.size");
    if (currentU32 >= 0 && (long) currentU32 * 12L <= (long) (this.body.length - this.pos)) {
      LinkedHashMap orderedLookup = new LinkedHashMap();

      for (int currentIndex = 0; currentIndex < currentU32; currentIndex++) {
        int localU32 = this.u32("StatusBundle[" + currentIndex + "].key");
        int number = this.pos;
        double longBitsToDouble = Double.longBitsToDouble(this.raw64());
        if (!Double.isFinite(longBitsToDouble)
            || orderedLookup.putIfAbsent(
                    Integer.valueOf(localU32), Double.valueOf(longBitsToDouble))
                != null) {
          throw this.error("Invalid StatusBundle entry");
        }

        this.field("StatusBundle[" + currentIndex + "].value", "f64", number, longBitsToDouble);
      }

      return orderedLookup;
    } else {
      throw this.error("Invalid StatusBundle count");
    }
  }

  void end() {
    if (this.pos != this.body.length) {
      throw this.error("Unexpected trailing NPC bytes");
    }
  }
  List<NpcSpawnCodec.Field> fields() {
    return fields;
  }
}
