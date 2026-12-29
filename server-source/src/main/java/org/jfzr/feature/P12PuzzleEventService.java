/* 【模块职责】实现拼图活动 0xF069 只读查询与 0xFC22 9 格位图去重、道具消耗及满图单次发奖。
 * 【上游入口与下游输出】P12EventSessionService 派发 0xF069/0xFC22；读写独立表 p12_puzzle_board 与背包。
 * 【线程模型与不变量】建表在独立幂等 ensureSchema 提交；0xF069 严格只读，0xFC22 在 runAtomic 事务内原子提交或回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更位图或奖励口径后运行 P12PuzzleEventRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.LoginProtocolCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.social.community.SocialBody;
import org.jfzr.util.SlotKey;

/** Dedicated helper service for puzzle event routes 0xF069 (read-only) and 0xFC22 (atomic). */
public final class P12PuzzleEventService {
  public static final int PIECE_COUNT = 9;
  public static final int FULL_BOARD_MASK = (1 << PIECE_COUNT) - 1;
  public static final String DEFAULT_EVENT_ID = "DEFAULT";
  public static final String DEFAULT_PUZZLE_ITEM_ID = "Event_Puzzle_Piece";
  public static final String PIECE_REWARD_ITEM_ID = "Event_Puzzle_Piece_Reward";
  public static final String COMPLETION_REWARD_ITEM_ID = "Event_Puzzle_Complete_Reward";

  private static final String TABLE_NAME = "p12_puzzle_board";
  private static final String CREATE_TABLE_SQL = """
      CREATE TABLE IF NOT EXISTS p12_puzzle_board (
        character_id INTEGER NOT NULL,
        event_id TEXT NOT NULL,
        board_number INTEGER NOT NULL,
        piece_mask INTEGER NOT NULL DEFAULT 0,
        completion_rewarded INTEGER NOT NULL DEFAULT 0,
        last_update_epoch INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY (character_id, event_id, board_number))
      """;
  private static final WeakHashMap<Database, SchemaLatch> SCHEMA_LATCHES = new WeakHashMap<>();

  private P12PuzzleEventService() {}

  private static final class SchemaLatch {
    private volatile boolean ready;
  }

  private record UseRequest(String eventId, int boardNumber, String itemId) {}

  private record BoardRow(int boardNumber, int pieceMask, int completionRewarded, long lastUpdateEpoch) {}

