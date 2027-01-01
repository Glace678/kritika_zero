// 【模块职责】编解码公会竞赛与通关榜九条协议的请求体及 ContainerPayload 容器字段。
// 【上游入口与下游输出】GuildCompetitionService 传入持久化记录，输出给 P12BinaryWireCodec 编码回包。
// 【线程模型与不变量】无状态纯函数；所有输入字节解析严格检查边界，防止畸形包越界或溢出。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整元素布局或类型标签后同步核对 GuildCompetitionAndRankRegression 解码断言。
package org.jfzr.pvp;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.GuildCompetitionStore.CompRound;
import org.jfzr.pvp.GuildRankStore.MemberWarRankRow;
import org.jfzr.pvp.GuildRankStore.StageClearRankRow;

public final class GuildCompetitionWire {
  public static final int TYPE_COMP_ROUND_INFO =
      OpcodeHash.hash16("Apple::Guild::CompetitionRoundInfo");
  public static final int TYPE_COMP_RECORD_INFO =
      OpcodeHash.hash16("Apple::Guild::CompetitionRecordInfo");
  public static final int TYPE_COMP_HISTORY =
      OpcodeHash.hash16("Apple::Guild::CompetitionHistory");
  public static final int TYPE_STAGE_CLEAR_RANK_TOP =
      OpcodeHash.hash16("Apple::Guild::StageClearRankTop");
  public static final int TYPE_STAGE_CLEAR_RANK_INFO =
      OpcodeHash.hash16("Apple::Guild::StageClearRankInfo");
  public static final int S2C_MEMBER_INFO_CHANGED_BULK_INT = 0xC267;
  public static final int S2C_COMP_BANNED_SKILL_LIST = 43322;
  public static final int S2C_START_GUILD_TIME_RECORD = 57948;
  public static final int S2C_START_STAGE_FAILED = 1293;
  public static final int CHANGE_WEEKLY_CONTRIBUTION_WAR_POINT = 1;
  public static final long MAX_U32 = 0xFFFF_FFFFL;

  private static final int MAX_BAN_SKILLS = 16;
  private static final int MAX_TEXT_CODE_UNITS = 128;

  private record AggregatedRound(
      int roundNo, String stageId, long clearTimeMs, int myScore,
      int opponentScore, int resultCode) {}

  private GuildCompetitionWire() {}

  public record StartStageRequest(int roundNo, String stageId) {}

  public record StageRankFilter(int stageHash, String stageId) {}

  public static List<String> parseBanSkillList(byte[] body) {
    if (body == null || body.length < 2) {
      return List.of();
    }
    PacketReader reader = new PacketReader(body);
    if (reader.remaining() >= 8) {
      int maybeTag = reader.u16();
      int maybeType = reader.u16();
      if (maybeType == P12BinaryWireCodec.ARRAY_TYPE_TAG && maybeTag >= 0) {
        return readSkillSequence(reader);
      }
      reader = new PacketReader(body);
    }
    if (reader.remaining() >= 4) {
      long count = reader.u32();
      if (count >= 1L && count <= MAX_BAN_SKILLS) {
        List<String> parsed = readBoundedSkills(reader, (int) count);
        if (!parsed.isEmpty()) {
          return parsed;
        }
      }
    }
    String single = tryReadWideString(new PacketReader(body));
    return single != null && !single.isBlank() ? List.of(single) : List.of();
  }

  private static List<String> readSkillSequence(PacketReader reader) {
    if (reader.remaining() < 4) {
      return List.of();
    }
    long count = reader.u32();
    if (count <= 0L || count > MAX_BAN_SKILLS) {
      return List.of();
    }
    return readBoundedSkills(reader, (int) count);
  }

