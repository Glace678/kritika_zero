/* 【模块职责】持久化免费对战房间、双方席位、卡牌和对旧版会话表的状态投影。
 * 【上游入口与下游输出】AutoBattleRooms 与 CardSelection 经 DAO 的 runAtomic 调用；不触及货币与背包。
 * 【线程模型与不变量】同一事务连接；角色和格子各自唯一。离开与解散清除关联行，不递增通关数。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更级联或约束后重跑 ZenithSocialRegression 的并发与回滚用例。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import org.jfzr.social.community.CommunityIdentity;

final class RoomSql {
  static final String PHASE_LOBBY = "LOBBY";
  static final String PHASE_CARD_SELECT = "CARD_SELECT";
  static final String PHASE_BATTLE_ACTIVE = "BATTLE_ACTIVE";
  static final long CARD_SELECT_TIMEOUT_MS = 60_000L;
  static final long POSITION_TIMEOUT_MS = 30_000L;

  private static volatile long cardSelectTimeoutOverrideMs = 0L;
  private static volatile long positionTimeoutOverrideMs = 0L;

  static long cardSelectTimeoutMs() {
    long override = cardSelectTimeoutOverrideMs;
    if (override > 0L) {
      return override;
    }
    return readTimeoutProperty("jfzr.autobattle.cardSelectTimeoutMs", CARD_SELECT_TIMEOUT_MS);
  }

  static long positionTimeoutMs() {
    long override = positionTimeoutOverrideMs;
    if (override > 0L) {
      return override;
    }
    return readTimeoutProperty("jfzr.autobattle.positionTimeoutMs", POSITION_TIMEOUT_MS);
  }

  static void setTimeoutOverridesForTest(long cardSelectMs, long positionMs) {
    cardSelectTimeoutOverrideMs = Math.max(0L, cardSelectMs);
    positionTimeoutOverrideMs = Math.max(0L, positionMs);
  }

  private static long readTimeoutProperty(String key, long fallback) {
    String raw = System.getProperty(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    try {
      long parsed = Long.parseLong(raw.trim());
      return parsed > 0L ? parsed : fallback;
    } catch (NumberFormatException ignored) {
      return fallback;
    }
  }

  private static final String ROOMS = """
      CREATE TABLE IF NOT EXISTS p14_auto_room(
        id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND 2147483647),
        title TEXT NOT NULL,stage_id TEXT NOT NULL,owner_id INTEGER NOT NULL UNIQUE,
        cost INTEGER NOT NULL CHECK(cost=0),
        phase TEXT NOT NULL DEFAULT 'LOBBY',
        round_no INTEGER NOT NULL DEFAULT 1,
        battle_nonce TEXT NOT NULL DEFAULT '',
        next_round_actor_id INTEGER NOT NULL DEFAULT 0,
        phase_deadline_at INTEGER NOT NULL DEFAULT 0)
      """;
  private static final String SEATS = """
      CREATE TABLE IF NOT EXISTS p14_auto_seat(
        character_id INTEGER PRIMARY KEY,account_id INTEGER NOT NULL,
        room_id INTEGER NOT NULL REFERENCES p14_auto_room(id) ON DELETE CASCADE,
        seat INTEGER NOT NULL CHECK(seat IN(0,1)),state TEXT NOT NULL,
        UNIQUE(room_id,seat),UNIQUE(room_id,account_id))
      """;
  private static final String CARDS = """
      CREATE TABLE IF NOT EXISTS p14_auto_card(
        character_id INTEGER NOT NULL REFERENCES p14_auto_seat(character_id) ON DELETE CASCADE,
        card_id TEXT NOT NULL, pos_x INTEGER NOT NULL, pos_y INTEGER NOT NULL,
        PRIMARY KEY(character_id,card_id),UNIQUE(character_id,pos_x,pos_y))
      """;

  interface Read<T> {
    T row(ResultSet rows) throws SQLException;
  }

  record Seat(int character, long account, String name, int level, String state, boolean owner) {}
  record Room(
      int number,
      String stage,
      String title,
      int cost,
      String phase,
      int roundNo,
      String battleNonce,
      int nextRoundActorId,
      long phaseDeadlineAt,
      List<Seat> seats) {
    Seat member(CommunityIdentity player) {
      for (Seat seat : seats) {
        if (seat.character == player.characterId() && seat.account == player.accountId()) {
          return seat;
        }
      }
      throw new org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException("not a room member");
    }

    Seat guest() {
      require(seats.size() == 2 && !seats.getLast().owner, "no second player");
      return seats.getLast();
    }
  }

  private final Connection connection;
  private final Map<Integer, String> projection = new HashMap<>();

  Map<Integer, String> changes() {
    return Map.copyOf(projection);
  }

  RoomSql(Connection connection) throws SQLException {
    this.connection = connection;
    try (Statement statement = connection.createStatement()) {
      statement.execute(ROOMS);
      statement.execute(SEATS);
      statement.execute(CARDS);
    }
    ensureRoomColumns(connection);
  }

  private static void ensureRoomColumns(Connection connection) throws SQLException {
    boolean hasPhase = hasRoomColumn(connection, "phase");
    boolean hasRoundNo = hasRoomColumn(connection, "round_no");
    boolean hasBattleNonce = hasRoomColumn(connection, "battle_nonce");
    boolean hasNextRoundActor = hasRoomColumn(connection, "next_round_actor_id");
    boolean hasPhaseDeadline = hasRoomColumn(connection, "phase_deadline_at");
    if (hasPhase && hasRoundNo && hasBattleNonce && hasNextRoundActor && hasPhaseDeadline) {
      return;
    }
    try (Statement statement = connection.createStatement()) {
      if (!hasPhase) {
        statement.execute("ALTER TABLE p14_auto_room ADD COLUMN phase TEXT NOT NULL DEFAULT 'LOBBY'");
      }
      if (!hasRoundNo) {
        statement.execute("ALTER TABLE p14_auto_room ADD COLUMN round_no INTEGER NOT NULL DEFAULT 1");
      }
      if (!hasBattleNonce) {
        statement.execute("ALTER TABLE p14_auto_room ADD COLUMN battle_nonce TEXT NOT NULL DEFAULT ''");
      }
      if (!hasNextRoundActor) {
        statement.execute(
            "ALTER TABLE p14_auto_room ADD COLUMN next_round_actor_id INTEGER NOT NULL DEFAULT 0");
      }
      if (!hasPhaseDeadline) {
        statement.execute(
            "ALTER TABLE p14_auto_room ADD COLUMN phase_deadline_at INTEGER NOT NULL DEFAULT 0");
      }
    }
  }

  static boolean hasRoomColumn(Connection connection, String columnName) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement("PRAGMA table_info(p14_auto_room)");
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        if (columnName.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static String normalizePhase(String phase) {
    return phase == null || phase.isBlank() ? PHASE_LOBBY : phase;
  }

  private static String normalizeNonce(String nonce) {
    return nonce == null ? "" : nonce;
  }

  void change(String sql, Object... args) throws SQLException {
    require(update(sql, args) == 1, "unmatched room transition");
  }

  int update(String sql, Object... args) throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      bind(statement, args);
      return statement.executeUpdate();
    }
  }

  <T> List<T> read(String sql, Read<T> mapper, Object... args) throws SQLException {
    List<T> values = new ArrayList<>();
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      bind(statement, args);
      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          values.add(mapper.row(rows));
        }
      }
    }
    return List.copyOf(values);
  }

  private static void bind(PreparedStatement statement, Object[] args) throws SQLException {
    for (int index = 0; index < args.length; index++) {
      statement.setObject(index + 1, args[index]);
    }
  }

  int scalar(String sql, Object... args) throws SQLException {
    var values = read(sql, rows -> rows.getInt(1), args);
    require(values.size() == 1, "unexpected room count");
    return values.getFirst();
  }

  void requireFree(int character) throws SQLException {
    purgeDeletedOwnerRoomForCharacter(character);
    String sql = "SELECT count(*) FROM p14_auto_seat WHERE character_id=?";
    require(scalar(sql, character) == 0, "already seated");
  }

  Room current(CommunityIdentity player) throws SQLException {
    purgeDeletedOwnerRoomForCharacter(player.characterId());
    String sql = "SELECT room_id FROM p14_auto_seat WHERE character_id=? AND account_id=?";
    Room room = room(scalar(sql, player.characterId(), player.accountId()));
    room.member(player);
    return room;
  }

  Room findCurrent(CommunityIdentity player) throws SQLException {
    purgeDeletedOwnerRoomForCharacter(player.characterId());
    String sql = "SELECT room_id FROM p14_auto_seat WHERE character_id=? AND account_id=?";
    List<Integer> roomIds = read(sql, rows -> rows.getInt(1), player.characterId(), player.accountId());
    if (roomIds.isEmpty()) {
      return null;
    }
    Room room = room(roomIds.getFirst());
    room.member(player);
    return room;
  }

  Room room(int number) throws SQLException {
    require(!purgeDeletedOwnerRoom(number), "no live owner");
    purgeDeletedGuests(number);
    String members = """
        SELECT s.character_id,s.account_id,ch.name,ch.level,s.state,s.seat FROM p14_auto_seat s
        JOIN game_character ch ON ch.id=s.character_id AND ch.account_id=s.account_id
        WHERE s.room_id=? AND ch.delete_at IS NULL ORDER BY s.seat
        """;
    List<Seat> seats = read(members, rows -> new Seat(rows.getInt(1), rows.getLong(2),
        rows.getString(3), rows.getInt(4), rows.getString(5), rows.getInt(6) == 0), number);
    require(!seats.isEmpty() && seats.getFirst().owner, "no live owner");
    String query =
        "SELECT stage_id,title,cost,phase,round_no,battle_nonce,next_round_actor_id,phase_deadline_at FROM p14_auto_room WHERE id=? AND owner_id=?";
    var rooms = read(query, rows -> new Room(number, rows.getString(1), rows.getString(2),
        rows.getInt(3), normalizePhase(rows.getString(4)), Math.max(1, rows.getInt(5)),
        normalizeNonce(rows.getString(6)), Math.max(0, rows.getInt(7)),
        Math.max(0L, rows.getLong(8)), seats),
        number, seats.getFirst().character);
    require(rooms.size() == 1, "room identity mismatch");
    return rooms.getFirst();
  }

  boolean purgeDeletedOwnerRoomForCharacter(int characterId) throws SQLException {
    List<Integer> roomIds = read(
        "SELECT room_id FROM p14_auto_seat WHERE character_id=?",
        rows -> rows.getInt(1), characterId);
    if (roomIds.isEmpty()) {
      return false;
    }
    return purgeDeletedOwnerRoom(roomIds.getFirst());
  }

  boolean purgeDeletedOwnerRoom(int roomId) throws SQLException {
    String checkSql = """
        SELECT r.stage_id
        FROM p14_auto_room r
        LEFT JOIN game_character ch ON ch.id = r.owner_id
        WHERE r.id = ? AND (ch.id IS NULL OR ch.delete_at IS NOT NULL)
        """;
    List<String> deadStages = read(checkSql, rows -> rows.getString(1), roomId);
    if (deadStages.isEmpty()) {
      return false;
    }
    String stageId = deadStages.getFirst();
    String liveSeatsSql = """
        SELECT s.character_id FROM p14_auto_seat s
        JOIN game_character ch ON ch.id=s.character_id AND ch.account_id=s.account_id
        WHERE s.room_id=? AND ch.delete_at IS NULL
        """;
    for (int liveCharacter : read(liveSeatsSql, rows -> rows.getInt(1), roomId)) {
      project(liveCharacter, stageId, "LEFT");
    }
    update("DELETE FROM p14_auto_room WHERE id=?", roomId);
    return true;
  }

  void updatePhase(int roomId, String phase, long phaseDeadlineAt) throws SQLException {
    change("UPDATE p14_auto_room SET phase=?,phase_deadline_at=? WHERE id=?",
        phase, Math.max(0L, phaseDeadlineAt), roomId);
  }

  void updatePhaseDeadline(int roomId, long phaseDeadlineAt) throws SQLException {
    change("UPDATE p14_auto_room SET phase_deadline_at=? WHERE id=?",
        Math.max(0L, phaseDeadlineAt), roomId);
  }

  void updateRoomState(
      int roomId, String phase, int roundNo, String battleNonce, long phaseDeadlineAt)
      throws SQLException {
    change(
        "UPDATE p14_auto_room SET phase=?,round_no=?,battle_nonce=?,next_round_actor_id=0,phase_deadline_at=? WHERE id=?",
        phase, roundNo, battleNonce, Math.max(0L, phaseDeadlineAt), roomId);
  }

  void updateRoomState(int roomId, String phase, int roundNo, String battleNonce) throws SQLException {
    updateRoomState(roomId, phase, roundNo, battleNonce, 0L);
  }

  void updateRoomState(int roomId, String phase, int roundNo, long phaseDeadlineAt)
      throws SQLException {
    change("UPDATE p14_auto_room SET phase=?,round_no=?,next_round_actor_id=0,phase_deadline_at=? WHERE id=?",
        phase, roundNo, Math.max(0L, phaseDeadlineAt), roomId);
  }

  void updateRoomState(int roomId, String phase, int roundNo) throws SQLException {
    updateRoomState(roomId, phase, roundNo, 0L);
  }

  void updateNextRoundActor(int roomId, int actorCharacterId) throws SQLException {
    change("UPDATE p14_auto_room SET next_round_actor_id=? WHERE id=?", actorCharacterId, roomId);
  }
  private void purgeDeletedGuests(int roomId) throws SQLException {
    String sql = """
        DELETE FROM p14_auto_seat
        WHERE room_id=? AND seat=1 AND EXISTS(
          SELECT 1 FROM game_character ch
          WHERE ch.id=p14_auto_seat.character_id AND ch.delete_at IS NOT NULL)
        """;
    update(sql, roomId);
  }

  void enter(CommunityIdentity player, int number, boolean owner) throws SQLException {
    String sql = """
        INSERT INTO p14_auto_seat(character_id,account_id,room_id,seat,state) VALUES(?,?,?,?,'WAITING')
        ON CONFLICT DO NOTHING
        """;
    change(sql, player.characterId(), player.accountId(), number, owner ? 0 : 1);
  }

  void state(int character, String state) throws SQLException {
    change("UPDATE p14_auto_seat SET state=? WHERE character_id=?", state, character);
  }

  record Receipt(int rounds, int ownerId, int winnerId, int winnerGold, int loserGold) {}

  record PendingReceipt(int characterId, int battleId, int roomId, boolean owner) {}

  private static final int BASE_RATING = 1000;
  static final long GOLD_COOLDOWN_MS = 60_000L;
  static final int DAILY_GOLD_MATCH_LIMIT = 10;
  private static final long DAY_MS = 86_400_000L;
  static final long PAIR_RATING_COOLDOWN_MS = 60_000L;
  static final int DAILY_PAIR_RATED_LIMIT = 3;
  static final int DAILY_PAIR_FORFEIT_RATED_LIMIT = 1;

  static void ensureBattleSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_auto_rating ("
              + "character_id INTEGER PRIMARY KEY, rating INTEGER NOT NULL DEFAULT 1000,"
              + "wins INTEGER NOT NULL DEFAULT 0, losses INTEGER NOT NULL DEFAULT 0,"
              + "updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_auto_battle_log ("
              + "battle_id INTEGER PRIMARY KEY AUTOINCREMENT, room_id INTEGER NOT NULL,"
              + "stage_id TEXT NOT NULL, owner_id INTEGER NOT NULL, guest_id INTEGER NOT NULL,"
              + "winner_id INTEGER NOT NULL, loser_id INTEGER NOT NULL, seed_hex TEXT NOT NULL,"
              + "rounds INTEGER NOT NULL, owner_power INTEGER NOT NULL, guest_power INTEGER NOT NULL,"
              + "owner_rating_delta INTEGER NOT NULL, guest_rating_delta INTEGER NOT NULL,"
              + "winner_reward_gold INTEGER NOT NULL, loser_reward_gold INTEGER NOT NULL,"
              + "settled_at INTEGER NOT NULL, rated INTEGER NOT NULL DEFAULT 1)");
      if (!hasColumn(conn, "p14_auto_battle_log", "rated")) {
        st.execute("ALTER TABLE p14_auto_battle_log ADD COLUMN rated INTEGER NOT NULL DEFAULT 1");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_auto_pending_receipt ("
              + "character_id INTEGER PRIMARY KEY, battle_id INTEGER NOT NULL,"
              + "room_id INTEGER NOT NULL, is_owner INTEGER NOT NULL, created_at INTEGER NOT NULL)");
    }
  }

  private static boolean hasColumn(Connection conn, String table, String column) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString(2))) {
          return true;
        }
      }
      return false;
    }
  }

  static boolean canScorePair(Connection conn, int charA, int charB, boolean forfeit, long now)
      throws SQLException {
    long accA = loadAccountId(conn, charA);
    long accB = loadAccountId(conn, charB);
    boolean byAccount = accA > 0 && accB > 0;
    long dayStart = now - Math.floorMod(now, DAY_MS);
    String forfeitFilter = forfeit
        ? " AND l.seed_hex IN ('forfeit', 'FORFEIT_DISCONNECT', 'FORFEIT_TIMEOUT')" : "";
    String sql = byAccount
        ? "SELECT COALESCE(MAX(l.settled_at),0),"
            + " COALESCE(SUM(CASE WHEN l.settled_at>=? THEN 1 ELSE 0 END),0)"
            + " FROM p14_auto_battle_log l"
            + " JOIN game_character co ON co.id=l.owner_id"
            + " JOIN game_character cg ON cg.id=l.guest_id"
            + " WHERE l.rated=1"
            + " AND ((co.account_id=? AND cg.account_id=?) OR (co.account_id=? AND cg.account_id=?))"
            + forfeitFilter
        : "SELECT COALESCE(MAX(l.settled_at),0),"
            + " COALESCE(SUM(CASE WHEN l.settled_at>=? THEN 1 ELSE 0 END),0)"
            + " FROM p14_auto_battle_log l"
            + " WHERE l.rated=1"
            + " AND ((l.owner_id=? AND l.guest_id=?) OR (l.owner_id=? AND l.guest_id=?))"
            + forfeitFilter;
    long idA = byAccount ? accA : charA;
    long idB = byAccount ? accB : charB;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, dayStart);
      ps.setLong(2, idA);
      ps.setLong(3, idB);
      ps.setLong(4, idB);
      ps.setLong(5, idA);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return true;
        }
        long lastSettledAt = rs.getLong(1);
        int dailyCount = rs.getInt(2);
        if (lastSettledAt > 0 && now - lastSettledAt < PAIR_RATING_COOLDOWN_MS) {
          return false;
        }
        int dailyLimit = forfeit ? DAILY_PAIR_FORFEIT_RATED_LIMIT : DAILY_PAIR_RATED_LIMIT;
        return dailyCount < dailyLimit;
      }
    }
  }

  private static long loadAccountId(Connection conn, int characterId) throws SQLException {
    if (!org.jfzr.economy.TradeModels.columnExists(conn, "game_character", "account_id")) {
      return 0L;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private boolean hasTable(String tableName) throws SQLException {
    return !read("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
        rs -> rs.getInt(1), tableName).isEmpty();
  }

  void savePendingReceipt(int characterId, int battleId, int roomId, boolean owner, long now)
      throws SQLException {
    ensureBattleSchema(connection);
    String sql = """
        INSERT INTO p14_auto_pending_receipt(character_id,battle_id,room_id,is_owner,created_at)
        VALUES(?,?,?,?,?)
        ON CONFLICT(character_id) DO UPDATE SET
          battle_id=excluded.battle_id,
          room_id=excluded.room_id,
          is_owner=excluded.is_owner,
          created_at=excluded.created_at
        """;
    update(sql, characterId, battleId, roomId, owner ? 1 : 0, now);
  }

  PendingReceipt findPendingReceipt(int characterId) throws SQLException {
    if (!hasTable("p14_auto_pending_receipt")) {
      return null;
    }
    String sql = "SELECT battle_id,room_id,is_owner FROM p14_auto_pending_receipt WHERE character_id=?";
    List<PendingReceipt> rows = read(sql,
        rs -> new PendingReceipt(characterId, rs.getInt(1), rs.getInt(2), rs.getInt(3) != 0),
        characterId);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  boolean hasPendingReceipt(int characterId) throws SQLException {
    return findPendingReceipt(characterId) != null;
  }

  void deletePendingReceipt(int characterId) throws SQLException {
    if (!hasTable("p14_auto_pending_receipt")) {
      return;
    }
    update("DELETE FROM p14_auto_pending_receipt WHERE character_id=?", characterId);
  }

  static int loadRating(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT rating FROM p14_auto_rating WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : BASE_RATING;
      }
    }
  }

  int cappedGold(int characterId, int baseGold, long now) throws SQLException {
    if (baseGold <= 0) {
      return 0;
    }
    long accountId = loadAccountId(connection, characterId);
    boolean byAccount = accountId > 0;
    long filterId = byAccount ? accountId : characterId;
    String recentSql = byAccount
        ? "SELECT COALESCE(MAX(l.settled_at),0) FROM p14_auto_battle_log l"
            + " LEFT JOIN game_character cw ON cw.id=l.winner_id"
            + " LEFT JOIN game_character cl ON cl.id=l.loser_id"
            + " WHERE (cw.account_id=? AND l.winner_reward_gold>0)"
            + " OR (cl.account_id=? AND l.loser_reward_gold>0)"
        : "SELECT COALESCE(MAX(settled_at),0) FROM p14_auto_battle_log"
            + " WHERE (winner_id=? AND winner_reward_gold>0) OR (loser_id=? AND loser_reward_gold>0)";
    List<Long> last = read(recentSql, rs -> rs.getLong(1), filterId, filterId);
    if (!last.isEmpty() && last.getFirst() > 0 && now - last.getFirst() < GOLD_COOLDOWN_MS) {
      return 0;
    }
    long dayStart = now - Math.floorMod(now, DAY_MS);
    String dailySql = byAccount
        ? "SELECT count(*) FROM p14_auto_battle_log l"
            + " LEFT JOIN game_character cw ON cw.id=l.winner_id"
            + " LEFT JOIN game_character cl ON cl.id=l.loser_id"
            + " WHERE l.settled_at>=?"
            + " AND ((cw.account_id=? AND l.winner_reward_gold>0)"
            + " OR (cl.account_id=? AND l.loser_reward_gold>0))"
        : "SELECT count(*) FROM p14_auto_battle_log WHERE settled_at>=?"
            + " AND ((winner_id=? AND winner_reward_gold>0) OR (loser_id=? AND loser_reward_gold>0))";
    if (scalar(dailySql, dayStart, filterId, filterId) >= DAILY_GOLD_MATCH_LIMIT) {
      return 0;
    }
    return baseGold;
  }

  Receipt loadReceipt(int battleId, int roomId, int characterId) throws SQLException {
    String sql = "SELECT rounds,owner_id,winner_id,winner_reward_gold,loser_reward_gold"
        + " FROM p14_auto_battle_log WHERE battle_id=? AND room_id=? AND (owner_id=? OR guest_id=?)";
    List<Receipt> rows = read(sql, rs -> new Receipt(
        rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5)),
        battleId, roomId, characterId, characterId);
    require(rows.size() == 1, "settlement receipt missing");
    return rows.getFirst();
  }

  int consumePendingReceipt(int characterId, int battleId) throws SQLException {
    return update(
        "DELETE FROM p14_auto_pending_receipt WHERE character_id=? AND battle_id=?",
        characterId, battleId);
  }

  static int consumePendingReceipt(Connection conn, int characterId, int battleId)
      throws SQLException {
    String sql = "DELETE FROM p14_auto_pending_receipt WHERE character_id=? AND battle_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, battleId);
      return ps.executeUpdate();
    }
  }

  String characterName(int characterId) throws SQLException {
    List<String> names = read("SELECT name FROM game_character WHERE id=?",
        rs -> rs.getString(1), characterId);
    return names.isEmpty() ? "" : names.getFirst();
  }

  int persistOutcome(
      Room room, Seat owner, Seat guest, AutoBattleRooms.BattleOutcome out,
      long now, boolean grantProgression, boolean rated) throws SQLException {
    int battleId = insertBattleLog(connection, room.number(), room.stage(), owner.character(),
        guest.character(), out, now, rated);
    if (rated) {
      upsertRating(connection, owner.character(), out.ownerRatingDelta(), out.winnerId() == owner.character(), now);
      upsertRating(connection, guest.character(), out.guestRatingDelta(), out.winnerId() == guest.character(), now);
    }
    if (out.winnerRewardGold() > 0) {
      update("UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=2147483647",
          out.winnerRewardGold(), out.winnerId(), out.winnerRewardGold());
    }
    if (out.loserRewardGold() > 0) {
      update("UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=2147483647",
          out.loserRewardGold(), out.loserId(), out.loserRewardGold());
    }
    if (grantProgression) {
      if (rated) {
        update(
            "INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)"
                + " VALUES(?,'autobattle_clears','SETTLED',1,?) ON CONFLICT(character_id,state_key)"
                + " DO UPDATE SET state_value='SETTLED',level_value=level_value+1,updated_at=excluded.updated_at",
            out.winnerId(), now);
      }
      project(out.winnerId(), room.stage(), "SETTLED_WIN");
      if (rated) {
        update(
            "UPDATE p12_autobattle_session SET clear_count=COALESCE((SELECT level_value FROM"
                + " p12_progression_state WHERE character_id=? AND state_key='autobattle_clears'),0),"
                + " updated_at=? WHERE character_id=?",
            out.winnerId(), now, out.winnerId());
      }
      project(out.loserId(), room.stage(), "SETTLED_LOSS");
    }
    return battleId;
  }

  static void recordForfeitOutcome(
      Connection conn, int roomId, String stageId, int ownerId, int guestId,
      AutoBattleRooms.BattleOutcome out, long now, boolean rated) throws SQLException {
    insertBattleLog(conn, roomId, stageId, ownerId, guestId, out, now, rated);
    if (rated) {
      upsertRating(conn, ownerId, out.ownerRatingDelta(), out.winnerId() == ownerId, now);
      upsertRating(conn, guestId, out.guestRatingDelta(), out.winnerId() == guestId, now);
    }
  }

  static int insertBattleLog(
      Connection conn, int roomId, String stageId, int ownerId, int guestId,
      AutoBattleRooms.BattleOutcome out, long now, boolean rated) throws SQLException {
    String logSql =
        "INSERT INTO p14_auto_battle_log(room_id,stage_id,owner_id,guest_id,winner_id,loser_id,"
            + "seed_hex,rounds,owner_power,guest_power,owner_rating_delta,guest_rating_delta,"
            + "winner_reward_gold,loser_reward_gold,settled_at,rated)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING battle_id";
    try (PreparedStatement ps = conn.prepareStatement(logSql)) {
      bind(ps, new Object[] {
          roomId, stageId, ownerId, guestId, out.winnerId(), out.loserId(),
          out.seedHex(), out.rounds(), out.ownerPower(), out.guestPower(),
          out.ownerRatingDelta(), out.guestRatingDelta(),
          out.winnerRewardGold(), out.loserRewardGold(), now, rated ? 1 : 0});
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "battle log insert returned no id");
        return rs.getInt(1);
      }
    }
  }

  static void upsertRating(Connection conn, int characterId, int delta, boolean won, long now)
      throws SQLException {
    String sql =
        "INSERT INTO p14_auto_rating(character_id,rating,wins,losses,updated_at) VALUES(?,?,?,?,?)"
            + " ON CONFLICT(character_id) DO UPDATE SET rating=max(0,rating+excluded.rating-?),"
            + "wins=wins+excluded.wins,losses=losses+excluded.losses,updated_at=excluded.updated_at";
    int next = Math.max(0, BASE_RATING + delta);
    int wins = won ? 1 : 0;
    int losses = won ? 0 : 1;
    execUpdate(conn, sql, characterId, next, wins, losses, now, BASE_RATING);
  }

  void project(int character, String stage, String status) throws SQLException {
    String sql = """
        INSERT INTO p12_autobattle_session(character_id,stage_id,status,clear_count,updated_at)
        VALUES(?,?,?,COALESCE((SELECT level_value FROM p12_progression_state
          WHERE character_id=? AND state_key='autobattle_clears'),0),?)
        ON CONFLICT(character_id) DO UPDATE SET stage_id=excluded.stage_id,
          status=excluded.status,updated_at=excluded.updated_at
        """;
    change(sql, character, stage, status, character, System.currentTimeMillis());
    projection.put(character, status);
  }

  record SeatSnapshot(int characterId, int roomId, int seat, String state) {}

  record RoomMeta(String stageId, int ownerId, String phase, int roundNo, long phaseDeadlineAt) {}

  static SeatSnapshot findSeat(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT room_id, seat, state FROM p14_auto_seat WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new SeatSnapshot(characterId, rs.getInt(1), rs.getInt(2), rs.getString(3));
      }
    }
  }

  static RoomMeta loadRoomMeta(Connection conn, int roomId) throws SQLException {
    String phaseExpr = hasRoomColumn(conn, "phase") ? "COALESCE(phase, 'LOBBY')" : "'LOBBY'";
    String roundExpr = hasRoomColumn(conn, "round_no") ? "COALESCE(round_no, 1)" : "1";
    String deadlineExpr = hasRoomColumn(conn, "phase_deadline_at")
        ? "COALESCE(phase_deadline_at, 0)" : "0";
    String sql = "SELECT stage_id, owner_id, " + phaseExpr + ", " + roundExpr + ", " + deadlineExpr
        + " FROM p14_auto_room WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next()
            ? new RoomMeta(
                rs.getString(1),
                rs.getInt(2),
                normalizePhase(rs.getString(3)),
                Math.max(1, rs.getInt(4)),
                Math.max(0L, rs.getLong(5)))
            : null;
      }
    }
  }

  static List<SeatSnapshot> loadRoomSeats(Connection conn, int roomId) throws SQLException {
    List<SeatSnapshot> out = new ArrayList<>();
    String sql = "SELECT character_id, seat, state FROM p14_auto_seat WHERE room_id=? ORDER BY seat ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roomId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new SeatSnapshot(rs.getInt(1), roomId, rs.getInt(2), rs.getString(3)));
        }
      }
    }
    return out;
  }

  static void projectSession(Connection conn, int characterId, String stageId, String status, long now)
      throws SQLException {
    String sql = """
        INSERT INTO p12_autobattle_session(character_id,stage_id,status,clear_count,updated_at)
        VALUES(?,?,?,COALESCE((SELECT level_value FROM p12_progression_state
          WHERE character_id=? AND state_key='autobattle_clears'),0),?)
        ON CONFLICT(character_id) DO UPDATE SET stage_id=excluded.stage_id,
          status=excluded.status,updated_at=excluded.updated_at
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, stageId);
      ps.setString(3, status);
      ps.setInt(4, characterId);
      ps.setLong(5, now);
      ps.executeUpdate();
    }
  }

  static void execUpdate(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bind(ps, args);
      ps.executeUpdate();
    }
  }

  static boolean hasRoomSchema(Connection connection) throws SQLException {
    String sql =
        "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('p14_auto_room','p14_auto_seat')";
    try (PreparedStatement ps = connection.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() && rs.getInt(1) == 2;
    }
  }

  static int countPublicRooms(Connection connection, boolean includeFull) throws SQLException {
    String sql = """
        SELECT COUNT(*)
        FROM p14_auto_room r
        JOIN game_character c ON c.id = r.owner_id
        LEFT JOIN p14_auto_seat gs ON gs.room_id = r.id AND gs.seat = 1
        LEFT JOIN game_character gc
          ON gc.id = gs.character_id AND gc.account_id = gs.account_id AND gc.delete_at IS NULL
        WHERE c.delete_at IS NULL AND (? OR gc.id IS NULL)
        """;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, includeFull ? 1 : 0);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  static List<Room> listPublicRooms(
      Connection connection, boolean includeFull, int limit, long offset) throws SQLException {
    String phaseExpr = hasRoomColumn(connection, "phase") ? "COALESCE(r.phase, 'LOBBY')" : "'LOBBY'";
    String roundExpr = hasRoomColumn(connection, "round_no") ? "COALESCE(r.round_no, 1)" : "1";
    String nextActorExpr = hasRoomColumn(connection, "next_round_actor_id")
        ? "COALESCE(r.next_round_actor_id, 0)" : "0";
    String deadlineExpr = hasRoomColumn(connection, "phase_deadline_at")
        ? "COALESCE(r.phase_deadline_at, 0)" : "0";
    String sql = "SELECT r.id, r.stage_id, r.title, r.cost, " + phaseExpr + ", " + roundExpr
        + ", " + nextActorExpr + ", " + deadlineExpr + ", "
        + "c.id, c.account_id, c.name, c.level, COALESCE(os.state, 'WAITING'), "
        + "gc.id, gc.account_id, gc.name, gc.level, gs.state "
        + "FROM p14_auto_room r "
        + "JOIN game_character c ON c.id = r.owner_id "
        + "LEFT JOIN p14_auto_seat os "
        + "  ON os.room_id = r.id AND os.seat = 0 AND os.character_id = c.id AND os.account_id = c.account_id "
        + "LEFT JOIN p14_auto_seat gs ON gs.room_id = r.id AND gs.seat = 1 "
        + "LEFT JOIN game_character gc "
        + "  ON gc.id = gs.character_id AND gc.account_id = gs.account_id AND gc.delete_at IS NULL "
        + "WHERE c.delete_at IS NULL AND (? OR gc.id IS NULL) "
        + "ORDER BY r.id LIMIT ? OFFSET ?";
    List<Room> rooms = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, includeFull ? 1 : 0);
      ps.setInt(2, limit);
      ps.setLong(3, offset);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          Seat owner = new Seat(
              rs.getInt(9), rs.getLong(10), rs.getString(11), rs.getInt(12), rs.getString(13), true);
          int guestId = rs.getInt(14);
          List<Seat> seats = !rs.wasNull() && guestId > 0
              ? List.of(owner, new Seat(
                  guestId, rs.getLong(15), rs.getString(16), rs.getInt(17), rs.getString(18), false))
              : List.of(owner);
          rooms.add(new Room(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getInt(4),
              normalizePhase(rs.getString(5)), Math.max(1, rs.getInt(6)),
              "", Math.max(0, rs.getInt(7)), Math.max(0L, rs.getLong(8)), seats));
        }
      }
    }
    return List.copyOf(rooms);
  }
}
