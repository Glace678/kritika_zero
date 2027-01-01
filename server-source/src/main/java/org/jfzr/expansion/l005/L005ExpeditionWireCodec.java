// 【模块职责】逐字节编解码远征通关信息 0xC2CC 与远征总榜 0xC6F4 原生结构化线格式。
// 【上游入口与下游输出】L005ExpeditionQueryHandler 调用本类生成与回读 S2C 负载。
// 【线程模型与不变量】纯无状态编解码；容器头与日期头严格对齐 native_structured_schema.xml 与 GuildExpeditionService。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更字段顺序或类型标签后运行 L005ExpeditionQueryAndPushTest。
package org.jfzr.expansion.l005;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.expansion.l005.L005ExpeditionQueryHandler.ClearInfoSnapshot;
import org.jfzr.expansion.l005.L005ExpeditionQueryHandler.ClearPlayerRow;
import org.jfzr.expansion.l005.L005ExpeditionQueryHandler.RankRow;
import org.jfzr.expansion.l005.L005ExpeditionQueryHandler.TopRankSnapshot;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildExpeditionService;

public final class L005ExpeditionWireCodec {
  /** 显式开关：默认关闭未从实机反编译验证的 ClearPlayers(017cb2d0)/TopRankList(01824600) 元素写入。 */
  public static final String EXPERIMENTAL_UNVERIFIED_SUBSTRUCTS_PROP =
      "jfzr.l005.experimentalUnverifiedSubstructs";

  static final int CLEAR_STAGE_IDS_TAG = OpcodeHash.hash16("ClearStageIds");
  static final int CLEAR_PLAYERS_TAG = OpcodeHash.hash16("ClearPlayers");
  static final int UPDATE_TIME_TAG = OpcodeHash.hash16("UpdateTime");
  static final int TOP_RANK_LIST_TAG = OpcodeHash.hash16("TopRankList");
  static final int LAST_UPDATED_TIME_TAG = OpcodeHash.hash16("LastUpdatedTime");
  static final int CLEAR_PLAYER_TYPE16 = OpcodeHash.hash16("Apple::GuildExpeditionClearPlayer");
  static final int RANK_INFO_TYPE16 = GuildExpeditionService.RANK_INFO_TYPE16;

  private static final int MAX_LIST_SIZE = 65535;

  private L005ExpeditionWireCodec() {}

  public static boolean isExperimentalSubstructsEnabled() {
    return Boolean.getBoolean(EXPERIMENTAL_UNVERIFIED_SUBSTRUCTS_PROP);
  }

  public static Packet encodeClearInfo(ClearInfoSnapshot snapshot) {
    return encodeClearInfo(snapshot, isExperimentalSubstructsEnabled());
  }

  public static Packet encodeClearInfo(
      ClearInfoSnapshot snapshot, boolean includeUnverifiedSubstructs) {
    PacketWriter w = new PacketWriter();
    w.u32(snapshot.result());
    writeStringList(w, CLEAR_STAGE_IDS_TAG, snapshot.clearStageIds());
    List<ClearPlayerRow> players =
        includeUnverifiedSubstructs ? snapshot.clearPlayers() : List.of();
    writeClearPlayers(w, players);
    w.u16(UPDATE_TIME_TAG).u16(P12BinaryWireCodec.DATETIME_TYPE_TAG).u64(snapshot.updateTimeMicros());
    w.u8(snapshot.guildClearInfo() ? 1 : 0);
    return new Packet(L005ExpeditionQueryHandler.OP_CLEAR_INFO_RES, w.toByteArray());
  }

  public static ClearInfoSnapshot decodeClearInfo(byte[] body) {
    PacketReader r = new PacketReader(body);
    long result = r.u32();
    List<String> stageIds = readStringList(r, CLEAR_STAGE_IDS_TAG);
    List<ClearPlayerRow> players = readClearPlayers(r);
    requireTagPair(r, UPDATE_TIME_TAG, P12BinaryWireCodec.DATETIME_TYPE_TAG, "UpdateTime");
    long updateTime = r.u64();
    int scopeFlag = r.u8();
    if (scopeFlag > 1 || r.remaining() != 0) {
      throw new IllegalArgumentException("Invalid 0xC2CC trailing state: scope=" + scopeFlag);
    }
    return new ClearInfoSnapshot(result, stageIds, players, updateTime, scopeFlag == 1);
  }

  public static Packet encodeTopRankList(TopRankSnapshot snapshot) {
    return encodeTopRankList(snapshot, isExperimentalSubstructsEnabled());
  }

  public static Packet encodeTopRankList(
      TopRankSnapshot snapshot, boolean includeUnverifiedSubstructs) {
    PacketWriter w = new PacketWriter();
    w.u32(snapshot.result());
    List<RankRow> rows =
        includeUnverifiedSubstructs ? snapshot.topRankList() : List.of();
    w.u16(TOP_RANK_LIST_TAG).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(rows.size());
    for (int i = 0; i < rows.size(); i++) {
      w.u16(P12BinaryWireCodec.itemTag16(i)).u16(RANK_INFO_TYPE16);
      writeRankRow(w, rows.get(i));
    }
    w.u16(LAST_UPDATED_TIME_TAG)
        .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
        .u64(snapshot.lastUpdatedTimeMicros());
    return new Packet(L005ExpeditionQueryHandler.OP_TOP_RANK_LIST_RES, w.toByteArray());
  }

