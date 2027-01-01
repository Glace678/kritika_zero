// 【模块职责】提供公会技能请求的 3 字节客户端包尾双兼容宽字符串解码及 0x6CCE/0x7E87 下行编码。
// 【上游入口与下游输出】由 L005GuildSkillDispatcher 消费 C2S 请求体并产出 S2C Packet，不写数据库。
// 【线程模型与不变量】无状态纯函数编解码器；UTF-16LE 宽串必须以 NUL 结尾且无内嵌 NUL，裸流与 3 字节尾双兼容。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改编解码后运行 L005GuildSkillWireAndConcurrencyTest 与 GuildSkillAndRenameRegression。

package org.jfzr.expansion.l005;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

/**
 * Dual-compatible wire codec for guild skill C2S requests (with or without the 3-byte client
 * sequence tail) and native S2C push packets {@code 0x6CCE} ({@code ChangeGuildSkillInfo}) and
 * {@code 0x7E87} ({@code GuildSkillPointUseFailed}).
 */
public final class L005GuildSkillCodec {
  public static final int CLIENT_TAIL_BYTES = 3;
  public static final int MAX_WIDE_ARGS = 2;
  public static final int OP_CHANGE_GUILD_SKILL_INFO = 0x6CCE;
  public static final int OP_GUILD_SKILL_POINT_USE_FAILED = 0x7E87;

  private L005GuildSkillCodec() {}

  /**
   * Decodes 0, 1, or 2 UTF-16LE NUL-terminated wide string arguments from a guild skill request.
   *
   * <p>Tries exact full-length decoding first to preserve backward compatibility with raw streams
   * without a client tail; if exact decoding does not consume the full buffer and at least 3 bytes
   * are present, strips the trailing 3-byte client sequence tail and retries exact decoding.
   *
   * @return immutable list of decoded arguments, or {@code null} if malformed.
   */
  public static List<String> decodeWideArgsWithTail(byte[] body) {
    if (body == null || body.length == 0) {
      return List.of();
    }
    List<String> fullDecoded = decodeExact(body, body.length);
    if (fullDecoded != null) {
      return fullDecoded;
    }
    if (body.length < CLIENT_TAIL_BYTES) {
      return null;
    }
    return decodeExact(body, body.length - CLIENT_TAIL_BYTES);
  }

  /**
   * Encodes S2C {@code 0x6CCE} ({@code Apple::Protocol::FromServer::GuildSystem::ChangeGuildSkillInfo}):
   * {@code GuildId|wstring; SkillId|wstring; SkillLevel|u32}.
   */
  public static Packet encodeChangeGuildSkillInfo(String guildId, String skillId, int skillLevel) {
    if (skillLevel < 0) {
      throw new IllegalArgumentException("skillLevel must be non-negative: " + skillLevel);
    }
    String safeGuildId = guildId == null ? "" : guildId;
    String safeSkillId = skillId == null ? "" : skillId;
    PacketWriter writer = new PacketWriter();
    writer.bytes(RoleListBuilder.wstr(safeGuildId));
    writer.bytes(RoleListBuilder.wstr(safeSkillId));
    writer.u32(Integer.toUnsignedLong(skillLevel));
    return new Packet(OP_CHANGE_GUILD_SKILL_INFO, writer.toByteArray());
  }

  /**
   * Encodes S2C {@code 0x7E87} ({@code Apple::Protocol::FromServer::GuildSystem::GuildSkillPointUseFailed}):
   * {@code Result|i32}.
   */
  public static Packet encodeSkillPointUseFailed(int result) {
    PacketWriter writer = new PacketWriter();
    writer.u32(Integer.toUnsignedLong(result));
    return new Packet(OP_GUILD_SKILL_POINT_USE_FAILED, writer.toByteArray());
  }

  private static List<String> decodeExact(byte[] body, int limit) {
    if (limit == 0) {
      return List.of();
    }
    List<String> out = new ArrayList<>(MAX_WIDE_ARGS);
    int pos = 0;
    while (pos < limit && out.size() < MAX_WIDE_ARGS) {
      if (pos + 4 > limit) {
        return null;
      }
      int units = (body[pos] & 0xFF) | ((body[pos + 1] & 0xFF) << 8);
      int end = pos + 2 + units * 2;
      if (units < 1 || end > limit || body[end - 2] != 0 || body[end - 1] != 0) {
        return null;
      }
      String text = new String(body, pos + 2, (units - 1) * 2, StandardCharsets.UTF_16LE);
      if (text.indexOf('\0') >= 0) {
        return null;
      }
      out.add(text);
      pos = end;
    }
    if (pos != limit) {
      return null;
    }
    return List.copyOf(out);
  }
}
