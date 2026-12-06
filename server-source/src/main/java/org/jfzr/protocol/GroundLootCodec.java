package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class GroundLootCodec {
  public static final int DROP = 30112;
  public static final int PICKUP = 51373;
  public static final int REQUEST = 33371;

  private GroundLootCodec() {
  }

  public static int request(byte[] var0) {
    if (var0 != null && (var0.length == 4 || var0.length == 7)) {
      return (int)new PacketReader(var0).u32();
    } else {
      throw new IllegalArgumentException("Pickup requires one serial plus optional3B client trailer");
    }
  }

  public static byte[] result(int var0, int var1) {
    return new PacketWriter().u32((long)var0).u32((long)var1).toByteArray();
  }

  public static byte[] drops(List<GroundLootCodec.Drop> var0) {
    PacketWriter var1 = new PacketWriter().u16(38690).u16(14652).u32((long)var0.size());

    for (int var2 = 0; var2 < var0.size(); var2++) {
      GroundLootCodec.Drop var3 = (GroundLootCodec.Drop)var0.get(var2);
      var1.fieldTag("item_" + var2).u16(38995).u32((long)var3.serial()).bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(""));
      vector(var1, 24010, var3.x(), var3.y(), var3.z());
      vector(var1, 18081, var3.dx(), var3.dy(), var3.dz());
      vector(var1, 47276, 1.0F, 1.0F, 1.0F);
      var1.u32(4L)
        .fieldTag("Buffs")
        .u16(28627)
        .fieldTag("List")
        .fieldTag("array")
        .u32(0L)
        .u32(0L)
        .bytes(RoleListBuilder.wstr(""))
        .u32(0L)
        .bytes(RoleListBuilder.wstr("UNKNOWN"))
        .u32(1L)
        .u16(17421)
        .u32(214780095L)
        .u8(0)
        .u64(0L)
        .u64(0L)
        .u8(0)
        .u32(0L)
        .u32(0L)
        .u8(1)
        .u32((long)var3.owner())
        .u16(52394)
        .bytes(var3.item())
        .u32((long)var3.rank());
    }

    return var1.toByteArray();
  }

  public static List<GroundLootCodec.Drop> readDrops(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    expect(var1.u16() == 38690 && var1.u16() == 14652);
    int var2 = (int)var1.u32();
    expect(var2 >= 0 && var2 <= 4096);
    ArrayList var3 = new ArrayList();

    for (int var4 = 0; var4 < var2; var4++) {
      expect(var1.u16() == OpcodeHash.hash16("item_" + var4) && var1.u16() == 38995);
      int var5 = (int)var1.u32();
      expect(QuestCodec.readString(var1).isEmpty() && QuestCodec.readString(var1).isEmpty());
      expect(var1.u16() == 24010);
      float var6 = f32(var1);
      float var7 = f32(var1);
      float var8 = f32(var1);
      expect(var1.u16() == 18081);
      float var9 = f32(var1);
      float var10 = f32(var1);
      float var11 = f32(var1);
      expect(var1.u16() == 47276 && f32(var1) == 1.0F && f32(var1) == 1.0F && f32(var1) == 1.0F && var1.u32() == 4L);
      expect(
        var1.u16() == OpcodeHash.hash16("Buffs")
          && var1.u16() == 28627
          && var1.u16() == OpcodeHash.hash16("List")
          && var1.u16() == OpcodeHash.hash16("array")
          && var1.u32() == 0L
          && var1.u32() == 0L
      );
      expect(QuestCodec.readString(var1).isEmpty() && var1.u32() == 0L && QuestCodec.readString(var1).equals("UNKNOWN") && var1.u32() == 1L);
      expect(
        var1.u16() == 17421
          && var1.u32() == 214780095L
          && var1.u8() == 0
          && var1.u64() == 0L
          && var1.u64() == 0L
          && var1.u8() == 0
          && var1.u32() == 0L
          && var1.u32() == 0L
          && var1.u8() == 1
      );
      int var12 = (int)var1.u32();
      expect(var1.u16() == 52394);
      int var13 = var1.position();
      StageSettlementCodec.readItem(var1);
      byte[] var14 = Arrays.copyOfRange(var0, var13, var1.position());
      int var15 = (int)var1.u32();
      var3.add(new GroundLootCodec.Drop(var5, var6, var7, var8, var9, var10, var11, var12, var15, var14));
    }

    expect(var1.remaining() == 0);
    return List.copyOf(var3);
  }

  public static byte[] remove(int var0) {
    return new PacketWriter().u16(9281).u16(14652).u32(1L).u32((long)var0).u16(25058).u16(14652).u32(0L).toByteArray();
  }

  private static float f32(PacketReader var0) {
    return Float.intBitsToFloat((int)var0.u32());
  }

  private static void vector(PacketWriter var0, int var1, float var2, float var3, float var4) {
    var0.u16(var1).f32(var2).f32(var3).f32(var4);
  }

  private static void expect(boolean var0) {
    if (!var0) {
      throw new IllegalArgumentException("Unsupported native ground-drop representation");
    }
  }

  public static record Drop(int serial, float x, float y, float z, float dx, float dy, float dz, int owner, int rank, byte[] item) {
  }
}
