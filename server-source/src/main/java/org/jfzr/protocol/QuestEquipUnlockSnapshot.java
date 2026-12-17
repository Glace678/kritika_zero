/*
 * 【模块职责】把任务已解锁装备槽合入角色动态快照。
 * 【上游入口与下游输出】GameContext 出站处理 0x3D6C，取 DAO 已保存的槽位后替换对应区段。
 * 【线程模型与不变量】只更新当前包体，不授予解锁；原容器之外字段须原样保留。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改容器时跑 QuestEmptyRewardRegression 与重登角色快照检查。
 */
package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class QuestEquipUnlockSnapshot {
  private static final int MAX_LIST_ITEMS = 4096;

  private QuestEquipUnlockSnapshot() {}

  public static Packet rewrite(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() != 15724) {
      return packet;
    } else {
      PacketReader packetReader = new PacketReader(packet.body());
      String string = QuestCodec.readString(packetReader);
      String currentString = QuestCodec.readString(packetReader);
      CharacterDao.Character character =
          gameContext.characters().findByLoginAndName(string, currentString);
      if (character == null) {
        return packet;
      } else {
        Map<String, Integer> lookup = new QuestAuxiliaryDao(gameContext.database()).unlocked(character.id());
        byte[] currentMerge = merge(packet.body(), lookup.values());
        QuestAuxiliarySync.restoredUnlocks(clientSession, character.id(), lookup.keySet());
        return new Packet(packet.opcode(), currentMerge);
      }
    }
  }

  public static byte[] merge(byte[] payload, Collection<Integer> inputValues) {
    QuestEquipUnlockSnapshot.Span currentSpan = span(payload);
    LinkedHashMap<Integer, List<Integer>> orderedLookup = new LinkedHashMap<>();
    currentSpan
        .values()
        .forEach((number, entries) -> orderedLookup.put(number, new ArrayList<>(entries)));
    if (!inputValues.isEmpty()) {
      List<Integer> currentEntries =
          orderedLookup.computeIfAbsent(0, unused -> new ArrayList<>());
      requireCapacity(orderedLookup.size());

      for (int currentNumber : inputValues) {
        if (currentNumber < 0 || currentNumber > 65535) {
          throw new IllegalArgumentException("Invalid unlocked equipment slot");
        }

        if (!currentEntries.contains(currentNumber)) {
          requireCapacity(currentEntries.size() + 1);
          currentEntries.add(currentNumber);
        }
      }
    }

    return orderedLookup.equals(currentSpan.values())
        ? payload
        : new PacketWriter()
            .bytes(Arrays.copyOfRange(payload, 0, currentSpan.start()))
            .bytes(encode(orderedLookup))
            .bytes(Arrays.copyOfRange(payload, currentSpan.end(), payload.length))
            .toByteArray();
  }

  private static void requireCapacity(int size) {
    if (size > MAX_LIST_ITEMS) {
      throw new IllegalArgumentException("Unlock snapshot list exceeds reader capacity");
    }
  }

  public static Map<Integer, List<Integer>> read(byte[] payload) {
    return span(payload).values();
  }

  public static int fieldOffset(byte[] payload) {
    return span(payload).start();
  }

  public static int fieldEnd(byte[] payload) {
    return span(payload).end();
  }

  public static byte[] encode(Map<Integer, ? extends List<Integer>> lookup) {
    PacketWriter packetWriter =
        new PacketWriter()
            .fieldTag("UnlockedEquipSlotList")
            .fieldTag("associative_array")
            .u32((long) lookup.size());
    int number = 0;

    for (var entry : lookup.entrySet()) {
      packetWriter
          .u32(entry.getKey())
          .fieldTag("item_second_" + number++)
          .fieldTag("array")
          .u32(entry.getValue().size());
      for (int slot : entry.getValue()) {
        packetWriter.u32(slot);
      }
    }
    return packetWriter.toByteArray();
  }

  private static QuestEquipUnlockSnapshot.Span span(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    QuestCodec.readString(packetReader);
    QuestCodec.readString(packetReader);
    tag(packetReader, "DynamicInfo");
    tag(packetReader, "Apple::DynamicPlayerInfo");
    Span found = null;
    int firstTag = OpcodeHash.hash16("UnlockedEquipSlotList");
    for (int offset = packetReader.position(); offset <= payload.length - 12; offset++) {
      if ((payload[offset] & 255) != (firstTag & 255)) {
        continue;
      }
      Span candidate = readCandidate(new PacketReader(payload, offset), offset);
      if (candidate == null) {
        continue;
      }
      if (found != null) {
        throw new IllegalStateException("Ambiguous typed equipment-unlock map");
      }
      found = candidate;
    }
    if (found == null) {
      throw new IllegalArgumentException("Missing typed equipment-unlock map");
    }
    return found;
  }

  // 相同短标签可出现在其他子结构。核实容器、每个索引标签和后继字段，不靠吞异常定位。
  private static Span readCandidate(PacketReader reader, int start) {
    if (!mapHeader(reader, "UnlockedEquipSlotList")) {
      return null;
    }
    long tabs = reader.u32();
    if (tabs > MAX_LIST_ITEMS || tabs * 12 + 4 > reader.remaining()) {
      return null;
    }
    Map<Integer, List<Integer>> values = new LinkedHashMap<>();
    for (int index = 0; index < tabs; index++) {
      if (reader.remaining() < 12) {
        return null;
      }
      int tab = (int) reader.u32();
      List<Integer> slots = readSlots(reader, index);
      if (slots == null || values.putIfAbsent(tab, slots) != null) {
        return null;
      }
    }
    int end = reader.position();
    if (!mapHeader(reader, "PartyIntrusionProbabilites")) {
      return null;
    }
    return new Span(start, end, Collections.unmodifiableMap(values));
  }

  private static boolean mapHeader(PacketReader reader, String key) {
    return reader.remaining() >= 4 && reader.u16() == OpcodeHash.hash16(key)
        && reader.u16() == OpcodeHash.hash16("associative_array");
  }

  private static List<Integer> readSlots(PacketReader reader, int index) {
    if (reader.remaining() < 8 || reader.u16() != OpcodeHash.hash16("item_second_" + index)
        || reader.u16() != OpcodeHash.hash16("array")) {
      return null;
    }
    long count = reader.u32();
    if (count > MAX_LIST_ITEMS || count * 4 > reader.remaining()) {
      return null;
    }
    List<Integer> slots = new ArrayList<>((int) count);
    for (int item = 0; item < count; item++) {
      slots.add((int) reader.u32());
    }
    return List.copyOf(slots);
  }

  private static void tag(PacketReader packetReader, String tagKey) {
    if (packetReader.u16() != OpcodeHash.hash16(tagKey)) {
      throw new IllegalArgumentException("Unexpected unlock snapshot field: " + tagKey);
    }
  }

  private static record Span(int start, int end, Map<Integer, List<Integer>> values) {}
}
