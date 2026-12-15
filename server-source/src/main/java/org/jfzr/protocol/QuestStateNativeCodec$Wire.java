/*
 * 【模块职责】维护旧任务包编解码游标与字段记录。
 * 【上游入口与下游输出】受旧 $Structure 回调驱动并记入 $Field，现 QuestStateNativeCodec 使用 NativeWireCodec。
 * 【线程模型与不变量】实例属于单包，嵌套对象共享偏移但保持局部字段上下文。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改边界前复查实际用途，以 javac 和 QuestGuideWire 验证现有任务路径。
 */
package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

final class QuestStateNativeCodec$Wire {
  final byte[] body;
  final ByteArrayOutputStream out;
  final boolean reading;
  final Map<String, Object> values;
  final Set<String> used = new HashSet<>();
  final List<QuestStateNativeCodec$Field> fields;
  final String path;
  final QuestStateNativeCodec$Wire root;
  int pos;
  int index;

  QuestStateNativeCodec$Wire(byte[] inputBody, Map<String, Object> lookup) {
    this.reading = inputBody != null;
    this.body = inputBody;
    this.out = this.reading ? null : new ByteArrayOutputStream();
    this.values =
        (Map<String, Object>)
            (this.reading ? new LinkedHashMap<>() : Objects.requireNonNull(lookup));
    this.fields = new ArrayList<>();
    this.path = "";
    this.root = this;
  }

  QuestStateNativeCodec$Wire(
      QuestStateNativeCodec$Wire questStateNativeCodecWire,
      String text,
      Map<String, Object> inputValues,
      int inputIndex) {
    this.reading = questStateNativeCodecWire.reading;
    this.body = questStateNativeCodecWire.body;
    this.out = questStateNativeCodecWire.out;
    this.values = inputValues;
    this.fields = questStateNativeCodecWire.fields;
    this.path =
        questStateNativeCodecWire.path.isEmpty()
            ? text
            : questStateNativeCodecWire.path + "." + text;
    this.root = questStateNativeCodecWire.root;
    this.index = inputIndex;
  }

  int position() {
    return this.reading ? this.root.pos : this.out.size();
  }

  IllegalArgumentException error(String errorKey) {
    return new IllegalArgumentException(errorKey + " at " + this.path + " byte " + this.position());
  }

  void need(int needIndex) {
    if (needIndex < 0 || needIndex > this.body.length - this.root.pos) {
      throw this.error("Truncated quest packet");
    }
  }

  long raw(int rawIndex, long rawId) {
    if (this.reading) {
      this.need(rawIndex);
      rawId = 0L;

      for (int currentIndex = 0; currentIndex < rawIndex; currentIndex++) {
        rawId |= (long) (this.body[this.root.pos++] & 255) << 8 * currentIndex;
      }
    } else {
      for (int localIndex = 0; localIndex < rawIndex; localIndex++) {
        this.out.write((int) (rawId >>> 8 * localIndex));
      }
    }

    return rawId;
  }

  String full(String fullKey) {
    return this.path.isEmpty() ? fullKey : this.path + "." + fullKey;
  }

  void field(String fieldKey, String inputFieldKey, int fieldIndex, Object value) {
    this.fields.add(
        new QuestStateNativeCodec$Field(
            this.full(fieldKey), inputFieldKey, fieldIndex, this.position() - fieldIndex, value));
  }

  Object input(String inputKey) {
    this.used.add(inputKey);
    if (!this.values.containsKey(inputKey)) {
      throw this.error("Missing field " + inputKey);
    } else {
      return this.values.get(inputKey);
    }
  }

  long integer(String integerKey, int integerIndex, boolean enabled) {
    int currentPosition = this.position();
    long identifier = 0L;
    if (!this.reading) {
      Object currentInput = this.input(integerKey);
      if (!(currentInput instanceof Byte)
          && !(currentInput instanceof Short)
          && !(currentInput instanceof Integer)
          && !(currentInput instanceof Long)) {
        throw this.error("Expected integral number " + integerKey);
      }

      Number currentNumber = (Number) currentInput;
      identifier = currentNumber.longValue();
      if (integerIndex < 8) {
        long currentIdentifier = enabled ? -(1L << integerIndex * 8 - 1) : 0L;
        long localIdentifier =
            enabled ? (1L << integerIndex * 8 - 1) - 1L : (1L << integerIndex * 8) - 1L;
        if (identifier < currentIdentifier || identifier > localIdentifier) {
          throw this.error("Out of range " + integerKey);
        }
      }
    }

    identifier = this.raw(integerIndex, identifier);
    if (enabled && integerIndex < 8) {
      identifier = identifier << 64 - integerIndex * 8 >> 64 - integerIndex * 8;
    }

    if (this.reading) {
      this.values.put(integerKey, identifier);
    }

    this.field(
        integerKey,
        (enabled ? "i" : "u") + integerIndex * 8,
        currentPosition,
        integerIndex == 8 && !enabled ? Long.toUnsignedString(identifier) : identifier);
    return identifier;
  }

