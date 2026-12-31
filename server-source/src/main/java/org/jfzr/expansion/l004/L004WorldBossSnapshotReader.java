/* 【模块职责】为世界 Boss 战果（0x1018/0xB010）与贡献榜（0x385F/0x8C25）提供统一权威历史快照读模型。
 * 【上游入口与下游输出】次日挂载由路由层委派；读取 L004WorldBossSnapshotStore 与只读表并产出视图及 P12 overrides。
 * 【线程模型与不变量】无状态只读入口；严格按 wb_damage_log.guild_id 归属与 total_damage DESC, first_achieved_at ASC, guild_id ASC 排序。
 * 【安全修改指南（供人类与轻量 AI 阅读）】禁止引入 guild_member 动态重归属；改动后运行 L004WorldBossSnapshotTest 验证。
 */

package org.jfzr.expansion.l004;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l004.L004PageGuard.L004PageRequest;
import org.jfzr.expansion.l004.L004PageGuard.PageWindow;
import org.jfzr.expansion.l004.L004WorldBossModels.ContributionPageView;
import org.jfzr.expansion.l004.L004WorldBossModels.ContributionResponseView;
import org.jfzr.expansion.l004.L004WorldBossModels.GuildSnapshotEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.GuildSnapshotPage;
import org.jfzr.expansion.l004.L004WorldBossModels.IndividualRankEntry;
import org.jfzr.expansion.l004.L004WorldBossModels.WorldBossResultView;
import org.jfzr.protocol.Packet;
import org.jfzr.world.zenithboss.WorldBossService;

public final class L004WorldBossSnapshotReader {
  public static final int OP_C2S_GET_RESULT_MD5 = 0x1018;
  public static final int OP_C2S_GET_RESULT_WIRE = 0xB010;
  public static final int OP_C2S_LIST_CONTRIB_MD5 = 0x385F;
  public static final int OP_C2S_LIST_CONTRIB_WIRE = 0x8C25;

