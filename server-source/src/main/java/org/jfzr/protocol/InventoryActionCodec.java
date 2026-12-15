/*
 * 【模块职责】解析库存排序与移除请求，并编码结果。
 * 【上游入口与下游输出】InventoryActions 通过本类读取槽位及列表；是否允许排序和移除由业务校验。
 * 【线程模型与不变量】编解码不移动或删除物品；长度、页签及索引须保留原始布局。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整布局后跑 p4_feature_completion_e2e.py 并核对排序和拒绝。
 */
package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;

public final class InventoryActionCodec {
  public static final int SORT_REQUEST = 58586;
  public static final int SORT_RESULT = 17233;
  public static final int REMOVE_REQUEST = 51357;
  public static final int REMOVE_RESULT = 64462;
  private static final int DROP_REASON = 2;

  private InventoryActionCodec() {}

  public static InventoryActionCodec.Sort readSort(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    if (packetReader.remaining() < 13) {
      throw new IllegalArgumentException("Short RearrangeItem");
    } else {
      int u32 = (int) packetReader.u32();
      int number = packetReader.u8();
      if (number > 1) {
        throw new IllegalArgumentException("Invalid Shuffle");
      } else {
        List entries = readSwaps(packetReader);
        footer(packetReader);
        return new InventoryActionCodec.Sort(u32, number != 0, entries);
      }
    }
  }

  private static List<InventoryActionCodec.Swap> readSwaps(PacketReader packetReader) {
    if (packetReader.u16() == 51319 && packetReader.u16() == 14652) {
      long u32 = packetReader.u32();
      if (u32 * 8L > (long) packetReader.remaining()) {
        throw new IllegalArgumentException("Invalid swap count");
      } else {
        ArrayList entries = new ArrayList();

        for (int index = 0; (long) index < u32; index++) {
          if (packetReader.u16() != OpcodeHash.hash16("item_" + index)
              || packetReader.u16() != 45978) {
            throw new IllegalArgumentException("Invalid swap pair");
          }

          int u16 = packetReader.u16();
          int currentU16 = packetReader.u16();
          entries.add(new InventoryActionCodec.Swap(u16, currentU16));
        }

        return List.copyOf(entries);
      }
    } else {
      throw new IllegalArgumentException("Invalid ItemSwapInfo container");
    }
  }

  public static InventoryActionCodec.Remove readRemove(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    String string = QuestCodec.readString(packetReader);
    if (packetReader.remaining() < 4) {
      throw new IllegalArgumentException("Short RemoveItem");
    } else {
      int u16 = packetReader.u16();
      int currentU16 = packetReader.u16();
      if (currentU16 == 0) {
        throw new IllegalArgumentException("Invalid removal slot/count");
      } else {
        footer(packetReader);
        return new InventoryActionCodec.Remove(string, u16, currentU16);
      }
    }
  }

  private static void footer(PacketReader packetReader) {
    if (packetReader.remaining() != 0 && packetReader.remaining() != 3) {
      throw new IllegalArgumentException("Unexpected inventory request tail");
    }
  }

  public static byte[] sortResult(
      int sortResultIndex, List<InventoryActionCodec.Swap> swapList, int inputSortResultIndex) {
    PacketWriter packetWriter =
        new PacketWriter()
            .u32((long) sortResultIndex)
            .u16(51319)
            .u16(14652)
            .u32((long) swapList.size());

    for (int index = 0; index < swapList.size(); index++) {
      InventoryActionCodec.Swap currentSwap = (InventoryActionCodec.Swap) swapList.get(index);
      packetWriter
          .fieldTag("item_" + index)
          .u16(45978)
          .u16(currentSwap.source())
          .u16(currentSwap.target());
    }

    return packetWriter.u32((long) inputSortResultIndex).toByteArray();
  }

  public static byte[] removeResult(int removeResultIndex) {
    return new PacketWriter()
        .u32((long) removeResultIndex)
        .fieldTag("BlockExpiration")
        .u16(30425)
        .u64(0L)
        .toByteArray();
  }

  public static byte[] removedItem(
      FeatureDb.InvRow invRow, int removedItemIndex, int inputRemovedItemIndex) {
    byte[] payload =
        removedItemIndex == 0
            ? BackpackSender.buildEmpty(invRow.tab(), invRow.slot())
            : BackpackSender.buildDefinition(invRow, removedItemIndex);
    if (payload == null) {
      throw new IllegalStateException("Missing SetItem template");
    } else {
      put32(payload, payload.length - 12, -inputRemovedItemIndex);
      put32(payload, payload.length - 8, 2);
      return payload;
    }
  }

  private static void put32(byte[] payload, int put32Index, int inputPut32Index) {
    for (int index = 0; index < 4; index++) {
      payload[put32Index + index] = (byte) (inputPut32Index >>> 8 * index);
    }
  }

  public static record Remove(String tab, int slot, int count) {}

  public static record Sort(int tab, boolean shuffle, List<InventoryActionCodec.Swap> swaps) {}

  public static record Swap(int source, int target) {}
}
