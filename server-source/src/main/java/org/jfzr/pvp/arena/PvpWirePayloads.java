// 【模块职责】编解码 PVP ScoreBoard、PvpRankListResult 容器数组及 ScoreChanged (0xE131) 推送包。
// 【上游入口与下游输出】PvpPacketHandler 与 PvpMatchService 组装原版协议容器载荷，回归测试复用解码校验。
// 【线程模型与不变量】纯无状态编解码；空列表返回空容器，绝不伪造占位玩家或榜单行。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更字段顺序后同步运行 PvpScoringLedgerRegression、LobbyCheck 与 PvpRatingClampRegression。
package org.jfzr.pvp.arena;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.PvpMatchService.PvpRankRow;
import org.jfzr.pvp.arena.PvpScoreBoardQueries.ScoreBoardEntry;

public final class PvpWirePayloads {
  public static final int OP_S2C_ALL_COUNTDOWN_END = 0x24C5;
  public static final int OP_S2C_SCORE_CHANGED = 0xE131;
  public static final int SCORE_BOARD_PLAYER_TYPE16 = OpcodeHash.hash16("PvpScoreBoardPlayerInfo");
  public static final int PVP_RANK_INFO_TYPE16 = OpcodeHash.hash16("PvpRankInfo");
  public static final int PVP_RECORD_INFO_TYPE16 = OpcodeHash.hash16("Apple::PvpRecordInfo");

  public record PvpModeRecord(int modeKey, int wins, int losses) {}

  public static int modeKeyFor(String mode) {
    if (mode == null || mode.isBlank()) {
      return 0;
    }
    String normalized = mode.trim().toUpperCase(Locale.ROOT);
    return switch (normalized) {
      case "RANKED", "ALL", "OVERALL" -> 0;
      case "1V1", "RANKED_1V1" -> 1;
      case "DEATHMATCH", "FREE_FOR_ALL", "FFA" -> 2;
      case "TEAM", "3V3", "RANKED_TEAM" -> 3;
      case "PARTY", "2V2" -> 4;
      case "TOURNAMENT_PRELIM" -> 5;
      case "TOURNAMENT_FINALS" -> 6;
      default -> 0x10000 | (OpcodeHash.hash16(normalized) & 0xFFFF);
    };
  }

  private PvpWirePayloads() {}

  public static Packet encodeAllCountdownEnd() {
    return P12BinaryWireCodec.encodeS2c(OP_S2C_ALL_COUNTDOWN_END, Map.of());
  }

  public static Packet encodeScoreChanged(int redTeamScore, int blueTeamScore) {
    return P12BinaryWireCodec.encodeS2c(
        OP_S2C_SCORE_CHANGED,
        Map.of(
            "RedTeamScore", Math.max(0L, (long) redTeamScore),
            "BlueTeamScore", Math.max(0L, (long) blueTeamScore)));
  }

