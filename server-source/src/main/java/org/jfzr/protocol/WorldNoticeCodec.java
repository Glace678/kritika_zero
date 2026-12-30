/* 【模块职责】编解码全服通知中的类型、角色、物品名称列表和序号。
 * 【上游入口与下游输出】当前未见生产发器；编解码使用 LoginProtocolCodec 的字符串表示。
 * 【线程模型与不变量】只处理消息包体，不广播或发放通知中的物品，类型限无符号 32 位。
 * 【安全修改指南（供人类与轻量 AI 阅读）】重新接线前核对实际 opcode 与接收链，先跑 Phase4LocalChecks。
 */

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class WorldNoticeCodec {
  private WorldNoticeCodec() {}

  public static byte[] encode(WorldNoticeCodec.Notice inputNotice) {
    if (inputNotice.type() >= 0L && inputNotice.type() <= 4294967295L) {
      PacketWriter packetWriter = new PacketWriter().u32(inputNotice.type());
      LoginProtocolCodec.wide(packetWriter, inputNotice.playerId());
      packetWriter.u32((long) inputNotice.level());
      LoginProtocolCodec.wide(packetWriter, inputNotice.targetItemName());
      LoginProtocolCodec.strings(packetWriter, "ResultItemNames", inputNotice.resultItemNames());
      return packetWriter
          .u64(inputNotice.linkItemRdbSerial())
          .u32((long) inputNotice.gold())
          .toByteArray();
    } else {
      throw new IllegalArgumentException("notice type");
    }
  }

  public static WorldNoticeCodec.Notice decode(byte[] payload) {
    PacketReader reader = new PacketReader(payload);
    try {
      long type = reader.u32();
      String player = wide(reader);
      int level = (int) reader.u32();
      String item = wide(reader);
      if (reader.u16() != OpcodeHash.hash16("ResultItemNames")
          || reader.u16() != OpcodeHash.hash16("array")) {
        throw new IllegalArgumentException("notice array tags");
      }
      long count = reader.u32();
      if (count > reader.remaining() / 4) {
        throw new IllegalArgumentException("notice array size");
      }
      var entries = new ArrayList<String>();
      for (int index = 0; index < count; index++) {
        entries.add(wide(reader));
      }
      long serial = reader.u64();
      int gold = (int) reader.u32();
      if (reader.remaining() != 0) {
        throw new IllegalArgumentException("unread notice bytes");
      }
      return new WorldNoticeCodec.Notice(type, player, level, item, entries, serial, gold);
    } catch (IndexOutOfBoundsException failure) {
      throw new IllegalArgumentException("truncated notice", failure);
    }
  }

  private static String wide(PacketReader reader) {
    int units = reader.u16();
    if (units < 1 || units * 2 > reader.remaining()) {
      throw new IllegalArgumentException("notice string length");
    }
    byte[] bytes = reader.bytes(units * 2);
    if (bytes[bytes.length - 1] != 0 || bytes[bytes.length - 2] != 0) {
      throw new IllegalArgumentException("notice string terminator");
    }
    String text = new String(bytes, 0, bytes.length - 2, StandardCharsets.UTF_16LE);
    if (text.indexOf(0) >= 0) {
      throw new IllegalArgumentException("notice embedded NUL");
    }
    return text;
  }

  public static record Notice(
      long type,
      String playerId,
      int level,
      String targetItemName,
      List<String> resultItemNames,
      long linkItemRdbSerial,
      int gold) {
    public Notice(
        long type,
        String playerId,
        int level,
        String targetItemName,
        List<String> resultItemNames,
        long linkItemRdbSerial,
        int gold) {
      resultItemNames = List.copyOf(resultItemNames);
      this.type = type;
      this.playerId = playerId;
      this.level = level;
      this.targetItemName = targetItemName;
      this.resultItemNames = resultItemNames;
      this.linkItemRdbSerial = linkItemRdbSerial;
      this.gold = gold;
    }
  }
}