  long u32(String u32Key) {
    return this.integer(u32Key, 4, false);
  }

  long i32(String i32Key) {
    return this.integer(i32Key, 4, true);
  }

  long u16(String u16Key) {
    return this.integer(u16Key, 2, false);
  }

  long i16(String i16Key) {
    return this.integer(i16Key, 2, true);
  }

  long u64(String u64Key) {
    return this.integer(u64Key, 8, false);
  }

  long i64(String i64Key) {
    return this.integer(i64Key, 8, true);
  }

  long bool8(String bool8Key) {
    long currentInteger = this.integer(bool8Key, 1, false);
    QuestStateNativeCodec$Field questStateNativeCodecField =
        this.fields.remove(this.fields.size() - 1);
    this.fields.add(
        new QuestStateNativeCodec$Field(
            questStateNativeCodecField.name(),
            "bool8",
            questStateNativeCodecField.offset(),
            questStateNativeCodecField.bytes(),
            questStateNativeCodecField.value()));
    return currentInteger;
  }

  void constant(String constantKey, int constantIndex, long constantId) {
    int currentPosition = this.position();
    long currentRaw = this.raw(constantIndex, constantId);
    if (currentRaw != constantId) {
      throw this.error("Unexpected constant " + constantKey);
    } else {
      this.field(constantKey, "u" + constantIndex * 8, currentPosition, currentRaw);
    }
  }

  float f32(String f32Key) {
    int currentPosition = this.position();
    float amount;
    if (this.reading) {
      amount = Float.intBitsToFloat((int) this.raw(4, 0L));
    } else {
      Object currentInput = this.input(f32Key);
      if (!(currentInput instanceof Number)) {
        throw this.error("Expected float " + f32Key);
      }

      amount = ((Number) currentInput).floatValue();
      this.raw(4, (long) Float.floatToRawIntBits(amount));
    }

    if (!Float.isFinite(amount)) {
      throw this.error("Nonfinite float");
    } else {
      if (this.reading) {
        this.values.put(f32Key, amount);
      }

      this.field(f32Key, "f32", currentPosition, amount);
      return amount;
    }
  }

  double f64(String f64Key) {
    int currentPosition = this.position();
    double amount;
    if (this.reading) {
      amount = Double.longBitsToDouble(this.raw(8, 0L));
    } else {
      Object currentInput = this.input(f64Key);
      if (!(currentInput instanceof Number)) {
        throw this.error("Expected double " + f64Key);
      }

      amount = ((Number) currentInput).doubleValue();
      this.raw(8, Double.doubleToRawLongBits(amount));
    }

    if (!Double.isFinite(amount)) {
      throw this.error("Nonfinite double");
    } else {
      if (this.reading) {
        this.values.put(f64Key, amount);
      }

      this.field(f64Key, "f64", currentPosition, amount);
      return amount;
    }
  }

  void string(String stringKey) {
    String text;
    int currentPosition = this.position();
    if (this.reading) {
      int currentRaw = (int) this.raw(2, 0L);
      if (currentRaw == 0) {
        throw this.error("Missing wire string NUL");
      }

      this.need(currentRaw * 2);
      int currentPos = this.root.pos + currentRaw * 2;
      if (this.body[currentPos - 2] != 0 || this.body[currentPos - 1] != 0) {
        throw this.error("Unterminated wire string");
      }

      text = new String(this.body, this.root.pos, (currentRaw - 1) * 2, StandardCharsets.UTF_16LE);
      this.root.pos = currentPos;
      if (text.indexOf(0) >= 0) {
        throw this.error("Embedded string NUL");
      }

      this.values.put(stringKey, text);
    } else {
      if (!(this.input(stringKey) instanceof String)) {
        throw this.error("Expected wire string " + stringKey);
      }
      text = (String) this.input(stringKey);

      if (text.length() > 65534 || text.indexOf(0) >= 0) {
        throw this.error("Invalid wire string");
      }

      this.raw(2, (long) (text.length() + 1));
      this.out.writeBytes(text.getBytes(StandardCharsets.UTF_16LE));
      this.raw(2, 0L);
    }

    this.field(stringKey, "wstring", currentPosition, text);
  }

