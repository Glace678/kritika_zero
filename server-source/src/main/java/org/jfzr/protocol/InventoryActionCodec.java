/* 【模块职责】解析库存排序与移除请求，并编码结果。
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

  public static Sort readSort(byte[] payload) {
    PacketReader reader = new PacketReader(payload);
    if (reader.remaining() < 13) {
      throw new IllegalArgumentException("Short RearrangeItem");
    }
    int tab = (int) reader.u32();
    int shuffle = reader.u8();
    if (shuffle > 1) {
      throw new IllegalArgumentException("Invalid Shuffle");
    }
    List<Swap> swaps = readSwaps(reader);
    footer(reader);
    return new Sort(tab, shuffle != 0, swaps);
  }

  private static List<Swap> readSwaps(PacketReader reader) {
    if (reader.u16() != 51319 || reader.u16() != 14652) {
      throw new IllegalArgumentException("Invalid ItemSwapInfo container");
    }
    long count = reader.u32();
    if (count * 8L > reader.remaining()) {
      throw new IllegalArgumentException("Invalid swap count");
    }
    var swaps = new ArrayList<Swap>();
    for (int index = 0; index < count; index++) {
      if (reader.u16() != OpcodeHash.hash16("item_" + index) || reader.u16() != 45978) {
        throw new IllegalArgumentException("Invalid swap pair");
      }
      swaps.add(new Swap(reader.u16(), reader.u16()));
    }
    return List.copyOf(swaps);
  }

  public static Remove readRemove(byte[] payload) {
    PacketReader reader = new PacketReader(payload);
    String tab = QuestCodec.readString(reader);
    if (reader.remaining() < 4) {
      throw new IllegalArgumentException("Short RemoveItem");
    }
    int slot = reader.u16();
    int count = reader.u16();
    if (count == 0) {
      throw new IllegalArgumentException("Invalid removal slot/count");
    }
    footer(reader);
    return new Remove(tab, slot, count);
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
      InventoryActionCodec.Swap currentSwap = swapList.get(index);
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
