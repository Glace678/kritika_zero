/*
 * 【模块职责】编解码全服通知中的类型、角色、物品名称列表和序号。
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
    PacketReader packetReader = new PacketReader(payload);

    try {
      long u32 = packetReader.u32();
      String currentWide = wide(packetReader);
      int currentU32 = (int) packetReader.u32();
      String localWide = wide(packetReader);
      if (packetReader.u16() == OpcodeHash.hash16("ResultItemNames")
          && packetReader.u16() == OpcodeHash.hash16("array")) {
        long localU32 = packetReader.u32();
        if (localU32 > (long) (packetReader.remaining() / 4)) {
          throw new IllegalArgumentException("notice array size");
        } else {
          ArrayList entries = new ArrayList();

          for (int index = 0; (long) index < localU32; index++) {
            entries.add(wide(packetReader));
          }

          long u64 = packetReader.u64();
          int u322 = (int) packetReader.u32();
          if (packetReader.remaining() != 0) {
            throw new IllegalArgumentException("unread notice bytes");
          } else {
            return new WorldNoticeCodec.Notice(
                u32, currentWide, currentU32, localWide, entries, u64, u322);
          }
        }
      } else {
        throw new IllegalArgumentException("notice array tags");
      }
    } catch (IndexOutOfBoundsException indexOutOfBoundsException) {
      throw new IllegalArgumentException("truncated notice", indexOutOfBoundsException);
    }
  }

  private static String wide(PacketReader packetReader) {
    int u16 = packetReader.u16();
    if (u16 >= 1 && u16 * 2 <= packetReader.remaining()) {
      byte[] currentBytes = packetReader.bytes(u16 * 2);
      if (currentBytes[currentBytes.length - 1] == 0
          && currentBytes[currentBytes.length - 2] == 0) {
        String text =
            new String(currentBytes, 0, currentBytes.length - 2, StandardCharsets.UTF_16LE);
        if (text.indexOf(0) >= 0) {
          throw new IllegalArgumentException("notice embedded NUL");
        } else {
          return text;
        }
      } else {
        throw new IllegalArgumentException("notice string terminator");
      }
    } else {
      throw new IllegalArgumentException("notice string length");
    }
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
