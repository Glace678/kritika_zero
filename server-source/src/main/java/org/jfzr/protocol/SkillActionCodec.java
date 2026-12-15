/*
 * 【模块职责】解析单项及批量学技能请求并编码结果。
 * 【上游入口与下游输出】SkillActions 接收请求并根据业务状态使用 0x419F；保留技能哈希、页签、目标等级。
 * 【线程模型与不变量】编解码不增减技能点或写技能，状态合法性由业务层判断。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增字段后跑 p4_feature_completion_e2e.py 核对学技能和恢复。
 */
package org.jfzr.protocol;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

public final class SkillActionCodec {
  public static final int LEARN = 63728;
  public static final int LEARN_MULTIPLE = 62357;
  public static final int LEARN_RESULT = 16799;

  private SkillActionCodec() {}

  public static SkillActionCodec.Request read(int offset, byte[] payload) {
    if (offset == 63728) {
      return readSingleSkill(payload);
    }
    if (offset != 62357 || payload.length < 15) {
      throw new IllegalArgumentException("Invalid LearnSkillMultiple");
    }
    return readSkillList(payload);
  }

  private static SkillActionCodec.Request readSingleSkill(byte[] payload) {
    if (payload.length != 7) {
      throw new IllegalArgumentException("Invalid LearnSkill size");
    } else {
      return new SkillActionCodec.Request(
          0, List.of(new SkillActionCodec.Target((int) new PacketReader(payload).u32(), -1, 0)));
    }
  }

  private static SkillActionCodec.Request readSkillList(byte[] payload) {
    PacketReader packetReader = new PacketReader(payload);
    int u32 = (int) packetReader.u32();
    long hash16 =
        (long) OpcodeHash.hash16("associative_array") << 16
            | (long) OpcodeHash.hash16("RequestLearnSkillList");
    if (packetReader.u32() != hash16) {
      throw new IllegalArgumentException("Wrong RequestLearnSkillList tag");
    }
    long currentU32 = packetReader.u32();
    if (currentU32 < 1L || currentU32 > 512L || (long) payload.length != 15L + currentU32 * 14L) {
      throw new IllegalArgumentException("Invalid learned skill count");
    }
    ArrayList entries = new ArrayList();
    HashSet members = new HashSet();
    int number = 0;

    while ((long) number < currentU32) {
      int localU32 = (int) packetReader.u32();
      long currentHash16 =
          (long) OpcodeHash.hash16("pair") << 16
              | (long) OpcodeHash.hash16("item_second_" + number);
      if (members.add(localU32) && packetReader.u32() == currentHash16) {
        long u322 = packetReader.u32();
        int u16 = packetReader.u16();
        if (u322 >= 1L && u322 <= 2147483647L) {
          entries.add(new SkillActionCodec.Target(localU32, (int) u322, u16));
          number++;
          continue;
        }

        throw new IllegalArgumentException("Invalid requested skill level");
      }

      throw new IllegalArgumentException("Duplicate skill or wrong level pair tag");
    }

    return new SkillActionCodec.Request(u32, List.copyOf(entries));
  }

  public static byte[] result(int resultIndex, List<Integer> entries, int inputResultIndex) {
    PacketWriter packetWriter =
        new PacketWriter()
            .u32((long) resultIndex)
            .u16(OpcodeHash.hash16("SkillHashes"))
            .u16(OpcodeHash.hash16("array"))
            .u32((long) entries.size());

    for (int number : entries) {
      packetWriter.u32(Integer.toUnsignedLong(number));
    }

    return packetWriter
        .u16(inputResultIndex)
        .u16(OpcodeHash.hash16("BlockExpiration"))
        .u16(OpcodeHash.hash16("Apple::DateTime"))
        .u64(RoleProtocolDefaults.micros(LocalDateTime.of(1900, 1, 1, 0, 0)))
        .toByteArray();
  }

  public static record Request(int tab, List<SkillActionCodec.Target> targets) {}

  public static record Target(int hash, int level, int overclock) {}
}
