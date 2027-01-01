/* 【模块职责】验证 NativeWireCodec.Wire 的列表最小字节下限、嵌套深度上限、总字段预算与写路径元素类型校验。
 * 【上游入口与下游输出】独立运行无资产回归测试，不依赖数据库或网络；所有断言失败均抛出 AssertionError。
 * 【线程模型与不变量】纯内存单线程测试；非法入参与越界载荷一律抛出 IllegalArgumentException，合法结构化往返不变。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改动 NativeWireCodec.Wire 校验规则后同步运行本测试与 WorldBossWireRegression。
 */

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class NativeWireCodecBoundsAndDepthRegression {
  private static final int LIST_TYPE_TAG = 14652;
  private static final int NODE_TYPE_TAG = 0x1234;

  private NativeWireCodecBoundsAndDepthRegression() {}

  public static void main(String[] args) {
    verifyMinElementBytesRejected();
    verifyOverflowFreeListBoundAndEmptyList();
    verifyNestingDepthLimit();
    verifyTotalFieldsLimit();
    verifyWritePathInvalidListElementRejected();
    verifyNativeStructuredCodecRoundtrip();
    System.out.println("native_wire_codec_bounds_and_depth: all checks passed");
  }

  private static void verifyMinElementBytesRejected() {
    byte[] payload8 = buildListPayload("Items", LIST_TYPE_TAG, 1000);
    assertEquals(8, payload8.length, "8 字节放大载荷长度应为 8");

    expectIllegalArg(
        "read list minElementBytes=0",
        "Invalid min element bytes",
        () -> {
          NativeWireCodec.Wire wire = NativeWireCodec.Wire.reader(payload8);
          wire.list("Items", LIST_TYPE_TAG, 0, item -> {});
        });

    expectIllegalArg(
        "read list minElementBytes=-1",
        "Invalid min element bytes",
        () -> {
          NativeWireCodec.Wire wire = NativeWireCodec.Wire.reader(payload8);
          wire.list("Items", LIST_TYPE_TAG, -1, item -> {});
        });

    expectIllegalArg(
        "write list minElementBytes=0",
        "Invalid min element bytes",
        () -> {
          Map<String, Object> lookup = Map.of("Items", List.of());
          NativeWireCodec.Wire wire = NativeWireCodec.Wire.writer(lookup);
          wire.list("Items", LIST_TYPE_TAG, 0, item -> {});
        });

    expectIllegalArg(
        "read list count=1000 remaining=0 minElementBytes=1",
        "Invalid container size",
        () -> {
          NativeWireCodec.Wire wire = NativeWireCodec.Wire.reader(payload8);
          wire.list("Items", LIST_TYPE_TAG, 1, item -> item.u32("Value"));
        });
  }

  private static void verifyOverflowFreeListBoundAndEmptyList() {
    byte[] emptyListPayload = buildListPayload("Items", LIST_TYPE_TAG, 0);
    NativeWireCodec.Wire emptyReader = NativeWireCodec.Wire.reader(emptyListPayload);
    emptyReader.list("Items", LIST_TYPE_TAG, 4, item -> item.u32("Value"));
    emptyReader.finish();
    Object decoded = emptyReader.values.get("Items");
    require(decoded instanceof List<?> list && list.isEmpty(), "空列表在 minElementBytes>=1 时应解码为空 List");

    byte[] oneItemNoBytes = buildListPayload("Items", LIST_TYPE_TAG, 1);
    expectIllegalArg(
        "read list minElementBytes=Integer.MAX_VALUE remaining=0",
        "Invalid container size",
        () -> {
          NativeWireCodec.Wire wire = NativeWireCodec.Wire.reader(oneItemNoBytes);
          wire.list("Items", LIST_TYPE_TAG, Integer.MAX_VALUE, item -> {});
        });

    byte[] twoItemsShort = Arrays.copyOf(buildListPayload("Items", LIST_TYPE_TAG, 2), 15);
    expectIllegalArg(
        "read list count=2 remaining=7 minElementBytes=4",
        "Invalid container size",
        () -> {
          NativeWireCodec.Wire wire = NativeWireCodec.Wire.reader(twoItemsShort);
          wire.list("Items", LIST_TYPE_TAG, 4, item -> item.u32("Value"));
        });
  }

  private static void verifyNestingDepthLimit() {
    int maxDepth = NativeWireCodec.Wire.MAX_NESTING_DEPTH;
    Map<String, Object> validNested = buildNestedMap(maxDepth);
    NativeWireCodec.Wire writer = NativeWireCodec.Wire.writer(validNested);
    applyNested(writer, maxDepth);
    writer.finish();
    byte[] encoded = writer.out.toByteArray();

    NativeWireCodec.Wire reader = NativeWireCodec.Wire.reader(encoded);
    applyNested(reader, maxDepth);
    reader.finish();
    require(reader.values.containsKey("L" + maxDepth), "恰好达到 MAX_NESTING_DEPTH 的嵌套应成功解码");

    Map<String, Object> tooDeep = buildNestedMap(maxDepth + 1);
    expectIllegalArg(
        "write nesting depth MAX_NESTING_DEPTH + 1",
        "Max nesting depth exceeded",
        () -> {
          NativeWireCodec.Wire deepWriter = NativeWireCodec.Wire.writer(tooDeep);
          applyNested(deepWriter, maxDepth + 1);
        });

    byte[] deepPayload = buildNestedReadPayload(maxDepth + 1);
    expectIllegalArg(
        "read nesting depth MAX_NESTING_DEPTH + 1",
        "Max nesting depth exceeded",
        () -> {
          NativeWireCodec.Wire deepReader = NativeWireCodec.Wire.reader(deepPayload);
          applyNested(deepReader, maxDepth + 1);
        });
  }

  private static void verifyTotalFieldsLimit() {
    int maxFields = NativeWireCodec.Wire.MAX_TOTAL_FIELDS;
    byte[] exactPayload = new byte[maxFields];
    NativeWireCodec.Wire exactReader = NativeWireCodec.Wire.reader(exactPayload);
    for (int i = 0; i < maxFields; i++) {
      exactReader.integer("f" + i, 1, false);
    }
    exactReader.finish();
    assertEquals(maxFields, exactReader.fields.size(), "恰好达到 MAX_TOTAL_FIELDS 时字段数应等于上限");

    byte[] overflowPayload = new byte[maxFields + 1];
    expectIllegalArg(
        "read fields exceeding MAX_TOTAL_FIELDS",
        "Max total fields exceeded",
        () -> {
          NativeWireCodec.Wire overflowReader = NativeWireCodec.Wire.reader(overflowPayload);
          for (int i = 0; i <= maxFields; i++) {
            overflowReader.integer("f" + i, 1, false);
          }
        });
  }

  private static void verifyWritePathInvalidListElementRejected() {
    List<Object> listWithNull = new ArrayList<>();
    listWithNull.add(null);
    Map<String, Object> nullLookup = new LinkedHashMap<>();
    nullLookup.put("Items", listWithNull);
    expectIllegalArg(
        "write list with null element",
        "Expected map element at Items[0]",
        () -> {
          NativeWireCodec.Wire wire = NativeWireCodec.Wire.writer(nullLookup);
          wire.list("Items", LIST_TYPE_TAG, 4, item -> item.u32("Value"));
        });

    List<Object> listWithString = new ArrayList<>();
    listWithString.add(Map.of("Value", 1L));
    listWithString.add("not-a-map");
    Map<String, Object> nonMapLookup = new LinkedHashMap<>();
    nonMapLookup.put("Items", listWithString);
    expectIllegalArg(
        "write list with non-Map element at index 1",
        "Expected map element at Items[1]",
        () -> {
          NativeWireCodec.Wire wire = NativeWireCodec.Wire.writer(nonMapLookup);
          wire.list("Items", LIST_TYPE_TAG, 4, item -> item.u32("Value"));
        });
  }

  private static void verifyNativeStructuredCodecRoundtrip() {
    int verified = 0;
    for (int opcode : NativeStructuredCodec.opcodes()) {
      Map<String, Object> state;
      try {
        state = NativeStructuredCodec.absentState(opcode);
      } catch (IllegalArgumentException unproven) {
        if (unproven.getMessage() != null
            && unproven.getMessage().contains("An unproven entry")) {
          continue;
        }
        throw unproven;
      }
      byte[] encoded = NativeStructuredCodec.encode(opcode, state);
      NativeWireCodec.Decoded decoded = NativeStructuredCodec.decode(opcode, encoded);
      assertEquals(opcode, decoded.opcode(), "NativeStructuredCodec 往返 opcode 不一致");
      byte[] reEncoded = NativeStructuredCodec.encode(opcode, decoded.values());
      require(
          Arrays.equals(encoded, reEncoded),
          "NativeStructuredCodec 往返字节不一致: opcode=0x" + Integer.toHexString(opcode));
      verified++;
    }
    require(verified > 0, "应至少验证 1 个 NativeStructuredCodec schema 往返");
  }

  private static Map<String, Object> buildNestedMap(int depth) {
    Map<String, Object> current = new LinkedHashMap<>();
    current.put("Leaf", 42L);
    for (int level = 1; level <= depth; level++) {
      Map<String, Object> parent = new LinkedHashMap<>();
      parent.put("L" + level, current);
      current = parent;
    }
    return current;
  }

  private static void applyNested(NativeWireCodec.Wire wire, int depth) {
    if (depth == 0) {
      wire.u32("Leaf");
      return;
    }
    String key = "L" + depth;
    wire.object(key, key, NODE_TYPE_TAG, child -> applyNested(child, depth - 1));
  }

  private static byte[] buildNestedReadPayload(int depth) {
    byte[] payload = new byte[depth * 4 + 4];
    int offset = 0;
    for (int level = depth; level >= 1; level--) {
      int fieldTag = NativeWireCodec.hash("L" + level);
      writeLe16(payload, offset, fieldTag);
      writeLe16(payload, offset + 2, NODE_TYPE_TAG);
      offset += 4;
    }
    writeLe32(payload, offset, 42);
    return payload;
  }

  private static byte[] buildListPayload(String fieldName, int typeTag, int count) {
    byte[] payload = new byte[8];
    writeLe16(payload, 0, NativeWireCodec.hash(fieldName));
    writeLe16(payload, 2, typeTag);
    writeLe32(payload, 4, count);
    return payload;
  }

  private static void writeLe16(byte[] buf, int offset, int value) {
    buf[offset] = (byte) (value & 0xFF);
    buf[offset + 1] = (byte) ((value >>> 8) & 0xFF);
  }

  private static void writeLe32(byte[] buf, int offset, int value) {
    buf[offset] = (byte) (value & 0xFF);
    buf[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    buf[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    buf[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }

  private static void expectIllegalArg(String label, String expectedFragment, Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      if (expectedFragment != null
          && (expected.getMessage() == null || !expected.getMessage().contains(expectedFragment))) {
        throw new AssertionError(
            label
                + " threw IllegalArgumentException with unexpected message: "
                + expected.getMessage());
      }
      return;
    } catch (Throwable other) {
      throw new AssertionError(
          label + " threw " + other.getClass().getName() + " instead of IllegalArgumentException",
          other);
    }
    throw new AssertionError(label + " did not throw IllegalArgumentException");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(int expected, int actual, String label) {
    if (expected != actual) {
      throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
  }
}
