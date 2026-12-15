/*
 * 【模块职责】编解码清关报告、翻牌索引、奖励通知和嵌套物品。
 * 【上游入口与下游输出】GameHandler 接 0x1B1D 并用结算服务的结果发包；MonsterLootSync 复用物品结构。
 * 【线程模型与不变量】编解码不发奖，不代替 DAO 幂等；四张卡与容器标签须保持有据。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整字段后跑 zenith_native_journey.py，并检查奖品结构仍可完整回读。
 */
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

  private StageSettlementCodec() {}

  public static int readIndex(byte[] payload) {
    if (payload != null && (payload.length == 4 || payload.length == 7)) {
      long identifier = new PacketReader(payload).u32();
      if (identifier >= 4L) {
        throw new IllegalArgumentException("StageReward index outside four native cards");
      } else {
        return (int) identifier;
      }
    } else {
      throw new IllegalArgumentException(
          "StageReward request requires one uint32 plus optional3B client trailer");
    }
  }

  public static byte[] clear(StageSettlementCodec.Clear inputClear) {
    PacketWriter packetWriter =
        new PacketWriter()
            .f32(inputClear.playTime())
            .f32(inputClear.serverTime())
            .u32(inputClear.score())
            .u32(inputClear.assistScore())
            .f32(inputClear.average())
            .f32(inputClear.bonusAverage())
            .u32(inputClear.kills())
            .u32(inputClear.gotHit())
            .u32(inputClear.dead())
            .u8(inputClear.perfect() ? 1 : 0)
            .bytes(RoleListBuilder.wstr(inputClear.grade()))
            .bytes(RoleListBuilder.wstr(inputClear.medal()))
            .bytes(RoleListBuilder.wstr(inputClear.mvp()));
    tag(packetWriter, "ExpReport", OpcodeHash.hash16("Apple::Serializable::ExpReportData"));

    for (long identifier : inputClear.experience()) {
      packetWriter.u32(identifier);
    }

    tag(packetWriter, "SectorRewardItems", 14652);
    packetWriter.u32(0L);
    packetWriter
        .bytes(RoleListBuilder.wstr(inputClear.movie()))
        .u32(inputClear.abilityPoint())
        .u8(inputClear.mazeTimeOver() ? 1 : 0);
    return packetWriter.toByteArray();
  }

  public static StageSettlementCodec.Clear readClear(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    float currentF32 = f32(packetReader);
    float localF32 = f32(packetReader);
    long u32 = packetReader.u32();
    long currentU32 = packetReader.u32();
    float f322 = f32(packetReader);
    float f323 = f32(packetReader);
    long localU32 = packetReader.u32();
    long u322 = packetReader.u32();
    long u323 = packetReader.u32();
    boolean enabled = packetReader.u8() != 0;
    String currentStr = str(packetReader);
    String localStr = str(packetReader);
    String str2 = str(packetReader);
    expect(packetReader, "ExpReport", OpcodeHash.hash16("Apple::Serializable::ExpReportData"));
    ArrayList entries = new ArrayList();

    for (int currentIndex = 0; currentIndex < 17; currentIndex++) {
      entries.add(packetReader.u32());
    }

    expect(packetReader, "SectorRewardItems", 14652);
    if (packetReader.u32() != 0L) {
      throw new IllegalArgumentException(
          "Nonempty sector rewards are outside stage-clear serializer");
    } else {
      String str3 = str(packetReader);
      long u324 = packetReader.u32();
      boolean currentEnabled = packetReader.u8() != 0;
      if (packetReader.remaining() != 0) {
        throw new IllegalArgumentException("Unread stage-clear suffix");
      } else {
        return new StageSettlementCodec.Clear(
            currentF32,
            localF32,
            u32,
            currentU32,
            f322,
            f323,
            localU32,
            u322,
            u323,
            enabled,
            currentStr,
            localStr,
            str2,
            entries,
            str3,
            u324,
            currentEnabled);
      }
    }
  }

  public static byte[] reward(StageSettlementCodec.Reward inputReward) {
    if (inputReward.index() >= 0 && inputReward.index() < 4) {
      PacketWriter packetWriter = new PacketWriter();
      tag(packetWriter, "RewardItems", 14652);
      packetWriter
          .u32(1L)
          .fieldTag("item_0")
          .u16(45978)
          .bytes(RoleListBuilder.wstr(inputReward.player()));
      tag(packetWriter, "value", 14652);
      packetWriter.u32((long) inputReward.items().size());

      for (int currentIndex = 0; currentIndex < inputReward.items().size(); currentIndex++) {
        StageSettlementCodec.RewardItem rewardItem = inputReward.items().get(currentIndex);
        packetWriter
            .fieldTag("item_" + currentIndex)
            .u16(OpcodeHash.hash16("Apple::StageRewardItem"))
            .u32((long) rewardItem.rewardType())
            .fieldTag("Item")
            .bytes(rewardItem.item());
      }

      return packetWriter
          .bytes(RoleListBuilder.wstr(inputReward.mvp()))
          .u32((long) inputReward.index())
          .toByteArray();
    } else {
      throw new IllegalArgumentException("Invalid selected card");
    }
  }

  public static StageSettlementCodec.Reward readReward(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    expect(packetReader, "RewardItems", 14652);
    if (packetReader.u32() != 1L) {
      throw new IllegalArgumentException("Expected one local reward owner");
    } else if (packetReader.u16() == OpcodeHash.hash16("item_0") && packetReader.u16() == 45978) {
      String currentStr = str(packetReader);
      expect(packetReader, "value", 14652);
      int u32 = (int) packetReader.u32();
      if (u32 >= 0 && u32 <= 16) {
        ArrayList entries = new ArrayList();

        for (int currentIndex = 0; currentIndex < u32; currentIndex++) {
          if (packetReader.u16() != OpcodeHash.hash16("item_" + currentIndex)
              || packetReader.u16() != OpcodeHash.hash16("Apple::StageRewardItem")) {
            throw new IllegalArgumentException("Invalid StageRewardItem");
          }

          int currentU32 = (int) packetReader.u32();
          if (packetReader.u16() != OpcodeHash.hash16("Item")) {
            throw new IllegalArgumentException("Missing Item field");
          }

          int position = packetReader.position();
          readItem(packetReader);
          entries.add(
              new StageSettlementCodec.RewardItem(
                  currentU32, Arrays.copyOfRange(payload, position, packetReader.position())));
        }

        String localStr = str(packetReader);
        int localU32 = (int) packetReader.u32();
        if (packetReader.remaining() != 0) {
          throw new IllegalArgumentException("Unread reward suffix");
        } else {
          return new StageSettlementCodec.Reward(currentStr, entries, localStr, localU32);
        }
      } else {
        throw new IllegalArgumentException("Invalid rewards count");
      }
    } else {
      throw new IllegalArgumentException("Invalid reward owner pair");
    }
  }

  public static byte[] item(EquipmentCodec.Weapon weapon, long itemId) {
    if (itemId >= 0L && itemId <= 2147483647L) {
      byte[] encodeItem = EquipmentCodec.encodeItem(weapon);
      if (itemId == 0L) {
        return encodeItem;
      } else {
        PacketReader packetReader = new PacketReader(encodeItem);
        int itemPrefix = readItemPrefix(packetReader);
        ByteBuffer.wrap(encodeItem).order(ByteOrder.LITTLE_ENDIAN).putInt(itemPrefix, (int) itemId);
        return encodeItem;
      }
    } else {
      throw new IllegalArgumentException("Native GoldValue outside int32");
    }
  }

  public static StageSettlementCodec.ItemView readItem(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    StageSettlementCodec.ItemView itemView = readItem(packetReader);
    if (packetReader.remaining() != 0) {
      throw new IllegalArgumentException("Unread Item bytes");
    } else {
      return itemView;
    }
  }

  public static StageSettlementCodec.ItemView readItem(PacketReader packetReader) {
    int position = packetReader.position();
    if (packetReader.u16() != 24720) {
      throw new IllegalArgumentException("Missing Apple::Item");
    } else {
      int u16 = packetReader.u16();
      long u32 = packetReader.u32();
      if (u32 == 0L) {
        return new StageSettlementCodec.ItemView(0, 0L, 0L, "", 0L, packetReader.position());
      } else if (u16 != 0) {
        throw new IllegalArgumentException("Optional reward Item flags are unsupported");
      } else {
        long u64 = packetReader.u64();
        long currentU32 = packetReader.u32();
        String currentStr = str(packetReader);
        packetReader.u32();
        floatMap(packetReader, "BaseStatus");
        floatMap(packetReader, "EnhanceFactors");
        empty(packetReader, 35605, 14652);
        empty(packetReader, 10973, 52878);
        empty(packetReader, 25700, 14652);
        empty(packetReader, 51167, 14652);
        packetReader.u32();
        empty(packetReader, 43268, 14652);
        empty(packetReader, 48452, 14652);
        empty(packetReader, 58331, 52878);
        packetReader.u32();
        long localU32 = packetReader.u32();
        packetReader.u8();
        date(packetReader, 26014);
        str(packetReader);
        str(packetReader);
        date(packetReader, 38558);
        packetReader.u8();
        str(packetReader);
        str(packetReader);
        empty(packetReader, 48823, 52878);
        packetReader.u32();
        packetReader.u8();
        str(packetReader);
        return new StageSettlementCodec.ItemView(
            (int) u32, u64, currentU32, currentStr, localU32, packetReader.position() - position);
      }
    }
  }

  private static int readItemPrefix(PacketReader packetReader) {
    packetReader.u16();
    packetReader.u16();
    packetReader.u32();
    packetReader.u64();
    packetReader.u32();
    str(packetReader);
    packetReader.u32();
    floatMap(packetReader, "BaseStatus");
    floatMap(packetReader, "EnhanceFactors");

    for (int number : new int[] {35605, 10973, 25700, 51167}) {
      empty(packetReader, number, number == 10973 ? '\uce8e' : 14652);
    }

    packetReader.u32();

    for (int currentNumber : new int[] {43268, 48452, 58331}) {
      empty(packetReader, currentNumber, currentNumber == 58331 ? '\uce8e' : 14652);
    }

    packetReader.u32();
    return packetReader.position();
  }

  private static void date(PacketReader packetReader, int dateIndex) {
    if (packetReader.u16() == dateIndex && packetReader.u16() == 30425) {
      packetReader.u64();
    } else {
      throw new IllegalArgumentException("Invalid Item date");
    }
  }

  private static void floatMap(PacketReader packetReader, String key) {
    if (packetReader.u16() == (key.equals("BaseStatus") ? '\ufc73' : '\ue056')
        && packetReader.u16() == 52878) {
      int u32 = (int) packetReader.u32();
      if (u32 >= 0 && u32 <= 128) {
        for (int currentIndex = 0; currentIndex < u32; currentIndex++) {
          str(packetReader);
          packetReader.u32();
        }
      } else {
        throw new IllegalArgumentException("Invalid Item status count");
      }
    } else {
      throw new IllegalArgumentException("Invalid Item status field");
    }
  }

  private static void empty(PacketReader packetReader, int emptyIndex, int inputEmptyIndex) {
    if (packetReader.u16() != emptyIndex
        || packetReader.u16() != inputEmptyIndex
        || packetReader.u32() != 0L) {
      throw new IllegalArgumentException("Unexpected reward Item container");
    }
  }

  private static float f32(PacketReader packetReader) {
    return Float.intBitsToFloat((int) packetReader.u32());
  }

  private static String str(PacketReader packetReader) {
    return QuestCodec.readString(packetReader);
  }

  private static void tag(PacketWriter packetWriter, String tagKey, int tagIndex) {
    packetWriter.fieldTag(tagKey).u16(tagIndex);
  }

  private static void expect(PacketReader packetReader, String expectKey, int expectIndex) {
    if (packetReader.u16() != OpcodeHash.hash16(expectKey) || packetReader.u16() != expectIndex) {
      throw new IllegalArgumentException("Invalid field " + expectKey);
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
      boolean mazeTimeOver) {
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
        boolean mazeTimeOver) {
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

  public static record ItemView(
      int hash, long serial, long count, String grade, long gold, int end) {}

  public static record Reward(
      String player, List<StageSettlementCodec.RewardItem> items, String mvp, int index) {
    public Reward(
        String player, List<StageSettlementCodec.RewardItem> items, String mvp, int index) {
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
        item = (byte[]) item.clone();
        this.rewardType = rewardType;
        this.item = item;
      } else {
        throw new IllegalArgumentException("Invalid stage reward item");
      }
    }
  }
}
