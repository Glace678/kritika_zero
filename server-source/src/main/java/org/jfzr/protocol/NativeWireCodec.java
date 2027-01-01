/* 【模块职责】提供结构化协议共享游标、标签检查及字段刻度记录。
 * 【上游入口与下游输出】NativeStructuredCodec 与 StageLifecycleNativeCodec 使用 Wire 展开对象、容器和标量。
 * 【线程模型与不变量】游标属于单个包；嵌套层共享字节进度但有独立字段作用域。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改游标或校验规则后跑 WorldBossWireRegression 和 P12DeepeningRegression。
 */

package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class NativeWireCodec {
  private NativeWireCodec() {}

  static int hash(String inputIndex) {
    long identifier = 0L;

    for (int currentIndex = 0; currentIndex < inputIndex.length(); currentIndex++) {
      identifier = ((long) (inputIndex.charAt(currentIndex) % 31) + identifier * 31L) % 64000000L;
    }

    return (int) identifier & 65535;
  }

  public static record Decoded(
      int opcode, Map<String, Object> values, List<NativeWireCodec.Field> fields) {
    public Decoded(int opcode, Map<String, Object> values, List<NativeWireCodec.Field> fields) {
      values = Collections.unmodifiableMap(new LinkedHashMap(values));
      fields = List.copyOf(fields);
      this.opcode = opcode;
      this.values = values;
      this.fields = fields;
    }
  }

  public static record Field(String name, String type, int offset, int bytes, Object value) {}

  @FunctionalInterface
  interface Structure {
    void apply(NativeWireCodec.Wire inputBody);
  }

  static final class Wire {
    static final int MAX_LIST_SIZE = 65535;
    static final int MAX_NESTING_DEPTH = 16;
    static final int MAX_TOTAL_FIELDS = 65535;
    final byte[] body;
    final ByteArrayOutputStream out;
    final boolean reading;
    final Map<String, Object> values;
    final Set<String> used = new HashSet<>();
    final List<NativeWireCodec.Field> fields;
    final String path;
    final NativeWireCodec.Wire root;
    final int depth;
    int pos;
    int index;

    static Wire reader(byte[] inputBody) {
      if (inputBody == null) {
        throw new IllegalArgumentException("Payload must not be null");
      }
      return new Wire(true, inputBody, null);
    }

    static Wire writer(Map<String, Object> lookup) {
      if (lookup == null) {
        throw new IllegalArgumentException("Lookup must not be null");
      }
      return new Wire(false, null, lookup);
    }

    Wire(byte[] inputBody, Map<String, Object> lookup) {
      this(inputBody != null, inputBody, lookup);
    }

    private Wire(boolean reading, byte[] inputBody, Map<String, Object> lookup) {
      if (reading && inputBody == null) {
        throw new IllegalArgumentException("Payload must not be null");
      }
      if (!reading && lookup == null) {
        throw new IllegalArgumentException("Lookup must not be null");
      }
      this.reading = reading;
      this.body = inputBody;
      this.out = reading ? null : new ByteArrayOutputStream();
      this.values = reading ? new LinkedHashMap<>() : lookup;
      this.fields = new ArrayList<>();
      this.path = "";
      this.root = this;
      this.depth = 0;
    }

    Wire(
        NativeWireCodec.Wire inputWire,
        String text,
        Map<String, Object> inputValues,
        int inputIndex) {
      int nextDepth = inputWire.depth + 1;
      if (nextDepth > MAX_NESTING_DEPTH) {
        throw inputWire.error("Max nesting depth exceeded");
      }
      this.reading = inputWire.reading;
      this.body = inputWire.body;
      this.out = inputWire.out;
      this.values = inputValues;
      this.fields = inputWire.fields;
      this.path = inputWire.path.isEmpty() ? text : inputWire.path + "." + text;
      this.root = inputWire.root;
      this.depth = nextDepth;
      this.index = inputIndex;
    }

    int position() {
      return this.reading ? this.root.pos : this.out.size();
    }

    IllegalArgumentException error(String errorKey) {
      return new IllegalArgumentException(
          errorKey + " at " + this.path + " byte " + this.position());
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

    void field(String fieldKey, String inputFieldKey, int fieldIndex, Object inputValue) {
      if (this.fields.size() >= MAX_TOTAL_FIELDS) {
        throw this.error("Max total fields exceeded");
      }
      this.fields.add(
          new NativeWireCodec.Field(
              this.full(fieldKey),
              inputFieldKey,
              fieldIndex,
              this.position() - fieldIndex,
              inputValue));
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
      if (currentInteger != 0L && currentInteger != 1L) {
        throw this.error("Invalid bool8 " + bool8Key);
      }
      NativeWireCodec.Field currentField = this.fields.remove(this.fields.size() - 1);
      this.fields.add(
          new NativeWireCodec.Field(
              currentField.name(),
              "bool8",
              currentField.offset(),
              currentField.bytes(),
              currentField.value()));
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

    float f32(String key) {
      return NativeWireFloats.f32(this, key);
    }

    double f64(String key) {
      return NativeWireFloats.f64(this, key);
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

        text =
            new String(this.body, this.root.pos, (currentRaw - 1) * 2, StandardCharsets.UTF_16LE);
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
      long currentRaw = this.raw(2, (long) NativeWireCodec.hash(inputHeaderKey));
      if (currentRaw != (long) NativeWireCodec.hash(inputHeaderKey)) {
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
        NativeWireCodec.Structure structure) {
      this.header(objectKey, inputObjectKey, objectIndex);
      this.node(objectKey, structure);
    }

    void node(String nodeKey, NativeWireCodec.Structure structure) {
      Object currentValue;
      if (this.reading) {
        currentValue = new LinkedHashMap();
        this.values.put(nodeKey, currentValue);
      } else {
        Object currentInput = this.input(nodeKey);
        if (!(currentInput instanceof Map)) {
          throw this.error("Expected object " + nodeKey);
        }

        currentValue = (Map) currentInput;
      }

      NativeWireCodec.Wire currentWire =
          new NativeWireCodec.Wire(this, nodeKey, (Map<String, Object>) currentValue, this.index);
      structure.apply(currentWire);
      currentWire.checkUsed();
    }

    void list(String listKey, int listIndex, NativeWireCodec.Structure structure) {
      this.list(listKey, listKey, listIndex, 1, structure);
    }

    void list(
        String listKey, int listIndex, int minElementBytes, NativeWireCodec.Structure structure) {
      this.list(listKey, listKey, listIndex, minElementBytes, structure);
    }

    void list(
        String listKey, String inputListKey, int listIndex, NativeWireCodec.Structure structure) {
      this.list(listKey, inputListKey, listIndex, 1, structure);
    }

    void list(
        String listKey,
        String inputListKey,
        int listIndex,
        int minElementBytes,
        NativeWireCodec.Structure structure) {
      if (minElementBytes <= 0) {
        throw this.error("Invalid min element bytes");
      }
      this.header(listKey, inputListKey, listIndex);
      int currentPosition = this.position();
      int currentNumber;
      List entries;
      if (this.reading) {
        long currentRaw = this.raw(4, 0L);
        long remaining = (long) (this.body.length - this.root.pos);
        if (currentRaw > MAX_LIST_SIZE || currentRaw > remaining / (long) minElementBytes) {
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
        if (currentNumber > MAX_LIST_SIZE) {
          throw this.error("Oversized list");
        }
        this.raw(4, (long) currentNumber);
      }

      this.field(listKey + ".size", "u32", currentPosition, currentNumber);

      for (int currentIndex = 0; currentIndex < currentNumber; currentIndex++) {
        Map<String, Object> currentValue = resolveListElement(listKey, entries, currentIndex);
        NativeWireCodec.Wire currentWire =
            new NativeWireCodec.Wire(
                this, listKey + "[" + currentIndex + "]", currentValue, currentIndex);
        structure.apply(currentWire);
        currentWire.checkUsed();
      }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resolveListElement(
        String listKey, List entries, int currentIndex) {
      if (this.reading) {
        Map<String, Object> element = new LinkedHashMap<>();
        entries.add(element);
        return element;
      }
      Object rawItem = entries.get(currentIndex);
      if (!(rawItem instanceof Map<?, ?>)) {
        throw this.error("Expected map element at " + listKey + "[" + currentIndex + "]");
      }
      return (Map<String, Object>) rawItem;
    }

    void strings(String stringsKey) {
      this.list(stringsKey, 14652, 4, inputWire -> inputWire.string("Value"));
    }

    void objects(String objectsKey, String inputObjectsKey, NativeWireCodec.Structure structure) {
      this.objects(objectsKey, inputObjectsKey, 4, structure);
    }

    void objects(
        String objectsKey,
        String inputObjectsKey,
        int minElementBytes,
        NativeWireCodec.Structure structure) {
      this.list(
          objectsKey,
          14652,
          minElementBytes,
          inputWire ->
              inputWire.object(
                  "Value",
                  "item_" + inputWire.index,
                  NativeWireCodec.hash(inputObjectsKey),
                  structure));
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
}
