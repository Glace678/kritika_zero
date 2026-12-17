/*
 * 【模块职责】用生产动态帧编解码器交叉检查任务解锁表；不使用玩家存档。
 * 【上游入口与下游输出】以 RoleProtocolDefaults 建人物动态帧，重写后用独立的角色模式解码。
 * 【线程模型与不变量】单线程；旧字节不变、缺失与歧义保守拒绝、不会写出下次无法读取的列表。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持真实字段名及原有拼写。旧实现对照仅量化边界差异。
 */
package org.jfzr.protocol;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

public final class ZenithUnlockSnapshotProof {
  private static final int LIMIT = 4096;

  private ZenithUnlockSnapshotProof() {}

  public static void main(String[] args) {
    boolean old = args.length == 1 && args[0].equals("baseline");
    if (!old && args.length != 0) {
      throw new IllegalArgumentException("Use no arguments or baseline");
    }
    byte[] base = frame();
    check(QuestEquipUnlockSnapshot.read(base).isEmpty());
    verifyNative(base);
    verifySpan(base);
    verifyCapacity(base, old);
    System.out.println("NATIVE_UNLOCK typed span, adjacency, ambiguity, capacity; old=" + old);
  }

  private static byte[] frame() {
    Map<String, Object> source = RoleProtocolDefaults.map(
        "AccountId", "isolated", "PlayerId", "旅人", "DynamicInfo", RoleProtocolDefaults.dynamic());
    return RoleDynamicNativeCodec.encode(source);
  }

  private static void verifyNative(byte[] base) {
    List<Integer> slots = List.of(0, 1, 65535, 12);
    byte[] rewritten = QuestEquipUnlockSnapshot.merge(base, List.of(0, 1, 65535, 1, 12, 0));
    check(QuestEquipUnlockSnapshot.read(rewritten).equals(Map.of(0, slots)));
    check(QuestEquipUnlockSnapshot.merge(rewritten, slots) == rewritten);
    check(QuestEquipUnlockSnapshot.merge(base, List.of()) == base);
    int start = QuestEquipUnlockSnapshot.fieldOffset(base);
    int next = QuestEquipUnlockSnapshot.fieldEnd(base);
    int after = QuestEquipUnlockSnapshot.fieldEnd(rewritten);
    check(after - next == 12 + 4 * slots.size());
    check(start == QuestEquipUnlockSnapshot.fieldOffset(rewritten));
    check(Arrays.equals(base, 0, start, rewritten, 0, start));
    check(Arrays.equals(base, next, base.length, rewritten, after, rewritten.length));
    var typed = RoleDynamicNativeCodec.decode(rewritten);
    check(typed.opcode() == 15724);
    check(Arrays.equals(rewritten, RoleDynamicNativeCodec.encode(typed.values())));
    check(QuestEquipUnlockSnapshot.read(base).isEmpty());
    reject(() -> QuestEquipUnlockSnapshot.merge(base, List.of(-1)), false);
    reject(() -> QuestEquipUnlockSnapshot.merge(base, List.of(65536)), false);
  }

  private static byte[] replace(byte[] base, byte[] part) {
    int first = QuestEquipUnlockSnapshot.fieldOffset(base);
    int next = QuestEquipUnlockSnapshot.fieldEnd(base);
    return new PacketWriter().bytes(Arrays.copyOf(base, first)).bytes(part)
        .bytes(Arrays.copyOfRange(base, next, base.length)).toByteArray();
  }

  private static void verifySpan(byte[] base) {
    Map<Integer, List<Integer>> tabs = new LinkedHashMap<>();
    tabs.put(3, List.of(11, 13));
    tabs.put(0, List.of(21));
    byte[] encoded = QuestEquipUnlockSnapshot.encode(tabs);
    byte[] supplied = replace(base, encoded);
    check(QuestEquipUnlockSnapshot.read(supplied).equals(tabs));
    byte[] merged = QuestEquipUnlockSnapshot.merge(supplied, List.of(21, 2));
    check(QuestEquipUnlockSnapshot.read(merged).equals(Map.of(3, tabs.get(3), 0, List.of(21, 2))));
    byte[] dual = new PacketWriter().bytes(encoded)
        .fieldTag("PartyIntrusionProbabilites").fieldTag("associative_array").u32(0)
        .bytes(encoded).toByteArray();
    reject(() -> QuestEquipUnlockSnapshot.read(replace(base, dual)), true);
    byte[] clipped = Arrays.copyOf(supplied, QuestEquipUnlockSnapshot.fieldEnd(supplied) + 3);
    reject(() -> QuestEquipUnlockSnapshot.read(clipped), false);
    byte[] firstWrong = encoded.clone();
    firstWrong[12] ^= 1;
    reject(() -> QuestEquipUnlockSnapshot.read(replace(base, firstWrong)), false);
    byte[] prefix = new PacketWriter().bytes(firstWrong).bytes(encoded).toByteArray();
    check(QuestEquipUnlockSnapshot.read(replace(base, prefix)).equals(tabs));
  }

  private static void verifyCapacity(byte[] base, boolean old) {
    List<Integer> full = IntStream.range(0, LIMIT).boxed().toList();
    byte[] last = QuestEquipUnlockSnapshot.merge(base, full);
    check(QuestEquipUnlockSnapshot.read(last).equals(Map.of(0, full)));
    check(QuestEquipUnlockSnapshot.merge(last, List.of(0, 4095)) == last);
    checkOverflow(last, LIMIT, old);
    Map<Integer, List<Integer>> other = new LinkedHashMap<>();
    for (int tab = 1; tab <= LIMIT; tab++) {
      other.put(tab, List.of());
    }
    byte[] tabs = replace(base, QuestEquipUnlockSnapshot.encode(other));
    check(QuestEquipUnlockSnapshot.read(tabs).size() == LIMIT);
    checkOverflow(tabs, 7, old);
  }

  private static void checkOverflow(byte[] input, int extra, boolean old) {
    var saved = input.clone();
    if (old) {
      byte[] output = QuestEquipUnlockSnapshot.merge(input, List.of(extra));
      reject(() -> QuestEquipUnlockSnapshot.read(output), false);
    } else {
      reject(() -> QuestEquipUnlockSnapshot.merge(input, List.of(extra)), false);
    }
    check(Arrays.equals(saved, input));
  }

  private static void reject(Runnable action, boolean ambiguous) {
    try {
      action.run();
    } catch (IllegalArgumentException missingOrInvalid) {
      check(!ambiguous);
      return;
    } catch (IllegalStateException duplicate) {
      check(ambiguous);
      return;
    }
    throw new AssertionError("Unexpected success");
  }

  private static void check(boolean valid) {
    if (!valid) {
      throw new AssertionError("Unexpected dynamic equipment snapshot");
    }
  }
}