  public static ContainerPayload encodeScoreBoardPlayers(List<ScoreBoardEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), SCORE_BOARD_PLAYER_TYPE16);
    }
    List<byte[]> items = new ArrayList<>(entries.size());
    for (ScoreBoardEntry entry : entries) {
      items.add(encodeScoreBoardEntry(entry));
    }
    return ContainerPayload.arrayOf(items, SCORE_BOARD_PLAYER_TYPE16);
  }

  public static ContainerPayload encodeRankList(List<PvpRankRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), PVP_RANK_INFO_TYPE16);
    }
    List<byte[]> items = new ArrayList<>(rows.size());
    for (PvpRankRow row : rows) {
      items.add(encodeRankRow(row));
    }
    return ContainerPayload.arrayOf(items, PVP_RANK_INFO_TYPE16);
  }

  public static ContainerPayload encodeRecordInfos(List<PvpModeRecord> records) {
    if (records == null || records.isEmpty()) {
      return ContainerPayload.mapOf(List.of(), 0, PVP_RECORD_INFO_TYPE16);
    }
    LinkedHashMap<Integer, PvpModeRecord> aggregated = new LinkedHashMap<>();
    for (PvpModeRecord record : records) {
      if (record == null) {
        continue;
      }
      int wins = Math.max(0, record.wins());
      int losses = Math.max(0, record.losses());
      aggregated.merge(
          record.modeKey(),
          new PvpModeRecord(record.modeKey(), wins, losses),
          (a, b) -> new PvpModeRecord(
              a.modeKey(),
              (int) Math.min(Integer.MAX_VALUE, (long) a.wins() + b.wins()),
              (int) Math.min(Integer.MAX_VALUE, (long) a.losses() + b.losses())));
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(aggregated.size());
    for (PvpModeRecord record : aggregated.values()) {
      byte[] key = new PacketWriter().u32(Integer.toUnsignedLong(record.modeKey())).toByteArray();
      byte[] value = new PacketWriter()
          .u32(record.wins())
          .u32(record.losses())
          .toByteArray();
      entries.add(Map.entry(key, value));
    }
    return ContainerPayload.mapOf(entries, 0, PVP_RECORD_INFO_TYPE16);
  }

  public static List<ScoreBoardEntry> decodeScoreBoardReply(byte[] body) {
    PacketReader reader = new PacketReader(body);
    expectHeader(reader, 5364, P12BinaryWireCodec.ARRAY_TYPE_TAG, "ScoreBoard.Players");
    int count = (int) reader.u32();
    List<ScoreBoardEntry> result = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      expectHeader(reader, P12BinaryWireCodec.itemTag16(i), SCORE_BOARD_PLAYER_TYPE16,
          "ScoreBoard.Players[" + i + "]");
      result.add(readScoreBoardEntry(reader));
    }
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread ScoreBoard bytes: " + reader.remaining());
    }
    return List.copyOf(result);
  }

  public static Map<String, Object> decodeRankListReply(byte[] body) {
    PacketReader reader = new PacketReader(body);
    LinkedHashMap<String, Object> out = new LinkedHashMap<>();
    out.put("Result", reader.u32());
    out.put("TopRankList", readRankArray(reader, 21731, "TopRankList"));
    out.put("MyRankList", readRankArray(reader, 15353, "MyRankList"));
    out.put("ListCount", reader.u32());
    out.put("PvpRecordInfos", readRecordMap(reader, 53545));
    expectHeader(reader, 22172, 21432, "PvpGradeInfo");
    out.put("PvpGradeNumber", reader.u32());
    out.put("BattlePoint", reader.u32());
    out.put("BattlePointOnline", reader.u32());
    expectHeader(reader, 18285, P12BinaryWireCodec.DATETIME_TYPE_TAG, "PvpRankUpdataTime");
    out.put("PvpRankUpdataTime", reader.u64());
    if (reader.remaining() != 0) {
      throw new IllegalArgumentException("Unread PvpRankListResult bytes: " + reader.remaining());
    }
    return Map.copyOf(out);
  }

  private static byte[] encodeScoreBoardEntry(ScoreBoardEntry entry) {
    return new PacketWriter()
        .u32(Math.max(0, entry.characterId()))
        .bytes(RoleListBuilder.wstr(entry.playerName() == null ? "" : entry.playerName()))
        .u32(Math.max(0, entry.team()))
        .u32(Math.max(0, entry.slotIndex()))
        .u32(Math.max(0, entry.kills()))
        .u32(Math.max(0, entry.deaths()))
        .u32(Math.max(0, entry.assists()))
        .u32(Math.max(0, entry.currentStreak()))
        .u32(Math.max(0, entry.maxStreak()))
        .u64(Math.max(0L, entry.damageDealt()))
        .u32(Math.max(0, entry.roundWins()))
        .u32(Math.max(0, entry.score()))
        .u32(Math.max(0, entry.reviveCount()))
        .u8(entry.dead() ? 1 : 0)
        .toByteArray();
  }

  private static ScoreBoardEntry readScoreBoardEntry(PacketReader reader) {
    int characterId = (int) reader.u32();
    String playerName = readWideString(reader);
    int team = (int) reader.u32();
    int slotIndex = (int) reader.u32();
    int kills = (int) reader.u32();
    int deaths = (int) reader.u32();
    int assists = (int) reader.u32();
    int currentStreak = (int) reader.u32();
    int maxStreak = (int) reader.u32();
    long damageDealt = reader.u64();
    int roundWins = (int) reader.u32();
    int score = (int) reader.u32();
    int reviveCount = (int) reader.u32();
    boolean dead = reader.u8() != 0;
    return new ScoreBoardEntry(characterId, playerName, team, slotIndex, kills, deaths,
        assists, currentStreak, maxStreak, damageDealt, roundWins, score, reviveCount, dead);
  }

  private static byte[] encodeRankRow(PvpRankRow row) {
    return new PacketWriter()
        .u32(Math.max(0, row.rank()))
        .u64(Math.max(0L, (long) row.characterId()))
        .bytes(RoleListBuilder.wstr(row.playerName() == null ? "" : row.playerName()))
        .u32(Math.max(0, row.rating()))
        .u32(Math.max(0, row.wins()))
        .u32(Math.max(0, row.losses()))
        .u32(Math.max(0, row.draws()))
        .u32(Math.max(0, row.streak()))
        .u32(Math.max(0, row.gradeNumber()))
        .bytes(RoleListBuilder.wstr(row.tier() == null ? "" : row.tier()))
        .toByteArray();
  }

  private static List<PvpRankRow> readRankArray(PacketReader reader, int fieldTag, String label) {
    expectHeader(reader, fieldTag, P12BinaryWireCodec.ARRAY_TYPE_TAG, label);
    int count = (int) reader.u32();
    List<PvpRankRow> rows = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      expectHeader(reader, P12BinaryWireCodec.itemTag16(i), PVP_RANK_INFO_TYPE16,
          label + "[" + i + "]");
      int rank = (int) reader.u32();
      int characterId = (int) reader.u64();
      String playerName = readWideString(reader);
      int rating = (int) reader.u32();
      int wins = (int) reader.u32();
      int losses = (int) reader.u32();
      int draws = (int) reader.u32();
      int streak = (int) reader.u32();
      int gradeNumber = (int) reader.u32();
      String tier = readWideString(reader);
      rows.add(new PvpRankRow(rank, characterId, playerName, rating,
          wins, losses, draws, streak, tier, gradeNumber));
    }
    return List.copyOf(rows);
  }

  private static Map<Integer, PvpModeRecord> readRecordMap(PacketReader reader, int fieldTag) {
    expectHeader(reader, fieldTag, P12BinaryWireCodec.MAP_TYPE_TAG, "PvpRecordInfos");
    int count = (int) reader.u32();
    LinkedHashMap<Integer, PvpModeRecord> records = new LinkedHashMap<>(count);
    for (int i = 0; i < count; i++) {
      int modeKey = (int) reader.u32();
      expectHeader(reader, P12BinaryWireCodec.mapValueTag16(i), PVP_RECORD_INFO_TYPE16,
          "PvpRecordInfos[" + i + "]");
      int wins = (int) reader.u32();
      int losses = (int) reader.u32();
      records.put(modeKey, new PvpModeRecord(modeKey, wins, losses));
    }
    return Map.copyOf(records);
  }

  private static void expectHeader(
      PacketReader reader, int expectedTag, int expectedType, String label) {
    int actualTag = reader.u16();
    int actualType = reader.u16();
    if (actualTag != expectedTag || actualType != expectedType) {
      throw new IllegalArgumentException(label + " header mismatch: tag=" + actualTag
          + " type=" + actualType);
    }
  }

  private static String readWideString(PacketReader reader) {
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits * 2 > reader.remaining()) {
      throw new IllegalArgumentException("Invalid wide string length: " + codeUnits);
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      throw new IllegalArgumentException("Unterminated wide string");
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }
}
