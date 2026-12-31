/* 【模块职责】只读实时聚合自动对战公开频道在线人数与活跃房间数，并执行 0xF9C3->0xDB71 防探测查询。
 * 【上游入口与下游输出】供 0xF9C3 路由接线调用；只读查询 p14_auto_room/p14_auto_seat/game_character 并通过 L006WireCodec 输出原生 pair 0xDB71 帧。
 * 【线程模型与不变量】全程零 DDL/零 DML，支持 SQLite 只读连接与 WAL 并发读；私密/测试/隐藏/幽灵房 100% 剔除。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改聚合 SQL 或过滤规则后，运行 L006AutoBattleChannelTest 回归。
 */

package org.jfzr.expansion.l006;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.expansion.l006.L006AutoBattleBroadcastCodec.ChannelEntry;
import org.jfzr.expansion.l006.L006ChannelCatalog.ChannelDefinition;
import org.jfzr.expansion.l006.L006ChannelRequestGuard.ChannelListRequest;
import org.jfzr.expansion.l006.L006ChannelRequestGuard.GuardResult;
import org.jfzr.expansion.l006.L006WireCodec.AutoBattleChannel;
import org.jfzr.protocol.Packet;

/** Read-only real-time auto-battle channel aggregator with anti-probing and rate-limit guards. */
public final class L006AutoBattleChannelService {
  private static final String REQUIRED_TABLES_SQL =
      "SELECT COUNT(*) FROM sqlite_master WHERE type='table' "
          + "AND name IN ('p14_auto_room','p14_auto_seat','game_character')";

  private static final String AGGREGATE_PUBLIC_ROOMS_SQL =
      """
      SELECT r.id, r.title, r.stage_id, r.owner_id,
             COUNT(DISTINCT live_seat.id) AS live_players
      FROM p14_auto_room r
      JOIN game_character owner_ch
        ON owner_ch.id = r.owner_id AND owner_ch.delete_at IS NULL
      JOIN p14_auto_seat owner_seat
        ON owner_seat.room_id = r.id
       AND owner_seat.seat = 0
       AND owner_seat.character_id = owner_ch.id
       AND owner_seat.account_id = owner_ch.account_id
      LEFT JOIN p14_auto_seat seat
        ON seat.room_id = r.id
      LEFT JOIN game_character live_seat
        ON live_seat.id = seat.character_id
       AND live_seat.account_id = seat.account_id
       AND live_seat.delete_at IS NULL
      WHERE r.owner_id > 0
        AND LTRIM(UPPER(r.title)) NOT LIKE 'TEST\\_%' ESCAPE '\\'
        AND LTRIM(UPPER(r.title)) NOT LIKE 'GM\\_%' ESCAPE '\\'
        AND LTRIM(UPPER(r.title)) NOT LIKE 'HIDDEN\\_%' ESCAPE '\\'
        AND LTRIM(UPPER(r.title)) NOT LIKE 'PRIVATE\\_%' ESCAPE '\\'
        AND LTRIM(UPPER(r.stage_id)) NOT LIKE 'TEST\\_%' ESCAPE '\\'
        AND LTRIM(UPPER(r.stage_id)) NOT LIKE 'GM\\_%' ESCAPE '\\'
        AND LTRIM(UPPER(r.stage_id)) NOT LIKE 'HIDDEN\\_%' ESCAPE '\\'
        AND LTRIM(UPPER(r.stage_id)) NOT LIKE 'PRIVATE\\_%' ESCAPE '\\'
      GROUP BY r.id, r.title, r.stage_id, r.owner_id
      """;

  public record ChannelSnapshot(
      int channelId,
      String channelName,
      int minCombatPower,
      int activePlayers,
      int activeRooms,
      int maxRooms) {
    public ChannelEntry toWireEntry() {
      return new ChannelEntry(
          channelId, channelName, minCombatPower, activePlayers, activeRooms, maxRooms);
    }

    public AutoBattleChannel toWireChannel() {
      return L006AutoBattleBroadcastCodec.toWireChannel(toWireEntry());
    }
  }

  public record ChannelQueryResult(
      boolean allowed,
      String rejectReason,
      List<ChannelSnapshot> channels,
      int totalChannels,
      int page,
      int pageSize,
      Packet s2cPacket) {
    public static ChannelQueryResult rejected(String reason) {
      return new ChannelQueryResult(false, reason, List.of(), 0, 0, 0, null);
    }
  }

  private static final class MutableCounts {
    int rooms;
    int players;
  }

  private final L006ChannelCatalog catalog;
  private final L006ChannelRequestGuard guard;

  public L006AutoBattleChannelService() {
    this(L006ChannelCatalog.defaultCatalog());
  }

  public L006AutoBattleChannelService(L006ChannelCatalog catalog) {
    this(catalog, new L006ChannelRequestGuard(catalog));
  }

