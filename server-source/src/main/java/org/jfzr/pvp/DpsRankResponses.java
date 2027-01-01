// 【模块职责】装配 DPS、骑士团、试炼塔和师徒榜的响应。
// 【上游入口与下游输出】读已验证查询结果并编码原字段。
// 【线程模型与不变量】页大小、角色职业、容器类型和缺榜默认值不变。
// 【安全修改指南（供人类与轻量 AI 阅读）】对照空页和有数据页的实包字节。
package org.jfzr.pvp;

import static org.jfzr.pvp.BossRankResponses.MAX_WB_PAGE_SIZE;
import static org.jfzr.pvp.RankingPersistenceService.DEFAULT_PAGE_SIZE;
import static org.jfzr.pvp.RankingPersistenceService.DEFAULT_SEASON_KEY;
import static org.jfzr.pvp.RankingPersistenceService.DPS_RANK_ELEM_TYPE16;
import static org.jfzr.pvp.RankingPersistenceService.MAX_PAGE_SIZE;
import static org.jfzr.pvp.RankingPersistenceService.OP_CHAOS_TOP100;
import static org.jfzr.pvp.RankingPersistenceService.OP_KIRENOS_MY;
import static org.jfzr.pvp.RankingPersistenceService.OP_KIRENOS_PAST;
import static org.jfzr.pvp.RankingPersistenceService.OP_MY_DPS;
import static org.jfzr.pvp.RankingPersistenceService.OP_MY_DPS_STAGE;
import static org.jfzr.pvp.RankingPersistenceService.STAGE_DPS_RANK_ELEM_TYPE16;
import static org.jfzr.pvp.RankingPersistenceService.STAGE_GROUP_GLOBAL;
import static org.jfzr.pvp.RankingPersistenceService.STAGE_GROUP_KIRENOS;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004MentorRankQuery;
import org.jfzr.feature.P12FriendMentorService.MentorRankEntry;
import org.jfzr.feature.P12FriendMentorService;
import org.jfzr.feature.StageRankingStore;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.DpsRankStore.DpsPage;
import org.jfzr.pvp.DpsRankStore.DpsRow;
import org.jfzr.pvp.DpsRankStore.DpsSelfRank;
import org.jfzr.pvp.RankingPersistenceService.DpsRankEntry;
import org.jfzr.session.Session;

final class DpsRankResponses {
  private DpsRankResponses() {}

  private static final int DATE_TIME_CREATED_TAG16 = 58343;
  private static final int DATE_TIME_DPS_UPDATED_TAG16 = 64177;

  record PastQueryParams(String explicitSeasonKey, int seasonOffset, int pageIndex, int classType) {}

  static void handleStageRank(
      P12WaveStateDao dao, int characterId, Session session, int opcode,
      Map<String, Object> overrides) {
    if (dao == null || overrides == null) {
      return;
    }
    DpsSelfRank selfRank = DpsRankStore.findDpsRankAndTotal(dao, "GLOBAL", characterId);
    DpsRankEntry mine = selfRank.entry();
    long total = selfRank.totalCount();
    overrides.put("TotalRankCount", total);
    overrides.put("TotalCount", total);
    overrides.put("PageIndex", total == 0L ? 0L : 1L);
    overrides.put("PageCount", total == 0L ? 0L : 1L);
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("OidPlayer", mine == null ? 0L : (long) mine.characterId());
    overrides.put("PlayerId", mine == null ? "" : mine.playerName());
    overrides.put("Level", mine == null ? 0L : (long) mine.level());
    overrides.put("AttackPowerForSecond", mine == null ? 0L : mine.dps());
    overrides.put("IsMyRank", mine != null);
    overrides.put("ClassType", mine == null ? 0 : mine.classType());
    overrides.put("Point", 0L);
    overrides.put("ClearSectorCount", 0L);
  }