  void header(String headerKey, String inputHeaderKey, int headerIndex) {
    int currentPosition = this.position();
    long currentRaw = this.raw(2, (long) QuestStateNativeCodec.hash(inputHeaderKey));
    if (currentRaw != (long) QuestStateNativeCodec.hash(inputHeaderKey)) {
      throw this.error("Wrong field tag " + inputHeaderKey);
    } else {
      this.field(headerKey + ".$fieldTag", "u16", currentPosition, currentRaw);
      currentPosition = this.position();
      long localRaw = this.raw(2, (long) headerIndex);
      if (localRaw != (long) headerIndex) {
        throw this.error("Wrong type tag " + inputHeaderKey);
      } else {
        this.field(headerKey + ".$typeTag", "u16", currentPosition, localRaw);
      }
    }
  }

  void date(String dateKey) {
    this.header(dateKey, dateKey, 30425);
    this.i64(dateKey);
  }

  void object(
      String objectKey,
      String inputObjectKey,
      int objectIndex,
      QuestStateNativeCodec$Structure questStateNativeCodecStructure) {
    this.header(objectKey, inputObjectKey, objectIndex);
    this.node(objectKey, questStateNativeCodecStructure);
  }

  void node(String nodeKey, QuestStateNativeCodec$Structure questStateNativeCodecStructure) {
    Object value;
    if (this.reading) {
      value = new LinkedHashMap();
      this.values.put(nodeKey, value);
    } else {
      Object currentInput = this.input(nodeKey);
      if (!(currentInput instanceof Map)) {
        throw this.error("Expected object " + nodeKey);
      }

      value = (Map) currentInput;
    }

    QuestStateNativeCodec$Wire questStateNativeCodecWire =
        new QuestStateNativeCodec$Wire(this, nodeKey, (Map<String, Object>) value, this.index);
    questStateNativeCodecStructure.apply(questStateNativeCodecWire);
    questStateNativeCodecWire.checkUsed();
  }

  void list(
      String listKey,
      int listIndex,
      QuestStateNativeCodec$Structure questStateNativeCodecStructure) {
    this.list(listKey, listKey, listIndex, questStateNativeCodecStructure);
  }

  void list(
      String listKey,
      String inputListKey,
      int listIndex,
      QuestStateNativeCodec$Structure questStateNativeCodecStructure) {
    this.header(listKey, inputListKey, listIndex);
    int currentPosition = this.position();
    int currentNumber;
    List entries;
    if (this.reading) {
      long currentRaw = this.raw(4, 0L);
      if (currentRaw > 65535L || currentRaw > (long) (this.body.length - this.root.pos)) {
        throw this.error("Invalid container size");
      }

      currentNumber = (int) currentRaw;
      entries = new ArrayList();
      this.values.put(listKey, entries);
    } else {
      Object currentInput = this.input(listKey);
      if (!(currentInput instanceof List)) {
        throw this.error("Expected list " + listKey);
      }

      entries = (List) currentInput;
      currentNumber = entries.size();
      if (currentNumber > 65535) {
        throw this.error("Oversized list");
      }

      this.raw(4, (long) currentNumber);
    }

    this.field(listKey + ".size", "u32", currentPosition, currentNumber);

    for (int currentIndex = 0; currentIndex < currentNumber; currentIndex++) {
      Object value;
      if (this.reading) {
        value = new LinkedHashMap();
        entries.add(value);
      } else {
        value = (Map) entries.get(currentIndex);
      }

      QuestStateNativeCodec$Wire questStateNativeCodecWire =
          new QuestStateNativeCodec$Wire(
              this, listKey + "[" + currentIndex + "]", (Map<String, Object>) value, currentIndex);
      questStateNativeCodecStructure.apply(questStateNativeCodecWire);
      questStateNativeCodecWire.checkUsed();
    }
  }

  void strings(String stringsKey) {
    this.list(
        stringsKey, 14652, questStateNativeCodecWire -> questStateNativeCodecWire.string("Value"));
  }

  void objects(
      String objectsKey,
      String inputObjectsKey,
      QuestStateNativeCodec$Structure questStateNativeCodecStructure) {
    this.list(
        objectsKey,
        14652,
        questStateNativeCodecWire ->
            questStateNativeCodecWire.object(
                "Value",
                "item_" + questStateNativeCodecWire.index,
                QuestStateNativeCodec.hash(inputObjectsKey),
                questStateNativeCodecStructure));
  }

  void checkUsed() {
    if (!this.reading && !this.used.equals(this.values.keySet())) {
      throw this.error("Unexpected fields " + this.values.keySet());
    }
  }

  void finish() {
    this.checkUsed();
    if (this.reading && this.root.pos != this.body.length) {
      throw this.error("Unread quest bytes");
    }
  }
}
