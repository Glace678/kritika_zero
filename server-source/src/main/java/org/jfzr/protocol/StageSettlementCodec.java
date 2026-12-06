package org.jfzr.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

public final class StageSettlementCodec {
  public static final int CLEAR = OpcodeHash.hash16("fda1e74aa0dd46719799df52019f0ee9");
  public static final int REWARD = OpcodeHash.hash16("dfaaf8a1f9b84f14172a64c8eb308760");
  public static final int REQUEST = 6941;
  public static final int CARD_COUNT = 4;
  private static final int ARRAY = 14652;

  private StageSettlementCodec() {
  }

  public static int readIndex(byte[] var0) {
    if (var0 != null && (var0.length == 4 || var0.length == 7)) {
      long var1 = new PacketReader(var0).u32();
      if (var1 >= 4L) {
        throw new IllegalArgumentException("StageReward index outside four native cards");
      } else {
        return (int)var1;
      }
    } else {
      throw new IllegalArgumentException("StageReward request requires one uint32 plus optional3B client trailer");
    }
  }

  public static byte[] clear(StageSettlementCodec.Clear var0) {
    PacketWriter var1 = new PacketWriter()
      .f32(var0.playTime())
      .f32(var0.serverTime())
      .u32(var0.score())
      .u32(var0.assistScore())
      .f32(var0.average())
      .f32(var0.bonusAverage())
      .u32(var0.kills())
      .u32(var0.gotHit())
      .u32(var0.dead())
      .u8(var0.perfect() ? 1 : 0)
      .bytes(RoleListBuilder.wstr(var0.grade()))
      .bytes(RoleListBuilder.wstr(var0.medal()))
      .bytes(RoleListBuilder.wstr(var0.mvp()));
    tag(var1, "ExpReport", OpcodeHash.hash16("Apple::Serializable::ExpReportData"));

    for (long var3 : var0.experience()) {
      var1.u32(var3);
    }

    tag(var1, "SectorRewardItems", 14652);
    var1.u32(0L);
    var1.bytes(RoleListBuilder.wstr(var0.movie())).u32(var0.abilityPoint()).u8(var0.mazeTimeOver() ? 1 : 0);
    return var1.toByteArray();
  }

  public static StageSettlementCodec.Clear readClear(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    float var2 = f32(var1);
    float var3 = f32(var1);
    long var4 = var1.u32();
    long var6 = var1.u32();
    float var8 = f32(var1);
    float var9 = f32(var1);
    long var10 = var1.u32();
    long var12 = var1.u32();
    long var14 = var1.u32();
    boolean var16 = var1.u8() != 0;
    String var17 = str(var1);
    String var18 = str(var1);
    String var19 = str(var1);
    expect(var1, "ExpReport", OpcodeHash.hash16("Apple::Serializable::ExpReportData"));
    ArrayList var20 = new ArrayList();

    for (int var21 = 0; var21 < 17; var21++) {
      var20.add(var1.u32());
    }

    expect(var1, "SectorRewardItems", 14652);
    if (var1.u32() != 0L) {
      throw new IllegalArgumentException("Nonempty sector rewards are outside stage-clear serializer");
    } else {
      String var25 = str(var1);
      long var22 = var1.u32();
      boolean var24 = var1.u8() != 0;
      if (var1.remaining() != 0) {
        throw new IllegalArgumentException("Unread stage-clear suffix");
      } else {
        return new StageSettlementCodec.Clear(var2, var3, var4, var6, var8, var9, var10, var12, var14, var16, var17, var18, var19, var20, var25, var22, var24);
      }
    }
  }

  public static byte[] reward(StageSettlementCodec.Reward var0) {
    if (var0.index() >= 0 && var0.index() < 4) {
      PacketWriter var1 = new PacketWriter();
      tag(var1, "RewardItems", 14652);
      var1.u32(1L).fieldTag("item_0").u16(45978).bytes(RoleListBuilder.wstr(var0.player()));
      tag(var1, "value", 14652);
      var1.u32((long)var0.items().size());

      for (int var2 = 0; var2 < var0.items().size(); var2++) {
        StageSettlementCodec.RewardItem var3 = var0.items().get(var2);
        var1.fieldTag("item_" + var2).u16(OpcodeHash.hash16("Apple::StageRewardItem")).u32((long)var3.rewardType()).fieldTag("Item").bytes(var3.item());
      }

      return var1.bytes(RoleListBuilder.wstr(var0.mvp())).u32((long)var0.index()).toByteArray();
    } else {
      throw new IllegalArgumentException("Invalid selected card");
    }
  }

