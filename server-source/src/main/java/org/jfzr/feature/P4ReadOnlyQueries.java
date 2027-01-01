// 【模块职责】只读查询声明与原应答契约。
// 【上游入口与下游输出】P4FeatureRouter 读取不泄露内部映射的编号副本。
// 【线程模型与不变量】静态不可变；只有初始化阶段创建编号数组。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持请求长度和应答包不变，并跑查询负例。
package org.jfzr.feature;

import java.util.List;
import java.util.Map;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;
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
      return weeklyDpsTopRankers(context, packet, shape.response());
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
      var finalists = RankingPersistenceService.queryPvpTournamentFinalPlayerPair(context.database());
      return stringPair(
          shape.response(), "PrevFinalPlayerIds", finalists.first(), finalists.second());
    }
    if (packet.opcode() == 0xd84b) {
      var entries = RankingPersistenceService.queryGuildExpeditionTopRankList(context.database());
      return expeditionTopRankList(shape.response(), entries);
    }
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

  private static Packet weeklyDpsTopRankers(
      GameContext context, Packet packet, int responseOpcode) {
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
    return stringPair(responseOpcode, "TopRankersName", topRankers.first(), topRankers.second());
  }

  private static Packet expeditionTopRankList(
      int opcode, List<RankingPersistenceService.GuildExpeditionTopRankEntry> entries) {
    PacketWriter writer = new PacketWriter();
    writer.u32(0L);
    writer.fieldTag("TopRankList").u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(entries.size());
    long latestUpdatedAtMs = 0L;
    for (int i = 0; i < entries.size(); i++) {
      var entry = entries.get(i);
      String guildName = entry.guildName() == null ? "" : entry.guildName();
      String masterName = entry.masterPlayerName() == null ? "" : entry.masterPlayerName();
      writer.u16(P12BinaryWireCodec.itemTag16(i)).u16(GuildExpeditionService.RANK_INFO_TYPE16);
      writer
          .u32(entry.rank())
          .u64(entry.guildId())
          .bytes(RoleListBuilder.wstr(guildName))
          .u32(entry.guildLevel())
          .u64(entry.masterCharacterId())
          .bytes(RoleListBuilder.wstr(masterName))
          .u32(entry.joinMemberCount())
          .u32(entry.clearPoint())
          .u32(entry.clearTimeSec());
      latestUpdatedAtMs = Math.max(latestUpdatedAtMs, entry.updatedAtMs());
    }
    writer
        .fieldTag("LastUpdatedTime")
        .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
        .u64(SoloGuildProgress.toAppleMicros(latestUpdatedAtMs));
    return new Packet(opcode, writer.toByteArray());
  }

  private static Packet stringPair(int opcode, String field, String first, String second) {
    return new Packet(
        opcode,
        new PacketWriter()
            .fieldTag(field)
            .fieldTag("pair")
            .bytes(RoleListBuilder.wstr(first))
            .bytes(RoleListBuilder.wstr(second))
            .toByteArray());
  }
}
