// 【模块职责】只读查询声明与原应答契约。
// 【上游入口与下游输出】P4FeatureRouter 读取不泄露内部映射的编号副本。
// 【线程模型与不变量】静态不可变；只有初始化阶段创建编号数组。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持请求长度和应答包不变，并跑查询负例。
package org.jfzr.feature;

import java.util.Map;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RankingPersistenceService;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;

/**
 * Explicit query responses; does not alter scheduled frame omissions or infer unsupported shapes.
 */
final class P4ReadOnlyQueries {
  private record Shape(int length, int response) {}

  private static final Map<Integer, Shape> SHAPES =
      Map.ofEntries(
          Map.entry(0xa135, new Shape(-1, 0xcd04)),
          Map.entry(0x2f1a, new Shape(0, 0x8515)),
          Map.entry(0x7c2a, new Shape(1, 0xc2cc)),
          Map.entry(0xd84b, new Shape(0, 0xc6f4)),
          Map.entry(0xa6b6, new Shape(0, 0x07f6)),
          Map.entry(0x2427, new Shape(0, 0x5d87)),
          Map.entry(0x1803, new Shape(0, 0x54ef)),
          Map.entry(0xadd9, new Shape(4, 0x3fd1)),
          Map.entry(0xcea8, new Shape(0, 0x9f7a)),
          // Auto-sent by JFZR.exe RankSystem::VillageLoadEnd (@ 0x01a21520) on every village load:
          Map.entry(WorldBossQueries.INFO, new Shape(0, 0xd479)),
          Map.entry(WorldBossQueries.REWARD, new Shape(1, 0x9ed3)));

  private P4ReadOnlyQueries() {}

  static int[] verifiedOpcodes() {
    return SHAPES.keySet().stream().mapToInt(Integer::intValue).toArray();
  }

  static boolean handle(GameContext context, Session session, Packet packet) {
    if (!SHAPES.containsKey(packet.opcode()) || !context.database().solo().enabled()) {
      return false;
    }

    if (WearSync.selected(context, session)) {
      Packet response = response(context, session, packet);
      context.sendPacket(session, response);
    }
    return true;
  }

  private static Packet response(GameContext context, Session session, Packet packet) {
    var shape = SHAPES.get(packet.opcode());
    if (shape == null) {
      throw new IllegalArgumentException("No verified query contract");
    }

    if (packet.opcode() == 0xa135) {
      // Lang uses the native narrow string writer at +0x20.
      var input = new org.jfzr.protocol.PacketReader(NativeRequestEnvelope.payload(packet, 3, 36));
      int bytes = input.u16();
      if (bytes != input.remaining()) {
        throw new IllegalArgumentException("Invalid ranking language size");
      }

      byte[] language = input.bytes(bytes);
      if (language[bytes - 1] != 0
          || !new String(language, 0, bytes - 1, java.nio.charset.StandardCharsets.US_ASCII)
              .matches("[A-Za-z0-9_-]{0,32}")) {
        throw new IllegalArgumentException("Invalid ranking language");
      }
      var topRankers = RankingPersistenceService.queryWeeklyDpsTopRankerPair(context.database());
      return stringPair(
          shape.response(), "TopRankersName", topRankers.first(), topRankers.second());
    }
    byte[] payload = NativeRequestEnvelope.payload(packet, shape.length(), shape.length());
    if (packet.opcode() == WorldBossQueries.INFO) {
      return WorldBossQueries.info(context, session.characterId());
    }
    if (packet.opcode() == WorldBossQueries.REWARD) {
      int isSync = payload[0] & 255;
      if (isSync > 1) {
        throw new IllegalArgumentException("Invalid WorldBoss IsSync flag");
      }

      return WorldBossQueries.reward(context, session.characterId());
    }
    if (packet.opcode() == 0x2f1a) {
      // The pinned 0x8515 writer uses a pair<wstring,wstring>, not a vector;
      // stays empty until tournament finalist persistence is implemented.
      return emptyPair(shape.response(), "PrevFinalPlayerIds");
    }
    // 0xD84B -> 0xC6F4 stays absentState while native_structured_schema.xml marks
    // Apple::GuildExpeditionRankInfo as unsupported (native writer 01824600 not exported).
    var data = NativeStructuredCodec.absentState(shape.response());
    if (packet.opcode() == 0x7c2a) {
      int guildScope = payload[0] & 255;
      if (guildScope > 1) {
        throw new IllegalArgumentException("Invalid expedition scope");
      }

      data.put("IsGuildClearInfo", (long) guildScope);
    }
    return new Packet(shape.response(), NativeStructuredCodec.encode(shape.response(), data));
  }

  private static Packet emptyPair(int opcode, String field) {
    return stringPair(opcode, field, "", "");
  }

  private static Packet stringPair(int opcode, String field, String first, String second) {
    return new Packet(
        opcode,
        new org.jfzr.protocol.PacketWriter()
            .fieldTag(field)
            .fieldTag("pair")
            .bytes(org.jfzr.protocol.RoleListBuilder.wstr(first))
            .bytes(org.jfzr.protocol.RoleListBuilder.wstr(second))
            .toByteArray());
  }
}