  public L006AutoBattleChannelService(
      L006ChannelCatalog catalog, L006ChannelRequestGuard guard) {
    this.catalog = Objects.requireNonNull(catalog, "catalog");
    this.guard = Objects.requireNonNull(guard, "guard");
  }

  public ChannelQueryResult handleGetAutoBattleChannelList(
      P12WaveStateDao dao, int characterId, byte[] payload) {
    Objects.requireNonNull(dao, "dao");
    GuardResult guarded = guard.validateAndAcquire(characterId, payload);
    if (!guarded.allowed()) {
      return ChannelQueryResult.rejected(guarded.rejectReason());
    }
    return dao.runRead(connection -> executeReadOnlyQuery(connection, guarded.request()));
  }

  public ChannelQueryResult handleGetAutoBattleChannelList(
      Connection connection, int characterId, byte[] payload) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    GuardResult guarded = guard.validateAndAcquire(characterId, payload);
    if (!guarded.allowed()) {
      return ChannelQueryResult.rejected(guarded.rejectReason());
    }
    return executeReadOnlyQuery(connection, guarded.request());
  }

  public List<ChannelSnapshot> aggregatePublicChannels(Connection connection) throws SQLException {
    Objects.requireNonNull(connection, "connection");
    Map<Integer, MutableCounts> countsByChannel = new HashMap<>();
    if (hasRequiredTables(connection)) {
      accumulateLivePublicRooms(connection, countsByChannel);
    }
    List<ChannelSnapshot> snapshots = new ArrayList<>(catalog.channels().size());
    for (ChannelDefinition def : catalog.channels()) {
      MutableCounts counts = countsByChannel.get(def.channelId());
      int activePlayers = counts == null ? 0 : counts.players;
      int activeRooms = counts == null ? 0 : counts.rooms;
      snapshots.add(
          new ChannelSnapshot(
              def.channelId(),
              def.channelName(),
              def.minCombatPower(),
              activePlayers,
              activeRooms,
              def.maxRooms()));
    }
    return List.copyOf(snapshots);
  }

  private ChannelQueryResult executeReadOnlyQuery(
      Connection connection, ChannelListRequest request) throws SQLException {
    List<ChannelSnapshot> allPublic = aggregatePublicChannels(connection);
    List<ChannelSnapshot> filtered = filterChannels(allPublic, request);
    int offset = (request.page() - 1) * request.pageSize();
    if (request.page() > 1 && offset >= filtered.size()) {
      return ChannelQueryResult.rejected("page_out_of_bounds");
    }
    List<ChannelSnapshot> pageSlice = slicePage(filtered, offset, request.pageSize());
    List<ChannelEntry> wireEntries = new ArrayList<>(pageSlice.size());
    for (ChannelSnapshot snapshot : pageSlice) {
      wireEntries.add(snapshot.toWireEntry());
    }
    Packet packet = L006AutoBattleBroadcastCodec.encodeGetAutoBattleChannels(wireEntries);
    return new ChannelQueryResult(
        true, "", pageSlice, filtered.size(), request.page(), request.pageSize(), packet);
  }

  private List<ChannelSnapshot> filterChannels(
      List<ChannelSnapshot> allPublic, ChannelListRequest request) {
    List<ChannelSnapshot> matched = new ArrayList<>(allPublic.size());
    for (ChannelSnapshot snapshot : allPublic) {
      if (request.channelIdFilter() > 0 && snapshot.channelId() != request.channelIdFilter()) {
        continue;
      }
      if (snapshot.minCombatPower() < request.minCombatPower()
          || snapshot.minCombatPower() > request.maxCombatPower()) {
        continue;
      }
      matched.add(snapshot);
    }
    return List.copyOf(matched);
  }

  private static List<ChannelSnapshot> slicePage(
      List<ChannelSnapshot> items, int offset, int pageSize) {
    if (items.isEmpty() || offset >= items.size()) {
      return List.of();
    }
    int endExclusive = Math.min(items.size(), offset + pageSize);
    return List.copyOf(items.subList(offset, endExclusive));
  }

  private static boolean hasRequiredTables(Connection connection) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(REQUIRED_TABLES_SQL);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 3;
    }
  }

  private void accumulateLivePublicRooms(
      Connection connection, Map<Integer, MutableCounts> countsByChannel) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(AGGREGATE_PUBLIC_ROOMS_SQL);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String title = rs.getString(2);
        String stageId = rs.getString(3);
        int ownerId = rs.getInt(4);
        int livePlayers = Math.max(0, rs.getInt(5));
        if (livePlayers <= 0 || !catalog.isPublicRoom(title, stageId, ownerId, true)) {
          continue;
        }
        Integer channelId = catalog.channelIdForStage(stageId);
        if (channelId == null) {
          continue;
        }
        MutableCounts counts = countsByChannel.computeIfAbsent(channelId, k -> new MutableCounts());
        counts.rooms += 1;
        counts.players += livePlayers;
      }
    }
  }
}