  static void handleNormalDps(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    int classFilter = body.length >= 4 ? Math.max(0, readIntAt(body, 0)) : 0;
    int reqPage = body.length >= 8 ? readIntAt(body, 4) : 0;
    int reqSize = body.length >= 12 ? readIntAt(body, 8) : DEFAULT_PAGE_SIZE;
    boolean centerSelf = packet.opcode() == OP_MY_DPS && reqPage <= 0;
    DpsPage page = DpsRankStore.queryDpsPage(
        dao, STAGE_GROUP_GLOBAL, DEFAULT_SEASON_KEY, classFilter, characterId,
        reqPage, reqSize, centerSelf);
    DpsRow mineRow = page.mine();
    DpsRankEntry mine = mineRow == null ? null : mineRow.entry();
    overrides.put("Result", 0);
    overrides.put("ClassType", classFilter);
    overrides.put("ClassType_1", classFilter);
    overrides.put("RankList", encodeNormalDpsList(page.entries()));
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("OidPlayer", mine == null ? 0L : (long) mine.characterId());
    overrides.put("PlayerId", mine == null ? "" : mine.playerName());
    overrides.put("PlayerLevel", mine == null ? 0L : (long) mine.level());
    overrides.put("ClassType_8", mine == null ? 0 : mine.classType());
    overrides.put("Dps", mine == null ? 0L : mine.dps());
    overrides.put("GuildName", mine == null ? "" : mine.guildName());
    overrides.put("CreatedDateTime", mineRow == null ? 0L : RankingPersistenceService.toDateTimeTicks(mineRow.updatedAt()));
    overrides.put("IsOvercome", mine != null && mine.overcome());
    overrides.put("UpdateDateTime", RankingPersistenceService.toDateTimeTicks(page.boardUpdatedAt()));
    overrides.put("PageIndex", (long) page.pageIndex());
    overrides.put("PageCount", (long) page.pageCount());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("TotalRankCount", page.totalCount());
  }

  static void handleStageDps(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    int classFilter = body.length >= 4 ? Math.max(0, readIntAt(body, 0)) : 0;
    String rawStage = tryReadWideStringAt(body, 4).trim();
    String stage = rawStage.isEmpty() ? STAGE_GROUP_GLOBAL : rawStage;
    int nextOff = nextWideStringOffset(body, 4);
    int reqPage = nextOff >= 0 && nextOff + 4 <= body.length ? readIntAt(body, nextOff) : 0;
    int reqSize = nextOff >= 0 && nextOff + 8 <= body.length
        ? readIntAt(body, nextOff + 4) : DEFAULT_PAGE_SIZE;
    boolean centerSelf = packet.opcode() == OP_MY_DPS_STAGE && reqPage <= 0;
    DpsPage page = RankScoreWrites.isValidStageGroup(stage)
        ? DpsRankStore.queryDpsPage(dao, stage, DEFAULT_SEASON_KEY, classFilter, characterId,
            reqPage, reqSize, centerSelf)
        : DpsRankStore.emptyDpsPage();
    DpsRow mineRow = page.mine();
    DpsRankEntry mine = mineRow == null ? null : mineRow.entry();
    overrides.put("Result", 0);
    overrides.put("ClassType", classFilter);
    overrides.put("ClassType_1", classFilter);
    overrides.put("StageGroupId", stage);
    overrides.put("StageGroupId_2", stage);
    overrides.put("RankList", encodeStageDpsList(page.entries()));
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("OidPlayer", mine == null ? 0L : (long) mine.characterId());
    overrides.put("PlayerId", mine == null ? "" : mine.playerName());
    overrides.put("PlayerLevel", mine == null ? 0L : (long) mine.level());
    overrides.put("StageGroupId_9", mine == null ? "" : mine.stageGroupId());
    overrides.put("ClassType_10", mine == null ? 0 : mine.classType());
    overrides.put("DpsInStage", mine == null ? 0L : mine.dps());
    overrides.put("IsOvercome", mine != null && mine.overcome());
    overrides.put("UpdateDateTime", RankingPersistenceService.toDateTimeTicks(page.boardUpdatedAt()));
    overrides.put("PageIndex", (long) page.pageIndex());
    overrides.put("PageCount", (long) page.pageCount());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("TotalRankCount", page.totalCount());
  }

  static void handleKirenosDps(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    int reqPage = body.length >= 4 ? readIntAt(body, 0) : 0;
    int reqSize = body.length >= 8 ? readIntAt(body, 4) : DEFAULT_PAGE_SIZE;
    boolean centerSelf = packet.opcode() == OP_KIRENOS_MY && reqPage <= 0;
    DpsPage page = DpsRankStore.queryDpsPage(
        dao, STAGE_GROUP_KIRENOS, DEFAULT_SEASON_KEY, 0, characterId,
        reqPage, reqSize, centerSelf);
    DpsRow mineRow = page.mine();
    DpsRankEntry mine = mineRow == null ? null : mineRow.entry();
    overrides.put("Result", 0);
    overrides.put("RankList", encodeKirenosList(page.entries()));
    overrides.put("RankNumber", mine == null ? 0L : (long) mine.rank());
    overrides.put("OidPlayer", mine == null ? 0L : (long) mine.characterId());
    overrides.put("PlayerId", mine == null ? "" : mine.playerName());
    overrides.put("KnightsLevel", mine == null ? 0L : (long) mine.level());
    overrides.put("ClassType", mine == null ? 0 : mine.classType());
    overrides.put("KnightsDps", mine == null ? 0L : mine.dps());
    overrides.put("GuildName", mine == null ? "" : mine.guildName());
    overrides.put("DpsUpdatedDateTime", mineRow == null ? 0L : RankingPersistenceService.toDateTimeTicks(mineRow.updatedAt()));
    overrides.put("IsOvercome", mine != null && mine.overcome());
    overrides.put("UpdateDateTime", RankingPersistenceService.toDateTimeTicks(page.boardUpdatedAt()));
    overrides.put("PageIndex", (long) page.pageIndex());
    overrides.put("PageCount", (long) page.pageCount());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("TotalRankCount", page.totalCount());
  }