  public static TopRankSnapshot decodeTopRankList(byte[] body) {
    PacketReader r = new PacketReader(body);
    long result = r.u32();
    requireTagPair(r, TOP_RANK_LIST_TAG, P12BinaryWireCodec.ARRAY_TYPE_TAG, "TopRankList");
    int count = readCount(r);
    List<RankRow> rows = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      requireTagPair(r, P12BinaryWireCodec.itemTag16(i), RANK_INFO_TYPE16, "TopRankList[" + i + "]");
      rows.add(readRankRow(r));
    }
    requireTagPair(r, LAST_UPDATED_TIME_TAG, P12BinaryWireCodec.DATETIME_TYPE_TAG, "LastUpdatedTime");
    long lastUpdated = r.u64();
    if (r.remaining() != 0) {
      throw new IllegalArgumentException("Unread bytes in 0xC6F4: " + r.remaining());
    }
    return new TopRankSnapshot(result, List.copyOf(rows), lastUpdated);
  }

  private static void writeStringList(PacketWriter w, int fieldTag, List<String> items) {
    w.u16(fieldTag).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(items.size());
    for (String item : items) {
      w.bytes(RoleListBuilder.wstr(item == null ? "" : item));
    }
  }

  private static List<String> readStringList(PacketReader r, int fieldTag) {
    requireTagPair(r, fieldTag, P12BinaryWireCodec.ARRAY_TYPE_TAG, "ClearStageIds");
    int count = readCount(r);
    List<String> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      out.add(readWstr(r));
    }
    return List.copyOf(out);
  }

  private static void writeClearPlayers(PacketWriter w, List<ClearPlayerRow> players) {
    w.u16(CLEAR_PLAYERS_TAG).u16(P12BinaryWireCodec.ARRAY_TYPE_TAG).u32(players.size());
    for (int i = 0; i < players.size(); i++) {
      ClearPlayerRow row = players.get(i);
      w.u16(P12BinaryWireCodec.itemTag16(i)).u16(CLEAR_PLAYER_TYPE16);
      w.u64(row.characterId());
      w.bytes(RoleListBuilder.wstr(row.playerName() == null ? "" : row.playerName()));
      w.u32(row.clearPoint());
      w.u64(row.damageDealt());
    }
  }

  private static List<ClearPlayerRow> readClearPlayers(PacketReader r) {
    requireTagPair(r, CLEAR_PLAYERS_TAG, P12BinaryWireCodec.ARRAY_TYPE_TAG, "ClearPlayers");
    int count = readCount(r);
    List<ClearPlayerRow> out = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      requireTagPair(r, P12BinaryWireCodec.itemTag16(i), CLEAR_PLAYER_TYPE16, "ClearPlayers[" + i + "]");
      out.add(new ClearPlayerRow(r.u64(), readWstr(r), r.u32(), r.u64()));
    }
    return List.copyOf(out);
  }

  private static void writeRankRow(PacketWriter w, RankRow row) {
    w.u32(row.rankNumber())
        .u64(row.oidGuild())
        .bytes(RoleListBuilder.wstr(row.guildId() == null ? "" : row.guildId()))
        .u32(row.guildLevel())
        .u64(row.masterOid())
        .bytes(RoleListBuilder.wstr(row.masterPlayerId() == null ? "" : row.masterPlayerId()))
        .u32(row.joinMemberCount())
        .u32(row.clearPoint())
        .u32(row.clearTimeSec());
  }

  private static RankRow readRankRow(PacketReader r) {
    return new RankRow(
        r.u32(),
        r.u64(),
        readWstr(r),
        r.u32(),
        r.u64(),
        readWstr(r),
        r.u32(),
        r.u32(),
        r.u32());
  }

  private static void requireTagPair(PacketReader r, int expectedFieldTag, int expectedTypeTag, String label) {
    int actualField = r.u16();
    int actualType = r.u16();
    if (actualField != expectedFieldTag || actualType != expectedTypeTag) {
      throw new IllegalArgumentException(
          "Tag mismatch for " + label + ": got (" + actualField + "," + actualType + ")");
    }
  }

  private static int readCount(PacketReader r) {
    long count = r.u32();
    if (count > MAX_LIST_SIZE) {
      throw new IllegalArgumentException("List size out of bounds: " + count);
    }
    return (int) count;
  }

  private static String readWstr(PacketReader r) {
    int codeUnits = r.u16();
    if (codeUnits < 1) {
      throw new IllegalArgumentException("Missing NUL terminator in wstring");
    }
    byte[] raw = r.bytes(codeUnits * 2);
    if (raw[raw.length - 2] != 0 || raw[raw.length - 1] != 0) {
      throw new IllegalArgumentException("Unterminated wstring");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }
}
