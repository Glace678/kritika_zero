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
import java.util.Map.Entry;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class QuestEquipUnlockSnapshot {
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
        Map lookup = new QuestAuxiliaryDao(gameContext.database()).unlocked(character.id());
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
      List currentEntries =
          orderedLookup.computeIfAbsent(Integer.valueOf(0), inputNumber -> new ArrayList());

      for (int currentNumber : inputValues) {
        if (currentNumber < 0 || currentNumber > 65535) {
          throw new IllegalArgumentException("Invalid unlocked equipment slot");
        }

        if (!currentEntries.contains(currentNumber)) {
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

    for (Entry entry : lookup.entrySet()) {
      packetWriter
          .u32((long) ((Integer) entry.getKey()).intValue())
          .fieldTag("item_second_" + number++)
          .fieldTag("array")
          .u32((long) ((List) entry.getValue()).size());

      for (int currentNumber :
          (java.lang.Iterable<Integer>) (java.lang.Iterable<?>) ((List) entry.getValue())) {
        packetWriter.u32((long) currentNumber);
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
    QuestEquipUnlockSnapshot.Span currentSpan = null;

    for (int position = packetReader.position(); position + 12 <= payload.length; position++) {
      PacketReader currentPacketReader = new PacketReader(payload, position);
      if (currentPacketReader.u16() == OpcodeHash.hash16("UnlockedEquipSlotList")
          && currentPacketReader.u16() == OpcodeHash.hash16("associative_array")) {
        try {
          Span candidate = readUnlockMapCandidate(currentPacketReader, position);
          if (candidate == null) {
            continue;
          }
          if (currentSpan != null) {
            throw new IllegalStateException("Ambiguous typed equipment-unlock map");
          }
          currentSpan = candidate;
        } catch (IndexOutOfBoundsException | IllegalArgumentException runtimeException) {
        }
      }
    }

    if (currentSpan == null) {
      throw new IllegalArgumentException("Missing typed equipment-unlock map");
    } else {
      return currentSpan;
    }
  }

  private static Span readUnlockMapCandidate(PacketReader currentPacketReader, int position) {
    long u32 = currentPacketReader.u32();
    if (u32 > 4096L || u32 * 12L > (long) currentPacketReader.remaining()) {
      return null;
    }
    LinkedHashMap orderedLookup = new LinkedHashMap();

    for (int index = 0; (long) index < u32; index++) {
      int currentU32 = (int) currentPacketReader.u32();
      tag(currentPacketReader, "item_second_" + index);
      tag(currentPacketReader, "array");
      long localU32 = currentPacketReader.u32();
      if (localU32 > 4096L || localU32 * 4L > (long) currentPacketReader.remaining()) {
        throw new IllegalArgumentException("Invalid unlock vector");
      }

      ArrayList entries = new ArrayList();

      for (int currentIndex = 0; (long) currentIndex < localU32; currentIndex++) {
        entries.add((int) currentPacketReader.u32());
      }

      if (orderedLookup.putIfAbsent(currentU32, List.copyOf(entries)) != null) {
        throw new IllegalArgumentException("Duplicate unlock tab");
      }
    }

    int currentPosition = currentPacketReader.position();
    tag(currentPacketReader, "PartyIntrusionProbabilites");
    tag(currentPacketReader, "associative_array");
    return new Span(position, currentPosition, Collections.unmodifiableMap(orderedLookup));
  }

  private static void tag(PacketReader packetReader, String tagKey) {
    if (packetReader.u16() != OpcodeHash.hash16(tagKey)) {
      throw new IllegalArgumentException("Unexpected unlock snapshot field: " + tagKey);
    }
  }

  private static record Span(int start, int end, Map<Integer, List<Integer>> values) {}
}
