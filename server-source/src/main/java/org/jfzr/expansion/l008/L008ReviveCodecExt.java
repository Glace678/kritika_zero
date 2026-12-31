// 【模块职责】扩展 0x4B14 复活成功回包编码以写入真实 BlockExpiration，并提供团灭通知帧编码。
// 【上游入口与下游输出】L008RaidReviveCoordinator 调用编码 0x4B14 与 S2C_RAID_FAIL，保持与原生线格式一致。
// 【线程模型与不变量】无状态纯编解码器；字段顺序严格对齐 ReviveCodec.success，绝不写入负时间戳。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动字节布局前对照 ReviveCodec.success 并运行 L008ReviveQuotaTest。

package org.jfzr.expansion.l008;

import java.util.Map;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.RaidInstanceService;

/**
 * Wire-compatible extension for {@code 0x4B14} revive success replies with authoritative
 * {@code BlockExpiration} timestamps, plus {@code S2C_RAID_FAIL} wipe frame encoding.
 */
public final class L008ReviveCodecExt {
  private static final int BLOCK_EXPIRATION_TAG = OpcodeHash.hash16("BlockExpiration");
  private static final int BLOCK_EXPIRATION_TYPE = 30425;

  private L008ReviveCodecExt() {}

  public static byte[] successWithBlockExpiration(
      String target, String user, int remaining, long blockExpirationEpochMs) {
    if (target == null || user == null || remaining < 0 || blockExpirationEpochMs < 0L) {
      throw new IllegalArgumentException("invalid successful revive state");
    }
    return new PacketWriter()
        .u32(0)
        .bytes(RoleListBuilder.wstr(target))
        .f32(0)
        .bytes(RoleListBuilder.wstr(user))
        .u32(remaining)
        .fieldTag("BlockExpiration")
        .u16(BLOCK_EXPIRATION_TYPE)
        .u64(blockExpirationEpochMs)
        .toByteArray();
  }

  /** Parses the {@code BlockExpiration} u64 timestamp from a {@code 0x4B14} success payload. */
  public static long readBlockExpiration(byte[] payload) {
    if (payload == null || payload.length < 24) {
      throw new IllegalArgumentException("0x4B14 payload too short");
    }
    PacketReader reader = new PacketReader(payload);
    reader.u32();
    skipWideString(reader);
    reader.bytes(4);
    skipWideString(reader);
    reader.u32();
    int tag = reader.u16();
    int type = reader.u16();
    if (tag != BLOCK_EXPIRATION_TAG || type != BLOCK_EXPIRATION_TYPE) {
      throw new IllegalArgumentException(
          "Unexpected BlockExpiration header: tag=" + tag + ", type=" + type);
    }
    return reader.u64();
  }

  public static Packet encodeRaidFailPacket() {
    return P12BinaryWireCodec.encodeS2c(
        RaidInstanceService.S2C_RAID_FAIL, Map.of("IsSuccess", true));
  }

  private static void skipWideString(PacketReader reader) {
    int charCount = reader.u16();
    if (charCount < 1 || reader.remaining() < charCount * 2) {
      throw new IllegalArgumentException("Invalid UTF-16LE wide string in 0x4B14 payload");
    }
    reader.bytes(charCount * 2);
  }
}