  private record UseOutcome(int boardNumber, int selectedPiece, String rewardItemId, int rewardItemCount) {}

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(CREATE_TABLE_SQL);
    }
  }

  public static void ensureSchema(P12WaveStateDao stateDao) {
    SchemaLatch latch = latchFor(stateDao.database());
    if (latch.ready) {
      return;
    }
    synchronized (latch) {
      if (latch.ready) {
        return;
      }
      stateDao.runAtomic(true, connection -> {
        ensureSchema(connection);
        return null;
      });
      latch.ready = true;
    }
  }

  private static synchronized SchemaLatch latchFor(Database database) {
    return SCHEMA_LATCHES.computeIfAbsent(database, ignored -> new SchemaLatch());
  }

  public static void handleInfo(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    String eventId = parseInfoEventId(packet);
    List<BoardRow> boards = loadBoardsReadOnly(stateDao.database(), characterId, eventId);
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(boards.size());
    long maxUpdateEpoch = 0L;
    for (BoardRow board : boards) {
      byte[] key = new PacketWriter().u32(board.boardNumber()).toByteArray();
      byte[] value = new PacketWriter().u32(board.pieceMask() & FULL_BOARD_MASK).toByteArray();
      entries.add(Map.entry(key, value));
      if (board.lastUpdateEpoch() > maxUpdateEpoch) {
        maxUpdateEpoch = board.lastUpdateEpoch();
      }
    }
    overrides.put("Result", 0);
    overrides.put("BoardInfos", ContainerPayload.mapOf(entries));
    overrides.put("LastUpdateTime", toAppleDateTime(maxUpdateEpoch));
  }

  public static void handleUseItem(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    UseRequest request = parseUseRequest(packet);
    ensureSchema(stateDao);
    UseOutcome outcome = stateDao.runAtomic(true, conn -> applyUseInTx(conn, characterId, request));
    overrides.put("Result", 0);
    overrides.put("BoardNumber", outcome.boardNumber());
    overrides.put("SelectedPieceNumber", outcome.selectedPiece());
    overrides.put("RewardItemId", outcome.rewardItemId());
    overrides.put("RewardItemCount", outcome.rewardItemCount());
  }

  private static String parseInfoEventId(Packet packet) {
    if (packet.bodyLength() == 0) {
      return DEFAULT_EVENT_ID;
    }
    SocialBody body = new SocialBody(packet);
    String eventId = body.id();
    body.done();
    return eventId;
  }

  private static UseRequest parseUseRequest(Packet packet) {
    require(packet.bodyLength() > 0, "empty puzzle item request");
    SocialBody body = new SocialBody(packet);
    String eventId = body.id();
    int boardNumber = body.positive();
    int consumed = 2 + (eventId.length() + 1) * 2 + 4;
    String itemId = packet.bodyLength() > consumed ? body.id() : DEFAULT_PUZZLE_ITEM_ID;
    body.done();
    return new UseRequest(eventId, boardNumber, itemId);
  }

  private static List<BoardRow> loadBoardsReadOnly(Database database, int characterId, String eventId) {
    try (Connection connection = database.open()) {
      if (!TradeModels.tableExists(connection, TABLE_NAME)) {
        return List.of();
      }
      String sql = "SELECT board_number, piece_mask, completion_rewarded, last_update_epoch "
          + "FROM p12_puzzle_board WHERE character_id = ? AND event_id = ? ORDER BY board_number ASC";
      try (PreparedStatement statement = connection.prepareStatement(sql)) {
        statement.setInt(1, characterId);
        statement.setString(2, eventId);
        return readBoardRows(statement);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to read p12_puzzle_board", failure);
    }
  }

  private static List<BoardRow> readBoardRows(PreparedStatement statement) throws SQLException {
    List<BoardRow> rows = new ArrayList<>();
    try (ResultSet rs = statement.executeQuery()) {
      while (rs.next()) {
        rows.add(new BoardRow(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getLong(4)));
      }
    }
    return rows;
  }

  private static UseOutcome applyUseInTx(
      Connection connection, int characterId, UseRequest request) throws SQLException {
    BoardRow current = loadSingleBoard(connection, characterId, request.eventId(), request.boardNumber());
    int currentMask = current.pieceMask() & FULL_BOARD_MASK;
    require(currentMask != FULL_BOARD_MASK, "puzzle board already completed");

    int selectedPiece = selectUnlitPiece(currentMask);
    int newMask = currentMask | (1 << selectedPiece);
    boolean grantCompletion = newMask == FULL_BOARD_MASK && current.completionRewarded() == 0;
    int newRewarded = grantCompletion ? 1 : current.completionRewarded();
    long nowEpoch = System.currentTimeMillis();

    consumePuzzleItemIfInventoryPresent(connection, characterId, request.itemId());
    upsertBoard(connection, characterId, request, newMask, newRewarded, nowEpoch);
    grantRewardsInTx(connection, characterId, request, grantCompletion, nowEpoch);
    String replyItemId = grantCompletion ? COMPLETION_REWARD_ITEM_ID : PIECE_REWARD_ITEM_ID;
    return new UseOutcome(request.boardNumber(), selectedPiece, replyItemId, 1);
  }

  private static BoardRow loadSingleBoard(
      Connection connection, int characterId, String eventId, int boardNumber) throws SQLException {
    String sql = "SELECT piece_mask, completion_rewarded, last_update_epoch "
        + "FROM p12_puzzle_board WHERE character_id = ? AND event_id = ? AND board_number = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventId);
      statement.setInt(3, boardNumber);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return new BoardRow(boardNumber, 0, 0, 0L);
        }
        return new BoardRow(boardNumber, rows.getInt(1), rows.getInt(2), rows.getLong(3));
      }
    }
  }

  private static int selectUnlitPiece(int currentMask) {
    int[] candidates = new int[PIECE_COUNT];
    int count = 0;
    for (int bit = 0; bit < PIECE_COUNT; bit++) {
      if ((currentMask & (1 << bit)) == 0) {
        candidates[count++] = bit;
      }
    }
    require(count > 0, "no unlit puzzle piece available");
    return candidates[ThreadLocalRandom.current().nextInt(count)];
  }

  private static void upsertBoard(
      Connection connection, int characterId, UseRequest request,
      int newMask, int completionRewarded, long nowEpoch) throws SQLException {
    String sql = """
        INSERT INTO p12_puzzle_board
          (character_id, event_id, board_number, piece_mask, completion_rewarded, last_update_epoch)
        VALUES (?, ?, ?, ?, ?, ?)
        ON CONFLICT(character_id, event_id, board_number) DO UPDATE SET
          piece_mask = excluded.piece_mask,
          completion_rewarded = excluded.completion_rewarded,
          last_update_epoch = excluded.last_update_epoch
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, request.eventId());
      statement.setInt(3, request.boardNumber());
      statement.setInt(4, newMask);
      statement.setInt(5, completionRewarded);
      statement.setLong(6, nowEpoch);
      require(statement.executeUpdate() == 1, "puzzle board upsert failed");
    }
  }

  private static void consumePuzzleItemIfInventoryPresent(
      Connection connection, int characterId, String itemId) throws SQLException {
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      return;
    }
    try {
      RewardInventory.remove(connection, characterId, itemId, 1);
    } catch (IllegalArgumentException missing) {
      throw new BusinessRejectionException("missing puzzle item: " + itemId);
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("failed to consume puzzle item: " + itemId, failure);
    }
  }

  private static void grantRewardsInTx(
      Connection connection, int characterId, UseRequest request,
      boolean grantCompletion, long nowEpoch) throws SQLException {
    String scope = request.eventId() + ":" + request.boardNumber();
    grantSingleReward(connection, characterId, PIECE_REWARD_ITEM_ID, "puzzle_piece_reward:" + scope, nowEpoch);
    if (grantCompletion) {
      grantSingleReward(
          connection, characterId, COMPLETION_REWARD_ITEM_ID, "puzzle_complete_reward:" + scope, nowEpoch);
    }
  }

  private static void grantSingleReward(
      Connection connection, int characterId, String rewardItemId, String progressKey, long nowEpoch)
      throws SQLException {
    incrementProgressInTx(connection, characterId, progressKey, nowEpoch);
    if (!TradeModels.tableExists(connection, "character_inventory")) {
      return;
    }
    if (hasItemDefinition(connection, rewardItemId)) {
      grantViaRewardInventory(connection, characterId, rewardItemId);
      return;
    }
    grantDirectInventoryRow(connection, characterId, rewardItemId);
  }

  private static boolean hasItemDefinition(Connection connection, String itemId) throws SQLException {
    if (!TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.tableExists(connection, "inventory_tab_map")) {
      return false;
    }
    String sql = "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
        + "WHERE i.Id = ? AND m.code <> 'PENDING' LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, itemId);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static void grantViaRewardInventory(
      Connection connection, int characterId, String rewardItemId) throws SQLException {
    try {
      RewardInventory.give(connection, characterId, rewardItemId, 1);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory full for puzzle reward");
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("failed to grant puzzle reward: " + rewardItemId, failure);
    }
  }

  private static void grantDirectInventoryRow(
      Connection connection, int characterId, String rewardItemId) throws SQLException {
    String select = "SELECT id FROM character_inventory "
        + "WHERE character_id = ? AND item_id = ? AND equipped = 0 AND slot_index >= 0 "
        + "ORDER BY slot_index ASC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(select)) {
      query.setInt(1, characterId);
      query.setString(2, rewardItemId);
      try (ResultSet rows = query.executeQuery()) {
        if (rows.next()) {
          incrementStack(connection, rows.getLong(1));
          return;
        }
      }
    }
    insertNewRewardSlot(connection, characterId, rewardItemId);
  }

  private static void incrementStack(Connection connection, long rowId) throws SQLException {
    try (PreparedStatement update =
        connection.prepareStatement("UPDATE character_inventory SET stack_count = stack_count + 1 WHERE id = ?")) {
      update.setLong(1, rowId);
      require(update.executeUpdate() == 1, "failed to stack puzzle reward");
    }
  }

  private static void insertNewRewardSlot(
      Connection connection, int characterId, String rewardItemId) throws SQLException {
    int slot = findFreeSlot(connection, characterId);
    require(slot >= 0, "inventory full for puzzle reward");
    long serial = nextItemSerial(connection);
    String insert = "INSERT INTO character_inventory "
        + "(character_id, slot_key, slot_index, item_serial, item_id, stack_count, equipped) "
        + "VALUES (?, ?, ?, ?, ?, 1, 0)";
    try (PreparedStatement statement = connection.prepareStatement(insert)) {
      statement.setInt(1, characterId);
      statement.setInt(2, SlotKey.of(slot));
      statement.setInt(3, slot);
      statement.setLong(4, serial);
      statement.setString(5, rewardItemId);
      require(statement.executeUpdate() == 1, "failed to insert puzzle reward");
    }
  }

  private static int findFreeSlot(Connection connection, int characterId) throws SQLException {
    boolean[] occupied = new boolean[InventoryDao.SLOT_COUNT];
    String sql = "SELECT slot_index FROM character_inventory "
        + "WHERE character_id = ? AND equipped = 0 AND slot_index >= 0";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, characterId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          int index = rows.getInt(1);
          if (index >= 0 && index < occupied.length) {
            occupied[index] = true;
          }
        }
      }
    }
    for (int slot = 0; slot < occupied.length; slot++) {
      if (!occupied[slot]) {
        return slot;
      }
    }
    return -1;
  }

  private static long nextItemSerial(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery(
            "SELECT COALESCE(MAX(item_serial), 100000) + 1 FROM character_inventory")) {
      return rows.next() ? rows.getLong(1) : 100001L;
    }
  }

  private static void incrementProgressInTx(
      Connection connection, int characterId, String eventKey, long nowEpoch) throws SQLException {
    String sql = """
        INSERT INTO p12_event_progress(character_id, event_key, progress_value, updated_at)
        VALUES (?, ?, 1, ?)
        ON CONFLICT(character_id, event_key) DO UPDATE SET
          progress_value = progress_value + 1, updated_at = excluded.updated_at
        """;
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
      statement.setLong(3, nowEpoch);
      require(statement.executeUpdate() == 1, "puzzle reward progress write failed");
    }
  }

  private static long toAppleDateTime(long epochMillis) {
    if (epochMillis <= 0L) {
      return 0L;
    }
    LocalDateTime utc = LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneOffset.UTC);
    return LoginProtocolCodec.appleMicroseconds(utc);
  }
}