  private static List<String> readBoundedSkills(PacketReader reader, int count) {
    List<String> skills = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      String text = tryReadWideString(reader);
      if (text == null) {
        return readSkillIdsFallback(reader, count, skills);
      }
      if (!text.isBlank()) {
        skills.add(text);
      }
    }
    return List.copyOf(skills);
  }

  private static List<String> readSkillIdsFallback(
      PacketReader reader, int count, List<String> existing) {
    if (!existing.isEmpty() || reader.remaining() < count * 4) {
      return List.copyOf(existing);
    }
    List<String> ids = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      ids.add(String.valueOf(reader.u32()));
    }
    return List.copyOf(ids);
  }

  public static String encodeBanSkillsJson(List<String> skills) {
    if (skills == null || skills.isEmpty()) {
      return "[]";
    }
    StringBuilder sb = new StringBuilder("[");
    for (int i = 0; i < skills.size(); i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append('"').append(skills.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
    }
    return sb.append(']').toString();
  }

  public static StartStageRequest parseStartStageRequest(byte[] body) {
    if (body == null || body.length < 4) {
      return new StartStageRequest(1, "GuildCompStage01");
    }
    PacketReader reader = new PacketReader(body);
    String firstStr = tryReadWideString(reader);
    if (firstStr != null && !firstStr.isBlank()) {
      int roundNo = reader.remaining() >= 4 ? (int) Math.max(1L, reader.u32()) : 1;
      return new StartStageRequest(roundNo, firstStr);
    }
    PacketReader alt = new PacketReader(body);
    int roundNo = (int) Math.max(1L, alt.u32());
    String stageId = tryReadWideString(alt);
    if (stageId == null || stageId.isBlank()) {
      stageId = "GuildCompStage01";
    }
    return new StartStageRequest(roundNo, stageId);
  }

  public static StageRankFilter parseStageRankFilter(byte[] body) {
    if (body == null || body.length < 4) {
      return new StageRankFilter(0, "");
    }
    PacketReader reader = new PacketReader(body);
    String stageId = tryReadWideString(reader);
    if (stageId != null && !stageId.isBlank()) {
      return new StageRankFilter(0, stageId);
    }
    PacketReader alt = new PacketReader(body);
    int hash = (int) alt.u32();
    return new StageRankFilter(hash, "");
  }

  private static String tryReadWideString(PacketReader reader) {
    if (reader.remaining() < 4) {
      return null;
    }
    int codeUnits = reader.u16();
    if (codeUnits < 1 || codeUnits > MAX_TEXT_CODE_UNITS || codeUnits * 2 > reader.remaining()) {
      return null;
    }
    byte[] raw = reader.bytes(codeUnits * 2);
    if (raw[raw.length - 1] != 0 || raw[raw.length - 2] != 0) {
      return null;
    }
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  public static ContainerPayload encodeStageClearTimes(List<CompRound> rounds) {
    Map<String, Long> bestByStage = new LinkedHashMap<>();
    for (CompRound round : rounds) {
      bestByStage.merge(round.stageId(), round.clearTimeMs(), GuildCompetitionWire::minNonZero);
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(bestByStage.size());
    for (var entry : bestByStage.entrySet()) {
      byte[] key = RoleListBuilder.wstr(entry.getKey());
      byte[] val = new PacketWriter().u64(entry.getValue()).toByteArray();
      entries.add(Map.entry(key, val));
    }
    return ContainerPayload.mapOf(entries);
  }

  private static long minNonZero(long a, long b) {
    if (a <= 0L) {
      return b;
    }
    if (b <= 0L) {
      return a;
    }
    return Math.min(a, b);
  }

  public static ContainerPayload encodeRoundResults(List<CompRound> rounds) {
    Map<Integer, AggregatedRound> byRound = aggregateByRound(rounds);
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(byRound.size());
    for (AggregatedRound agg : byRound.values()) {
      byte[] key = new PacketWriter().u32(agg.roundNo()).toByteArray();
      byte[] val = new PacketWriter().u32(agg.resultCode()).toByteArray();
      entries.add(Map.entry(key, val));
    }
    return ContainerPayload.mapOf(entries);
  }

  public static long clampU32(long value) {
    if (value <= 0L) {
      return 0L;
    }
    return Math.min(value, MAX_U32);
  }

  public static List<String> parseBanSkillsJson(String json) {
    if (json == null || json.isBlank()) {
      return List.of();
    }
    List<String> skills = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    boolean inString = false;
    boolean escaped = false;
    for (int i = 0; i < json.length() && skills.size() < MAX_BAN_SKILLS; i++) {
      char c = json.charAt(i);
      if (escaped) {
        current.append(c);
        escaped = false;
      } else if (c == '\\' && inString) {
        escaped = true;
      } else if (c == '"') {
        if (inString && !current.isEmpty()) {
          skills.add(current.toString());
        }
        current.setLength(0);
        inString = !inString;
      } else if (inString) {
        current.append(c);
      }
    }
    return List.copyOf(skills);
  }

  public static ContainerPayload encodeBannedSkillsArray(List<String> skills) {
    if (skills == null || skills.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(skills.size());
    for (String skill : skills) {
      if (skill != null && !skill.isBlank()) {
        items.add(RoleListBuilder.wstr(skill));
      }
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  public static ContainerPayload encodePlayerIdsArray(String playerName) {
    if (playerName == null || playerName.isBlank()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    return ContainerPayload.arrayOf(List.of(RoleListBuilder.wstr(playerName)), 0);
  }

  public static int resolveActiveRoundNo(List<CompRound> rounds) {
    int activeRound = 0;
    for (CompRound round : rounds) {
      if (round.roundNo() > activeRound) {
        activeRound = round.roundNo();
      }
    }
    return activeRound;
  }

  public static ContainerPayload encodeStageLimits(List<CompRound> rounds) {
    return encodeStageLimits(rounds, resolveActiveRoundNo(rounds));
  }

  public static ContainerPayload encodeStageLimits(List<CompRound> rounds, int activeRoundNo) {
    if (rounds == null || rounds.isEmpty() || activeRoundNo <= 0) {
      return ContainerPayload.mapOf(List.of());
    }
    Map<String, Integer> used = new LinkedHashMap<>();
    for (CompRound round : rounds) {
      if (round.roundNo() == activeRoundNo) {
        used.merge(round.stageId(), Math.max(1, round.attemptCount()), Integer::sum);
      }
    }
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(used.size());
    for (var entry : used.entrySet()) {
      int remaining = Math.max(0, GuildCompetitionStore.MAX_STAGE_ATTEMPTS - entry.getValue());
      byte[] key = RoleListBuilder.wstr(entry.getKey());
      byte[] val = new PacketWriter().u32(clampU32(remaining)).toByteArray();
      entries.add(Map.entry(key, val));
    }
    return ContainerPayload.mapOf(entries);
  }

  public static ContainerPayload encodeStagesArray(List<CompRound> myRounds, List<CompRound> oppRounds) {
    Set<String> stages = new LinkedHashSet<>();
    for (CompRound round : myRounds) {
      stages.add(round.stageId());
    }
    for (CompRound round : oppRounds) {
      stages.add(round.stageId());
    }
    List<byte[]> items = new ArrayList<>(stages.size());
    for (String stage : stages) {
      items.add(RoleListBuilder.wstr(stage));
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  public static ContainerPayload encodeGuildRoundsMap(List<CompRound> rounds) {
    Map<Integer, AggregatedRound> byRound = aggregateByRound(rounds);
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(byRound.size());
    for (AggregatedRound agg : byRound.values()) {
      byte[] key = new PacketWriter().u32(agg.roundNo()).toByteArray();
      byte[] val = new PacketWriter()
          .bytes(RoleListBuilder.wstr(agg.stageId()))
          .u64(agg.clearTimeMs())
          .u32(agg.myScore())
          .u32(agg.resultCode())
          .toByteArray();
      entries.add(Map.entry(key, val));
    }
    return ContainerPayload.mapOf(entries, 0, TYPE_COMP_ROUND_INFO);
  }

  public static ContainerPayload encodeCompetitionInfoMap(List<CompRound> rounds) {
    Map<Integer, AggregatedRound> byRound = aggregateByRound(rounds);
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(byRound.size());
    for (AggregatedRound agg : byRound.values()) {
      byte[] key = new PacketWriter().u32(agg.roundNo()).toByteArray();
      byte[] val = new PacketWriter()
          .u32(agg.myScore())
          .u32(agg.opponentScore())
          .u64(agg.clearTimeMs())
          .u32(agg.resultCode())
          .toByteArray();
      entries.add(Map.entry(key, val));
    }
    return ContainerPayload.mapOf(entries, 0, TYPE_COMP_RECORD_INFO);
  }

  private static Map<Integer, AggregatedRound> aggregateByRound(List<CompRound> rounds) {
    Map<Integer, AggregatedRound> byRound = new TreeMap<>();
    for (CompRound round : rounds) {
      AggregatedRound incoming = new AggregatedRound(
          round.roundNo(), round.stageId(), round.clearTimeMs(),
          round.myScore(), round.opponentScore(), round.resultCode());
      byRound.merge(round.roundNo(), incoming, GuildCompetitionWire::mergeAggregatedRound);
    }
    return byRound;
  }

  private static AggregatedRound mergeAggregatedRound(AggregatedRound a, AggregatedRound b) {
    int myScore = a.myScore() + b.myScore();
    int oppScore = a.opponentScore() + b.opponentScore();
    long clearTime = minNonZero(a.clearTimeMs(), b.clearTimeMs());
    String stageId = a.stageId();
    if ((stageId == null || stageId.isBlank() || a.clearTimeMs() <= 0L)
        && b.stageId() != null && !b.stageId().isBlank() && b.clearTimeMs() > 0L) {
      stageId = b.stageId();
    }
    int resultCode = mergeResultCode(a.resultCode(), b.resultCode(), myScore, oppScore);
    return new AggregatedRound(a.roundNo(), stageId == null ? "" : stageId,
        clearTime, myScore, oppScore, resultCode);
  }

  private static int mergeResultCode(int currentCode, int nextCode, int myScore, int oppScore) {
    if (currentCode == 0) {
      return nextCode;
    }
    if (nextCode == 0 || currentCode == nextCode) {
      return currentCode;
    }
    if (myScore > oppScore) {
      return 1;
    }
    if (myScore < oppScore) {
      return 2;
    }
    return Math.min(currentCode, nextCode);
  }

  public static ContainerPayload encodeHistoriesArray(List<CompRound> rounds) {
    List<byte[]> items = new ArrayList<>(rounds.size());
    for (CompRound round : rounds) {
      byte[] item = new PacketWriter()
          .u32(round.roundNo())
          .bytes(RoleListBuilder.wstr(round.stageId()))
          .bytes(RoleListBuilder.wstr(round.victoryGuild()))
          .u32(round.myScore())
          .u32(round.opponentScore())
          .u64(round.updatedAt())
          .toByteArray();
      items.add(item);
    }
    return ContainerPayload.arrayOf(items, TYPE_COMP_HISTORY);
  }

  public static ContainerPayload encodeStageClearTops(List<StageClearRankRow> tops) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(tops.size());
    for (StageClearRankRow row : tops) {
      String stageKey = row.stageId() != null && !row.stageId().isBlank()
          ? row.stageId()
          : String.valueOf(row.stageHash());
      byte[] key = RoleListBuilder.wstr(stageKey);
      byte[] val = new PacketWriter()
          .bytes(RoleListBuilder.wstr(row.guildName()))
          .u64(row.bestDurationMs())
          .u64(row.achievedAt())
          .u64(row.guildId())
          .toByteArray();
      entries.add(Map.entry(key, val));
    }
    return ContainerPayload.mapOf(entries, 0, TYPE_STAGE_CLEAR_RANK_TOP);
  }

  public static ContainerPayload encodeStageClearRankInfos(List<StageClearRankRow> rows) {
    List<byte[]> items = new ArrayList<>(rows.size());
    for (int i = 0; i < rows.size(); i++) {
      StageClearRankRow row = rows.get(i);
      byte[] item = new PacketWriter()
          .u32(i + 1)
          .bytes(RoleListBuilder.wstr(row.guildName()))
          .u64(row.bestDurationMs())
          .u64(row.achievedAt())
          .bytes(RoleListBuilder.wstr(row.players()))
          .toByteArray();
      items.add(item);
    }
    return ContainerPayload.arrayOf(items, TYPE_STAGE_CLEAR_RANK_INFO);
  }

  public static ContainerPayload encodeContributionRankMap(List<MemberWarRankRow> rows) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(rows.size());
    for (MemberWarRankRow row : rows) {
      String label = row.playerName() != null && !row.playerName().isBlank()
          ? row.playerName()
          : String.valueOf(row.characterId());
      byte[] key = RoleListBuilder.wstr(label);
      byte[] val = new PacketWriter().u32(clampU32(row.weeklyWarPoint())).toByteArray();
      entries.add(Map.entry(key, val));
    }
    return ContainerPayload.mapOf(entries);
  }
}