  public static final int MAX_CONTRIB_LIST_SIZE = 100;
  private static final long DOTNET_EPOCH_OFFSET_SECONDS = 62_135_596_800L;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_C2S_GET_RESULT_MD5,
      OP_C2S_GET_RESULT_WIRE,
      OP_C2S_LIST_CONTRIB_MD5,
      OP_C2S_LIST_CONTRIB_WIRE);

  private record PlayerDamageRecord(long guildId, long totalDamage) {}

  private L004WorldBossSnapshotReader() {}

  public static boolean supportsOpcode(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static boolean handlePacket(
      P12WaveStateDao dao, int characterId, Packet packet, Map<String, Object> overrides) {
    if (dao == null || dao.database() == null || packet == null || overrides == null) {
      return false;
    }
    int op = packet.opcode();
    Instant now = Instant.now();
    if (op == OP_C2S_GET_RESULT_MD5 || op == OP_C2S_GET_RESULT_WIRE) {
      fillWorldBossResultOverrides(dao.database(), characterId, overrides, now);
      return true;
    }
    if (op == OP_C2S_LIST_CONTRIB_MD5 || op == OP_C2S_LIST_CONTRIB_WIRE) {
      fillContributionOverrides(dao.database(), packet.body(), overrides, now);
      return true;
    }
    return false;
  }

  public static void fillWorldBossResultOverrides(
      Database db, int characterId, Map<String, Object> overrides, Instant now) {
    if (overrides == null) {
      return;
    }
    WorldBossResultView view = readWorldBossResult(db, Math.max(0L, characterId), now);
    applyResultOverrides(view, overrides);
  }

  public static void fillContributionOverrides(
      Database db, byte[] requestBody, Map<String, Object> overrides, Instant now) {
    if (overrides == null) {
      return;
    }
    int type = L004PageGuard.readOptionalInt(requestBody, 0, 0);
    L004PageRequest req = L004PageRequest.fromPacketBody(requestBody, 4, 8);
    ContributionPageView page = readContributionPage(db, type, req, now);
    boolean playerOnly = page.type() == 1;
    overrides.put("Result", 0);
    overrides.put("Type", page.type());
    overrides.put("PlayerRank", L004WireCodec.toIndividualContainerPayload(page.playerRanks()));
    overrides.put("GuildRank", L004WireCodec.toGuildContainerPayload(page.guildRanks()));
    overrides.put("PlayerTotalCount", page.playerTotalCount());
    overrides.put("GuildTotalCount", page.guildTotalCount());
    overrides.put("PageIndex", (long) (playerOnly
        ? page.playerWindow().pageIndex()
        : page.guildWindow().pageIndex()));
    overrides.put("PageCount", playerOnly ? page.playerTotalPages() : page.guildTotalPages());
  }

  public static WorldBossResultView readWorldBossResult(
      Database db, long characterId, Instant now) {
    if (db == null) {
      return WorldBossResultView.empty();
    }
    Instant clock = now == null ? Instant.now() : now;
    try {
      Optional<WorldBossService.BossInstance> opt = loadLatestInstance(db, clock);
      if (opt.isEmpty()) {
        return WorldBossResultView.empty();
      }
      WorldBossService.BossInstance inst = opt.get();
      List<GuildSnapshotEntry> guildSnapshot =
          L004WorldBossSnapshotStore.readGuildRankings(db, inst, clock);
      try (Connection conn = db.open()) {
        return buildResultView(conn, inst, characterId, guildSnapshot);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read L004 world boss result snapshot", failure);
    }
  }

  public static ContributionResponseView readContribution(
      Database db, int type, int limit, Instant now) {
    return readContribution(db, type, L004PageRequest.of(1, limit), now);
  }

  public static ContributionResponseView readContribution(
      Database db, int type, L004PageRequest request, Instant now) {
    return readContributionPage(db, type, request, now).toResponseView();
  }

  public static ContributionPageView readContributionPage(
      Database db, int type, L004PageRequest request, Instant now) {
    int safeSize = request == null
        ? L004PageGuard.DEFAULT_PAGE_SIZE
        : L004PageGuard.clampPageSize(request.requestedPageSize());
    if (db == null) {
      return ContributionPageView.empty(type, safeSize);
    }
    Instant clock = now == null ? Instant.now() : now;
    try {
      Optional<WorldBossService.BossInstance> opt = loadLatestInstance(db, clock);
      if (opt.isEmpty()) {
        return ContributionPageView.empty(type, safeSize);
      }
      WorldBossService.BossInstance inst = opt.get();
      IndividualPageSlice players = type == 2
          ? IndividualPageSlice.empty(safeSize)
          : readIndividualPage(db, inst.instanceId(), request, safeSize);
      GuildSnapshotPage guilds = type == 1
          ? GuildSnapshotPage.empty(safeSize)
          : L004WorldBossSnapshotStore.readGuildRankingsPage(db, inst, request, clock);
      return new ContributionPageView(
          type,
          players.entries(),
          players.window(),
          players.totalCount(),
          players.totalPages(),
          guilds.entries(),
          guilds.window(),
          guilds.totalCount(),
          guilds.totalPages());
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read L004 world boss contribution snapshot", failure);
    }
  }

  private record IndividualPageSlice(
      List<IndividualRankEntry> entries, PageWindow window, long totalCount, long totalPages) {
    static IndividualPageSlice empty(int pageSize) {
      return new IndividualPageSlice(List.of(), L004PageGuard.clampWindow(1, pageSize, 0L), 0L, 0L);
    }
  }

  private static WorldBossResultView buildResultView(
      Connection conn,
      WorldBossService.BossInstance inst,
      long characterId,
      List<GuildSnapshotEntry> guildSnapshot) throws SQLException {
    long instanceId = inst.instanceId();
    long hpPercent = inst.maxHp() > 0L
        ? Math.min(100L, Math.max(0L, (inst.currentHp() * 100L) / inst.maxHp()))
        : 0L;
    long updateEpoch = inst.killedAtEpoch() > 0L ? inst.killedAtEpoch() : inst.windowEndEpoch();
    int indivRank = queryIndividualRank(conn, instanceId, characterId);
    long indivTotal = queryContributorCount(conn, instanceId);
    PlayerDamageRecord playerRec = queryPlayerDamageRecord(conn, instanceId, characterId);
    GuildSnapshotEntry matchedGuild = findGuildInSnapshot(guildSnapshot, playerRec.guildId());
    int guildRank = matchedGuild == null ? 0 : matchedGuild.rank();
    long guildDamage = matchedGuild == null ? 0L : matchedGuild.totalDamage();
    return new WorldBossResultView(
        instanceId,
        inst.bossIndex(),
        inst.bossLevel(),
        hpPercent,
        inst.finishPlayerName(),
        inst.finishClassType(),
        "KILLED".equals(inst.status()),
        toDotNetTicks(updateEpoch),
        indivRank,
        indivTotal,
        playerRec.totalDamage(),
        guildRank,
        guildSnapshot.size(),
        guildDamage);
  }

  private static void applyResultOverrides(
      WorldBossResultView view, Map<String, Object> overrides) {
    overrides.put("Index", (long) view.bossIndex());
    overrides.put("Level", (long) view.bossLevel());
    overrides.put("HpPercent", view.hpPercent());
    overrides.put("PlayerName", view.finishPlayerName());
    overrides.put("ClassType", view.finishClassType());
    overrides.put("IsOvercome", view.overcome());
    overrides.put("UpdateTime", view.updateTimeTicks());
    overrides.put("Rank_10", (long) view.individualRank());
    overrides.put("TotalRank_11", view.individualTotal());
    overrides.put("Contribute_12", view.individualDamage());
    overrides.put("Rank_14", (long) view.guildRank());
    overrides.put("TotalRank_15", view.guildTotal());
    overrides.put("Contribute_16", view.guildDamage());
  }

  private static Optional<WorldBossService.BossInstance> loadLatestInstance(
      Database db, Instant now) throws SQLException {
    try (Connection conn = db.open()) {
      return WorldBossService.latestInstance(conn, now);
    }
  }

  private static IndividualPageSlice readIndividualPage(
      Database db, long instanceId, L004PageRequest request, int safeSize) throws SQLException {
    try (Connection conn = db.open()) {
      if (!L004WorldBossSnapshotStore.hasTable(conn, "wb_damage_log")) {
        return IndividualPageSlice.empty(safeSize);
      }
      long total = queryContributorCount(conn, instanceId);
      if (total <= 0L) {
        return IndividualPageSlice.empty(safeSize);
      }
      PageWindow window = L004PageGuard.resolve(request, total);
      long totalPages = L004PageGuard.computeTotalPages(total, window.pageSize());
      String sql = "SELECT character_id, player_name, class_type, total_damage, guild_id"
          + " FROM wb_damage_log WHERE instance_id=? AND total_damage>0"
          + " ORDER BY total_damage DESC, updated_at ASC, character_id ASC LIMIT ? OFFSET ?";
      List<IndividualRankEntry> out = new ArrayList<>(window.pageSize());
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, instanceId);
        ps.setInt(2, window.pageSize());
        ps.setLong(3, window.offset());
        try (ResultSet rs = ps.executeQuery()) {
          int rank = window.rankStart();
          while (rs.next()) {
            out.add(new IndividualRankEntry(
                rank++,
                rs.getLong(1),
                rs.getString(2),
                rs.getInt(3),
                rs.getLong(4),
                rs.getLong(5)));
          }
        }
      }
      return new IndividualPageSlice(List.copyOf(out), window, total, totalPages);
    }
  }

  private static int queryIndividualRank(Connection conn, long instanceId, long characterId)
      throws SQLException {
    if (characterId <= 0L || !L004WorldBossSnapshotStore.hasTable(conn, "wb_damage_log")) {
      return 0;
    }
    String sql = "SELECT 1 + (SELECT COUNT(*) FROM wb_damage_log better"
        + " WHERE better.instance_id=mine.instance_id AND ("
        + " better.total_damage > mine.total_damage OR ("
        + " better.total_damage = mine.total_damage AND ("
        + " better.updated_at < mine.updated_at OR ("
        + " better.updated_at = mine.updated_at AND better.character_id < mine.character_id)))))"
        + " FROM wb_damage_log mine"
        + " WHERE mine.instance_id=? AND mine.character_id=? AND mine.total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0;
        }
        long rank = rs.getLong(1);
        return rank > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) rank;
      }
    }
  }

  private static long queryContributorCount(Connection conn, long instanceId) throws SQLException {
    if (!L004WorldBossSnapshotStore.hasTable(conn, "wb_damage_log")) {
      return 0L;
    }
    String sql = "SELECT COUNT(*) FROM wb_damage_log WHERE instance_id=? AND total_damage>0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static PlayerDamageRecord queryPlayerDamageRecord(
      Connection conn, long instanceId, long characterId) throws SQLException {
    if (characterId <= 0L || !L004WorldBossSnapshotStore.hasTable(conn, "wb_damage_log")) {
      return new PlayerDamageRecord(0L, 0L);
    }
    String sql = "SELECT guild_id, total_damage FROM wb_damage_log"
        + " WHERE instance_id=? AND character_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, instanceId);
      ps.setLong(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new PlayerDamageRecord(rs.getLong(1), rs.getLong(2))
            : new PlayerDamageRecord(0L, 0L);
      }
    }
  }

  private static GuildSnapshotEntry findGuildInSnapshot(
      List<GuildSnapshotEntry> snapshot, long guildId) {
    if (guildId <= 0L) {
      return null;
    }
    for (GuildSnapshotEntry entry : snapshot) {
      if (entry.guildId() == guildId) {
        return entry;
      }
    }
    return null;
  }

  static long toDotNetTicks(long epochSeconds) {
    if (epochSeconds <= 0L) {
      return 0L;
    }
    return (epochSeconds + DOTNET_EPOCH_OFFSET_SECONDS) * 10_000_000L;
  }
}
