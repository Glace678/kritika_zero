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

  private InventoryActionCodec() {
  }

  public static InventoryActionCodec.Sort readSort(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    if (var1.remaining() < 13) {
      throw new IllegalArgumentException("Short RearrangeItem");
    } else {
      int var2 = (int)var1.u32();
      int var3 = var1.u8();
      if (var3 > 1) {
        throw new IllegalArgumentException("Invalid Shuffle");
      } else {
        List var4 = readSwaps(var1);
        footer(var1);
        return new InventoryActionCodec.Sort(var2, var3 != 0, var4);
      }
    }
  }

  private static List<InventoryActionCodec.Swap> readSwaps(PacketReader var0) {
    if (var0.u16() == 51319 && var0.u16() == 14652) {
      long var1 = var0.u32();
      if (var1 * 8L > (long)var0.remaining()) {
        throw new IllegalArgumentException("Invalid swap count");
      } else {
        ArrayList var3 = new ArrayList();

        for (int var4 = 0; (long)var4 < var1; var4++) {
          if (var0.u16() != OpcodeHash.hash16("item_" + var4) || var0.u16() != 45978) {
            throw new IllegalArgumentException("Invalid swap pair");
          }

          int var5 = var0.u16();
          int var6 = var0.u16();
          var3.add(new InventoryActionCodec.Swap(var5, var6));
        }

        return List.copyOf(var3);
      }
    } else {
      throw new IllegalArgumentException("Invalid ItemSwapInfo container");
    }
  }

  public static InventoryActionCodec.Remove readRemove(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    String var2 = QuestCodec.readString(var1);
    if (var1.remaining() < 4) {
      throw new IllegalArgumentException("Short RemoveItem");
    } else {
      int var3 = var1.u16();
      int var4 = var1.u16();
      if (var4 == 0) {
        throw new IllegalArgumentException("Invalid removal slot/count");
      } else {
        footer(var1);
        return new InventoryActionCodec.Remove(var2, var3, var4);
      }
    }
  }

  private static void footer(PacketReader var0) {
    if (var0.remaining() != 0 && var0.remaining() != 3) {
      throw new IllegalArgumentException("Unexpected inventory request tail");
    }
  }

  public static byte[] sortResult(int var0, List<InventoryActionCodec.Swap> var1, int var2) {
    PacketWriter var3 = new PacketWriter().u32((long)var0).u16(51319).u16(14652).u32((long)var1.size());

    for (int var4 = 0; var4 < var1.size(); var4++) {
      InventoryActionCodec.Swap var5 = (InventoryActionCodec.Swap)var1.get(var4);
      var3.fieldTag("item_" + var4).u16(45978).u16(var5.source()).u16(var5.target());
    }

    return var3.u32((long)var2).toByteArray();
  }

  public static byte[] removeResult(int var0) {
    return new PacketWriter().u32((long)var0).fieldTag("BlockExpiration").u16(30425).u64(0L).toByteArray();
  }

  public static byte[] removedItem(FeatureDb.InvRow var0, int var1, int var2) {
    byte[] var3 = var1 == 0 ? BackpackSender.buildEmpty(var0.tab(), var0.slot()) : BackpackSender.buildDefinition(var0, var1);
    if (var3 == null) {
      throw new IllegalStateException("Missing SetItem template");
    } else {
      put32(var3, var3.length - 12, -var2);
      put32(var3, var3.length - 8, 2);
      return var3;
    }
  }

  private static void put32(byte[] var0, int var1, int var2) {
    for (int var3 = 0; var3 < 4; var3++) {
      var0[var1 + var3] = (byte)(var2 >>> 8 * var3);
    }
  }

  public static record Remove(String tab, int slot, int count) {
  }

  public static record Sort(int tab, boolean shuffle, List<InventoryActionCodec.Swap> swaps) {
  }

  public static record Swap(int source, int target) {
  }
}