  public static StageSettlementCodec.Reward readReward(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    expect(var1, "RewardItems", 14652);
    if (var1.u32() != 1L) {
      throw new IllegalArgumentException("Expected one local reward owner");
    } else if (var1.u16() == OpcodeHash.hash16("item_0") && var1.u16() == 45978) {
      String var2 = str(var1);
      expect(var1, "value", 14652);
      int var3 = (int)var1.u32();
      if (var3 >= 0 && var3 <= 16) {
        ArrayList var4 = new ArrayList();

        for (int var5 = 0; var5 < var3; var5++) {
          if (var1.u16() != OpcodeHash.hash16("item_" + var5) || var1.u16() != OpcodeHash.hash16("Apple::StageRewardItem")) {
            throw new IllegalArgumentException("Invalid StageRewardItem");
          }

          int var6 = (int)var1.u32();
          if (var1.u16() != OpcodeHash.hash16("Item")) {
            throw new IllegalArgumentException("Missing Item field");
          }

          int var7 = var1.position();
          readItem(var1);
          var4.add(new StageSettlementCodec.RewardItem(var6, Arrays.copyOfRange(var0, var7, var1.position())));
        }

        String var8 = str(var1);
        int var9 = (int)var1.u32();
        if (var1.remaining() != 0) {
          throw new IllegalArgumentException("Unread reward suffix");
        } else {
          return new StageSettlementCodec.Reward(var2, var4, var8, var9);
        }
      } else {
        throw new IllegalArgumentException("Invalid rewards count");
      }
    } else {
      throw new IllegalArgumentException("Invalid reward owner pair");
    }
  }

  public static byte[] item(EquipmentCodec.Weapon var0, long var1) {
    if (var1 >= 0L && var1 <= 2147483647L) {
      byte[] var3 = EquipmentCodec.encodeItem(var0);
      if (var1 == 0L) {
        return var3;
      } else {
        PacketReader var4 = new PacketReader(var3);
        int var5 = readItemPrefix(var4);
        ByteBuffer.wrap(var3).order(ByteOrder.LITTLE_ENDIAN).putInt(var5, (int)var1);
        return var3;
      }
    } else {
      throw new IllegalArgumentException("Native GoldValue outside int32");
    }
  }

  public static StageSettlementCodec.ItemView readItem(byte[] var0) {
    PacketReader var1 = new PacketReader(var0);
    StageSettlementCodec.ItemView var2 = readItem(var1);
    if (var1.remaining() != 0) {
      throw new IllegalArgumentException("Unread Item bytes");
    } else {
      return var2;
    }
  }

  public static StageSettlementCodec.ItemView readItem(PacketReader var0) {
    int var1 = var0.position();
    if (var0.u16() != 24720) {
      throw new IllegalArgumentException("Missing Apple::Item");
    } else {
      int var2 = var0.u16();
      long var3 = var0.u32();
      if (var3 == 0L) {
        return new StageSettlementCodec.ItemView(0, 0L, 0L, "", 0L, var0.position());
      } else if (var2 != 0) {
        throw new IllegalArgumentException("Optional reward Item flags are unsupported");
      } else {
        long var5 = var0.u64();
        long var7 = var0.u32();
        String var9 = str(var0);
        var0.u32();
        floatMap(var0, "BaseStatus");
        floatMap(var0, "EnhanceFactors");
        empty(var0, 35605, 14652);
        empty(var0, 10973, 52878);
        empty(var0, 25700, 14652);
        empty(var0, 51167, 14652);
        var0.u32();
        empty(var0, 43268, 14652);
        empty(var0, 48452, 14652);
        empty(var0, 58331, 52878);
        var0.u32();
        long var10 = var0.u32();
        var0.u8();
        date(var0, 26014);
        str(var0);
        str(var0);
        date(var0, 38558);
        var0.u8();
        str(var0);
        str(var0);
        empty(var0, 48823, 52878);
        var0.u32();
        var0.u8();
        str(var0);
        return new StageSettlementCodec.ItemView((int)var3, var5, var7, var9, var10, var0.position() - var1);
      }
    }
  }