  static void handlePastDps(
      P12WaveStateDao dao, Packet packet, Map<String, Object> overrides) {
    boolean kirenos = packet.opcode() == OP_KIRENOS_PAST;
    String stage = kirenos ? STAGE_GROUP_KIRENOS : STAGE_GROUP_GLOBAL;
    PastQueryParams params = parsePastQueryParams(packet.body());
    String seasonKey = RankSeasons.resolveArchivedSeasonKey(dao, stage, params);
    DpsPage page = seasonKey.isEmpty()
        ? DpsRankStore.emptyDpsPage()
        : DpsRankStore.queryDpsPage(dao, stage, seasonKey, kirenos ? 0 : params.classType(),
            0, params.pageIndex(), DEFAULT_PAGE_SIZE, false);
    ContainerPayload payload = kirenos
        ? encodeKirenosList(page.entries())
        : encodeNormalDpsList(page.entries());
    overrides.put("Result", 0);
    overrides.put("Ranks", payload);
    overrides.put("MaxPage", (long) page.pageCount());
    overrides.put("PageIndex", (long) page.pageIndex());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("SeasonKey", seasonKey);
  }

  private static PastQueryParams parsePastQueryParams(byte[] rawBody) {
    byte[] body = rawBody == null ? new byte[0] : rawBody;
    if (isValidNonEmptyWideStringAt(body, 0)) {
      String seasonKey = tryReadWideStringAt(body, 0).trim();
      int next = nextWideStringOffset(body, 0);
      int page = next >= 0 && next + 4 <= body.length ? readIntAt(body, next) : 1;
      int cls = next >= 0 && next + 8 <= body.length ? Math.max(0, readIntAt(body, next + 4)) : 0;
      return new PastQueryParams(seasonKey, -1, page, cls);
    }
    int page = body.length >= 4 ? readIntAt(body, 0) : 1;
    int seasonOffset = body.length >= 8 ? readIntAt(body, 4) : 0;
    int cls = body.length >= 12 ? Math.max(0, readIntAt(body, 8)) : 0;
    return new PastQueryParams("", seasonOffset, page, cls);
  }

  private static ContainerPayload encodeNormalDpsList(List<DpsRow> rows) {
    List<byte[]> items = new ArrayList<>(rows.size());
    for (DpsRow row : rows) {
      DpsRankEntry e = row.entry();
      items.add(new PacketWriter()
          .u32(e.rank())
          .u64(e.characterId())
          .bytes(RoleListBuilder.wstr(e.playerName()))
          .u32(e.level())
          .u32(e.classType())
          .u64(e.dps())
          .bytes(RoleListBuilder.wstr(e.guildName()))
          .u16(DATE_TIME_CREATED_TAG16)
          .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
          .u64(RankingPersistenceService.toDateTimeTicks(row.updatedAt()))
          .u8(e.overcome() ? 1 : 0)
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, DPS_RANK_ELEM_TYPE16);
  }

  private static ContainerPayload encodeStageDpsList(List<DpsRow> rows) {
    List<byte[]> items = new ArrayList<>(rows.size());
    for (DpsRow row : rows) {
      DpsRankEntry e = row.entry();
      items.add(new PacketWriter()
          .u32(e.rank())
          .u64(e.characterId())
          .bytes(RoleListBuilder.wstr(e.playerName()))
          .u32(e.level())
          .bytes(RoleListBuilder.wstr(e.stageGroupId()))
          .u32(e.classType())
          .u64(e.dps())
          .u8(e.overcome() ? 1 : 0)
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, STAGE_DPS_RANK_ELEM_TYPE16);
  }

  private static ContainerPayload encodeKirenosList(List<DpsRow> rows) {
    List<byte[]> items = new ArrayList<>(rows.size());
    for (DpsRow row : rows) {
      DpsRankEntry e = row.entry();
      items.add(new PacketWriter()
          .u32(e.rank())
          .u64(e.characterId())
          .bytes(RoleListBuilder.wstr(e.playerName()))
          .u32(e.level())
          .u32(e.classType())
          .u64(e.dps())
          .bytes(RoleListBuilder.wstr(e.guildName()))
          .u16(DATE_TIME_DPS_UPDATED_TAG16)
          .u16(P12BinaryWireCodec.DATETIME_TYPE_TAG)
          .u64(RankingPersistenceService.toDateTimeTicks(row.updatedAt()))
          .u8(e.overcome() ? 1 : 0)
          .toByteArray());
    }
    return ContainerPayload.arrayOf(items, DPS_RANK_ELEM_TYPE16);
  }

  static int clampPageSize(int requestedSize) {
    int normalized = requestedSize <= 0 ? DEFAULT_PAGE_SIZE : requestedSize;
    return Math.clamp(normalized, 1, MAX_PAGE_SIZE);
  }

  private static int readIntAt(byte[] body, int offset) {
    return (body[offset] & 0xFF)
        | ((body[offset + 1] & 0xFF) << 8)
        | ((body[offset + 2] & 0xFF) << 16)
        | ((body[offset + 3] & 0xFF) << 24);
  }

  private static int readU16At(byte[] body, int offset) {
    return (body[offset] & 0xFF) | ((body[offset + 1] & 0xFF) << 8);
  }

  private static String tryReadWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 4 > body.length) {
      return "";
    }
    int codeUnits = readU16At(body, offset);
    if (codeUnits < 1 || offset + 2 + codeUnits * 2 > body.length) {
      return "";
    }
    return new String(body, offset + 2, (codeUnits - 1) * 2, StandardCharsets.UTF_16LE);
  }

