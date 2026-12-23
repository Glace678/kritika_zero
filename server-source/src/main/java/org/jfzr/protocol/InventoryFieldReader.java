// 【模块职责】独立读取已编码装备的字段、计数和文本，保留原边界与错误位置。
// 【上游入口与下游输出】自有装备数据与装备栏读取器传入原缓冲；仅从已读记录恢复偏移，缓冲不对外暴露。
// 【线程模型与不变量】每次调用独占游标，既不修改源数据，也不连接数据库。
// 【安全修改指南（供人类与轻量 AI 阅读）】用合法空物品、多项数值、Unicode 装备和状态快照比对。

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

final class InventoryFieldReader {
  private final byte[] body;
  private int position;

  InventoryFieldReader(byte[] inputBody, int inputPosition) {
    if (inputBody == null) {
      throw new IllegalArgumentException("Missing equipment body");
    } else {
      this.body = inputBody;
      this.position = inputPosition;
    }
  }

  int offset() {
    return position;
  }

  void resumeAt(int checkedOffset) {
    position = checkedOffset;
  }

  IllegalArgumentException error(String errorKey) {
    return new IllegalArgumentException(errorKey + " at byte " + this.position);
  }

  void skip(int skipIndex) {
    if (skipIndex >= 0 && this.position >= 0 && skipIndex <= this.body.length - this.position) {
      this.position += skipIndex;
    } else {
      throw this.error("Truncated equipment body");
    }
  }

  int u16() {
    int number = this.position;
    this.skip(2);
    return this.body[number] & 0xFF | (this.body[number + 1] & 0xFF) << 8;
  }

  int u32() {
    return this.u16() | this.u16() << 16;
  }

  long u64() {
    return Integer.toUnsignedLong(this.u32()) | Integer.toUnsignedLong(this.u32()) << 32;
  }

  float f32() {
    return Float.intBitsToFloat(this.u32());
  }

  int count() {
    int currentU32 = this.u32();
    if (currentU32 >= 0 && currentU32 <= 4096) {
      return currentU32;
    } else {
      throw this.error("Invalid container count");
    }
  }

  void expectU16(int expectU16Index) {
    if (this.u16() != expectU16Index) {
      throw this.error("Unexpected equipment tag " + Integer.toHexString(expectU16Index));
    }
  }

  void tag(int tagIndex, int inputTagIndex) {
    this.expectU16(tagIndex);
    this.expectU16(inputTagIndex);
  }

  String string() {
    int currentU16 = this.u16();
    if (currentU16 >= 1 && currentU16 <= 1024) {
      int number = this.position;
      this.skip(currentU16 * 2);
      if (this.body[this.position - 2] == 0 && this.body[this.position - 1] == 0) {
        return new String(this.body, number, (currentU16 - 1) * 2, StandardCharsets.UTF_16LE);
      } else {
        throw this.error("Unterminated equipment string");
      }
    } else {
      throw this.error("Invalid equipment string length");
    }
  }

  Map<String, Float> floatMap(int floatMapIndex) {
    this.tag(floatMapIndex, 52878);
    int currentCount = this.count();
    LinkedHashMap orderedLookup = new LinkedHashMap();

    for (int index = 0; index < currentCount; index++) {
      String currentString = this.string();
      float currentF32 = this.f32();
      if (!Float.isFinite(currentF32) || orderedLookup.put(currentString, currentF32) != null) {
        throw this.error("Invalid status entry");
      }
    }

    return Collections.unmodifiableMap(orderedLookup);
  }

  void emptyContainer(int emptyContainerIndex, int inputEmptyContainerIndex) {
    this.tag(emptyContainerIndex, inputEmptyContainerIndex);
    if (this.count() != 0) {
      throw this.error("Unsupported nonempty optional Item field");
    }
  }
}