  private static int readItemPrefix(PacketReader var0) {
    var0.u16();
    var0.u16();
    var0.u32();
    var0.u64();
    var0.u32();
    str(var0);
    var0.u32();
    floatMap(var0, "BaseStatus");
    floatMap(var0, "EnhanceFactors");

    for (int var4 : new int[]{35605, 10973, 25700, 51167}) {
      empty(var0, var4, var4 == 10973 ? '\uce8e' : 14652);
    }

    var0.u32();

    for (int var8 : new int[]{43268, 48452, 58331}) {
      empty(var0, var8, var8 == 58331 ? '\uce8e' : 14652);
    }

    var0.u32();
    return var0.position();
  }

  private static void date(PacketReader var0, int var1) {
    if (var0.u16() == var1 && var0.u16() == 30425) {
      var0.u64();
    } else {
      throw new IllegalArgumentException("Invalid Item date");
    }
  }

  private static void floatMap(PacketReader var0, String var1) {
    if (var0.u16() == (var1.equals("BaseStatus") ? '\ufc73' : '\ue056') && var0.u16() == 52878) {
      int var2 = (int)var0.u32();
      if (var2 >= 0 && var2 <= 128) {
        for (int var3 = 0; var3 < var2; var3++) {
          str(var0);
          var0.u32();
        }
      } else {
        throw new IllegalArgumentException("Invalid Item status count");
      }
    } else {
      throw new IllegalArgumentException("Invalid Item status field");
    }
  }

  private static void empty(PacketReader var0, int var1, int var2) {
    if (var0.u16() != var1 || var0.u16() != var2 || var0.u32() != 0L) {
      throw new IllegalArgumentException("Unexpected reward Item container");
    }
  }

  private static float f32(PacketReader var0) {
    return Float.intBitsToFloat((int)var0.u32());
  }

  private static String str(PacketReader var0) {
    return QuestCodec.readString(var0);
  }

  private static void tag(PacketWriter var0, String var1, int var2) {
    var0.fieldTag(var1).u16(var2);
  }

  private static void expect(PacketReader var0, String var1, int var2) {
    if (var0.u16() != OpcodeHash.hash16(var1) || var0.u16() != var2) {
      throw new IllegalArgumentException("Invalid field " + var1);
    }
  }

  public static record Clear(
    float playTime,
    float serverTime,
    long score,
    long assistScore,
    float average,
    float bonusAverage,
    long kills,
    long gotHit,
    long dead,
    boolean perfect,
    String grade,
    String medal,
    String mvp,
    List<Long> experience,
    String movie,
    long abilityPoint,
    boolean mazeTimeOver
  ) {
    public Clear(
      float playTime,
      float serverTime,
      long score,
      long assistScore,
      float average,
      float bonusAverage,
      long kills,
      long gotHit,
      long dead,
      boolean perfect,
      String grade,
      String medal,
      String mvp,
      List<Long> experience,
      String movie,
      long abilityPoint,
      boolean mazeTimeOver
    ) {
      experience = List.copyOf(experience);
      if (experience.size() != 17) {
        throw new IllegalArgumentException("ExpReport requires17 native scalar fields");
      } else {
        this.playTime = playTime;
        this.serverTime = serverTime;
        this.score = score;
        this.assistScore = assistScore;
        this.average = average;
        this.bonusAverage = bonusAverage;
        this.kills = kills;
        this.gotHit = gotHit;
        this.dead = dead;
        this.perfect = perfect;
        this.grade = grade;
        this.medal = medal;
        this.mvp = mvp;
        this.experience = experience;
        this.movie = movie;
        this.abilityPoint = abilityPoint;
        this.mazeTimeOver = mazeTimeOver;
      }
    }
  }

  public static record ItemView(int hash, long serial, long count, String grade, long gold, int end) {
  }

  public static record Reward(String player, List<StageSettlementCodec.RewardItem> items, String mvp, int index) {
    public Reward(String player, List<StageSettlementCodec.RewardItem> items, String mvp, int index) {
      items = List.copyOf(items);
      this.player = player;
      this.items = items;
      this.mvp = mvp;
      this.index = index;
    }
  }

  public static record RewardItem(int rewardType, byte[] item) {
    public RewardItem(int rewardType, byte[] item) {
      if (Set.of(0, 1, 2).contains(rewardType) && item != null) {
        item = (byte[])item.clone();
        this.rewardType = rewardType;
        this.item = item;
      } else {
        throw new IllegalArgumentException("Invalid stage reward item");
      }
    }
  }
}