  private static int nextWideStringOffset(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 2 > body.length) {
      return -1;
    }
    int codeUnits = readU16At(body, offset);
    int next = offset + 2 + codeUnits * 2;
    return codeUnits >= 1 && next <= body.length ? next : -1;
  }

  private static boolean isValidNonEmptyWideStringAt(byte[] body, int offset) {
    if (body == null || offset < 0 || offset + 6 > body.length) {
      return false;
    }
    int codeUnits = readU16At(body, offset);
    int end = offset + 2 + codeUnits * 2;
    if (codeUnits < 2 || end > body.length) {
      return false;
    }
    return body[end - 2] == 0 && body[end - 1] == 0;
  }

  static void fillChaosTowerOverrides(
      P12WaveStateDao dao, int characterId, int opcode, Map<String, Object> overrides) {
    int pageSize = opcode == OP_CHAOS_TOP100 ? 100 : 1;
    StageRankingStore.StageRankPage page = StageRankingStore.queryPage(
        dao, StageRankingStore.BOARD_CHAOS_TOWER, characterId, 1, pageSize);
    List<byte[]> items = new ArrayList<>();
    if (opcode == OP_CHAOS_TOP100) {
      for (StageRankingStore.StageRankEntry entry : page.entries()) {
        items.add(StageRankingStore.encodeChaosTowerEntry(entry));
      }
      overrides.put("Ranks", ContainerPayload.arrayOf(items, StageRankingStore.CHAOS_TOWER_RANK_ELEM_TYPE16));
    } else {
      if (page.targetEntry() != null) {
        items.add(StageRankingStore.encodeChaosTowerEntry(page.targetEntry()));
      }
      overrides.put("Rank", ContainerPayload.arrayOf(items, StageRankingStore.CHAOS_TOWER_RANK_ELEM_TYPE16));
    }
    overrides.put("Result", 0);
  }

  static void fillMentorRankOverrides(
      P12WaveStateDao dao, int characterId, boolean top100, Map<String, Object> overrides) {
    overrides.put("Result", 0);
    if (top100) {
      List<MentorRankEntry> top = P12FriendMentorService.topMentorRanks(dao, MAX_WB_PAGE_SIZE);
      overrides.put("Top100Rank", L004MentorRankQuery.encodeMentorRanks(top));
      return;
    }
    MentorRankEntry mine = P12FriendMentorService.findMentorRank(dao, characterId);
    List<MentorRankEntry> rows = mine == null ? List.of() : List.of(mine);
    overrides.put("Rank", L004MentorRankQuery.encodeMentorRanks(rows));
  }

  static int readOptionalU32(byte[] body, int offset, int fallback) {
    if (body == null || body.length < offset + 4) {
      return fallback;
    }
    PacketReader reader = new PacketReader(body);
    if (offset > 0) {
      reader.bytes(offset);
    }
    long raw = reader.u32();
    return raw > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) raw;
  }
}
