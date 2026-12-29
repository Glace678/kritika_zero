/* 【模块职责】以真实角色和原始卡表管理零消耗公开对战房间；房间请求不能直接结算战果。
 * 【上游入口与下游输出】P12ProgressionMiscService 的 0xCE20、0xEB2A 等调用，结果投影到 p12_autobattle_session。
 * 【线程模型与不变量】完整请求在单次 runAtomic 内验证；身份、双方席位、首轮选牌与余额必须同时有效。
 * 【安全修改指南（供人类与轻量 AI 阅读）】对战状态变化先查 RoomSql 和 CardSelection，运行 ZenithSocialRegression。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.feature.P12ProgressionMiscService.*;
import static org.jfzr.social.community.SocialBody.require;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

public final class AutoBattleRooms {
  private static final int KICK = 0x6162;
  private static final int CHANGE_POSITION = 0x92C8;
  private static final int POSITIONED = 0x2EC2;
  private static final int BASE_RATING = 1000;
  private static final int ELO_K = 32;
  private static final int MAX_ROUNDS = 10;

  private record Commit(Map<String, Object> fields, Map<Integer, String> changes) {}

  public record PlacedCard(String cardId, int x, int y, int cost, String attackType) {}

  public record BattleOutcome(
      int winnerId,
      int loserId,
      String seedHex,
      int rounds,
      int ownerPower,
      int guestPower,
      int ownerRatingDelta,
      int guestRatingDelta,
      int winnerRewardGold,
      int loserRewardGold) {}

  private final Connection connection;
  private final RoomSql store;
  private final CommunityIdentity actor;
  private final Map<String, Object> fields = new HashMap<>();

  private AutoBattleRooms(Connection connection, RoomSql store, CommunityIdentity actor) {
    this.connection = connection;
    this.store = store;
    this.actor = actor;
  }

  public static Map<Integer, String> apply(
      P12WaveStateDao dao, int character, Session session, Packet packet, Map<String, Object> reply) {
    try {
      require(character > 0 && session.characterId() == character, "unselected character");
      Commit committed = dao.runAtomic(true, connection -> {
        CommunityIdentity actor = CommunityIdentity.owner(connection, session);
        require(actor.characterId() == character, "character changed");
        AutoBattleRooms handler = new AutoBattleRooms(connection, new RoomSql(connection), actor);
        handler.dispatch(packet.opcode(), new SocialBody(packet));
        return new Commit(Map.copyOf(handler.fields), handler.store.changes());
      });
      reply.putAll(committed.fields());
      return committed.changes();
    } catch (BusinessRejectionException rejected) {
      SocialBody.reject(packet, reply);
      return Map.of();
    }
  }

  private void dispatch(int opcode, SocialBody body) throws SQLException {
    switch (opcode) {
      case OP_AUTOBATTLE_CREATE -> create(body);
      case OP_AUTOBATTLE_JOIN -> join(body);
      case OP_AUTOBATTLE_LEAVE -> leave(body, false);
      case KICK -> leave(body, true);
      case OP_AUTOBATTLE_READY -> ready(body);
      case OP_AUTOBATTLE_ROOM_LIST -> RoomWire.list(store, body, fields);
      case OP_AUTOBATTLE_SELECT_CARD -> new CardSelection(store, actor).select(body, fields);
      case OP_AUTOBATTLE_FINISH -> new CardSelection(store, actor).finish(body, fields);
      case CHANGE_POSITION -> new CardSelection(store, actor).move(body);
      case POSITIONED -> new CardSelection(store, actor).positioned(body);
      case OP_AUTOBATTLE_END -> endBattle(body);
      default -> throw new BusinessRejectionException("no server transition for this notification");
    }
  }

  private void endBattle(SocialBody body) throws SQLException {
    body.done();
    RoomSql.Room room = store.current(actor);
    room.member(actor);
    require(room.seats().size() == 2, "missing opponent");
    RoomSql.Seat owner = room.seats().getFirst();
    RoomSql.Seat guest = room.guest();
    require("POSITIONED".equals(owner.state()) && "POSITIONED".equals(guest.state()),
        "battle not ready to settle");
    AutoBattleRules rules = AutoBattleRules.configured();
    List<PlacedCard> ownerDeck = loadDeck(owner.character(), rules);
    List<PlacedCard> guestDeck = loadDeck(guest.character(), rules);
    require(!ownerDeck.isEmpty() && !guestDeck.isEmpty(), "empty deck");
    ensureBattleSchema(connection);
    int ownerRating = loadRating(connection, owner.character());
    int guestRating = loadRating(connection, guest.character());
    BattleOutcome out = resolveDeterministic(room.number(), room.stage(), rules.width(),
        ownerDeck, guestDeck, owner.character(), guest.character(), ownerRating, guestRating);
    persistOutcome(room, owner, guest, out, System.currentTimeMillis());
    reset(room, owner);
    reset(room, guest);
    boolean actorWon = out.winnerId() == actor.characterId();
    fields.put("Result", 0);
    fields.put("WinnerId", out.winnerId());
    fields.put("LoserId", out.loserId());
    fields.put("IsWin", actorWon);
    fields.put("Rounds", out.rounds());
    fields.put("OwnerPower", out.ownerPower());
    fields.put("GuestPower", out.guestPower());
    fields.put("RatingDelta", actor.characterId() == owner.character()
        ? out.ownerRatingDelta() : out.guestRatingDelta());
    fields.put("RewardGold", actorWon ? out.winnerRewardGold() : out.loserRewardGold());
    fields.put("BattleSeed", out.seedHex());
  }

  public static void onDisconnect(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    List<Integer> cleared = dao.runAtomic(true, conn -> onDisconnectAtomic(conn, characterId));
    for (int id : cleared) {
      clearAutoBattleState(id);
    }
  }

  private static List<Integer> onDisconnectAtomic(Connection conn, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "p14_auto_seat")
        || !PvpMatchService.hasTable(conn, "p14_auto_room")) {
      return List.of();
    }
    RoomSql.SeatSnapshot self = RoomSql.findSeat(conn, characterId);
    if (self == null) {
      return List.of();
    }
    RoomSql.RoomMeta meta = RoomSql.loadRoomMeta(conn, self.roomId());
    if (meta == null) {
      RoomSql.execUpdate(conn, "DELETE FROM p14_auto_seat WHERE character_id=?", characterId);
      return List.of(characterId);
    }
    List<RoomSql.SeatSnapshot> seats = RoomSql.loadRoomSeats(conn, self.roomId());
    RoomSql.SeatSnapshot opponent = findOpponentSeat(seats, characterId);
    long now = System.currentTimeMillis();
    if (opponent != null && isBattleLocked(self.state()) && isBattleLocked(opponent.state())) {
      recordDisconnectForfeit(conn, self.roomId(), meta, opponent.characterId(), characterId, now);
    }
    boolean isOwner = self.seat() == 0 || meta.ownerId() == characterId;
    if (isOwner) {
      List<Integer> cleared = new ArrayList<>();
      for (RoomSql.SeatSnapshot seat : seats) {
        RoomSql.projectSession(conn, seat.characterId(), meta.stageId(), "LEFT", now);
        cleared.add(seat.characterId());
      }
      RoomSql.execUpdate(conn, "DELETE FROM p14_auto_room WHERE id=?", self.roomId());
      return cleared;
    }
    RoomSql.execUpdate(conn, "DELETE FROM p14_auto_seat WHERE character_id=? AND room_id=?",
        characterId, self.roomId());
    RoomSql.projectSession(conn, characterId, meta.stageId(), "LEFT", now);
    if (opponent != null) {
      if (PvpMatchService.hasTable(conn, "p14_auto_card")) {
        RoomSql.execUpdate(conn, "DELETE FROM p14_auto_card WHERE character_id=?", opponent.characterId());
      }
      RoomSql.execUpdate(conn, "UPDATE p14_auto_seat SET state='WAITING' WHERE character_id=?",
          opponent.characterId());
      RoomSql.projectSession(conn, opponent.characterId(), meta.stageId(), "ROOM_OPEN", now);
    }
    return List.of(characterId);
  }

  private static RoomSql.SeatSnapshot findOpponentSeat(List<RoomSql.SeatSnapshot> seats, int selfId) {
    for (RoomSql.SeatSnapshot seat : seats) {
      if (seat.characterId() != selfId) {
        return seat;
      }
    }
    return null;
  }

  private static boolean isBattleLocked(String state) {
    return "LOCKED".equals(state) || "POSITIONED".equals(state);
  }

  private static void recordDisconnectForfeit(
      Connection conn, int roomId, RoomSql.RoomMeta meta, int winnerId, int loserId, long now)
      throws SQLException {
    ensureBattleSchema(conn);
    int ownerId = meta.ownerId();
    int guestId = ownerId == winnerId ? loserId : winnerId;
    int ownerRating = loadRating(conn, ownerId);
    int guestRating = loadRating(conn, guestId);
    boolean ownerWins = winnerId == ownerId;
    double expectedOwner = 1.0 / (1.0 + Math.pow(10.0, (guestRating - ownerRating) / 400.0));
    int ownerDelta = (int) Math.round(ELO_K * ((ownerWins ? 1.0 : 0.0) - expectedOwner));
    int guestDelta = -ownerDelta;
    String logSql =
        "INSERT INTO p14_auto_battle_log(room_id,stage_id,owner_id,guest_id,winner_id,loser_id,"
            + "seed_hex,rounds,owner_power,guest_power,owner_rating_delta,guest_rating_delta,"
            + "winner_reward_gold,loser_reward_gold,settled_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
    RoomSql.execUpdate(conn, logSql, roomId, meta.stageId(), ownerId, guestId, winnerId, loserId,
        "FORFEIT_DISCONNECT", 0, 0, 0, ownerDelta, guestDelta, 0, 0, now);
    upsertRatingDirect(conn, ownerId, ownerDelta, ownerWins, now);
    upsertRatingDirect(conn, guestId, guestDelta, !ownerWins, now);
  }

  private static void upsertRatingDirect(
      Connection conn, int characterId, int delta, boolean won, long now) throws SQLException {
    String sql =
        "INSERT INTO p14_auto_rating(character_id,rating,wins,losses,updated_at) VALUES(?,?,?,?,?)"
            + " ON CONFLICT(character_id) DO UPDATE SET rating=max(0,rating+excluded.rating-?),"
            + "wins=wins+excluded.wins,losses=losses+excluded.losses,updated_at=excluded.updated_at";
    int next = Math.max(0, BASE_RATING + delta);
    RoomSql.execUpdate(conn, sql, characterId, next, won ? 1 : 0, won ? 0 : 1, now, BASE_RATING);
  }

  public static void ensureBattleSchema(Connection conn) throws SQLException {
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
              + "settled_at INTEGER NOT NULL)");
    }
  }

  private void create(SocialBody body) throws SQLException {
    String title = body.id();
    int cost = body.number();
    require(cost == 0, "room requires a separate settlement");
    require(body.u16() == 1 && body.u16() == 0, "only public rooms are supported");
    String stageId = body.id();
    body.done();
    String stage = AutoBattleRules.configured().stage(stageId);
    store.requireFree(actor.characterId());
    String sql = """
        INSERT INTO p14_auto_room(title,stage_id,owner_id,cost) VALUES(?,?,?,?)
        ON CONFLICT(owner_id) DO NOTHING RETURNING id
        """;
    int number = store.scalar(sql, title, stage, actor.characterId(), cost);
    store.enter(actor, number, true);
    store.project(actor.characterId(), stage, "ROOM_OPEN");
    fields.put("RoomNumber", number);
  }

  private void join(SocialBody body) throws SQLException {
    int number = body.positive();
    require(body.u16() == 1 && body.u16() == 0, "only public rooms are supported");
    body.done();
    store.requireFree(actor.characterId());
    RoomSql.Room room = store.room(number);
    require(room.seats().size() == 1, "room full");
    RoomSql.Seat owner = room.seats().getFirst();
    require(owner.account() != actor.accountId() && owner.level() > 0, "invalid opponent");
    require(AutoBattleRules.configured().stages().contains(room.stage()), "unknown stage");
    store.enter(actor, number, false);
    store.project(actor.characterId(), room.stage(), "JOINED");
    fields.put("OwnerPlayerId", owner.name());
    fields.put("OwnerLevel", owner.level());
  }

  private void ready(SocialBody body) throws SQLException {
    boolean value = body.bit();
    body.done();
    RoomSql.Room room = store.current(actor);
    RoomSql.Seat member = room.member(actor);
    require(room.seats().size() == 2, "missing opponent");
    if (value) {
      require("WAITING".equals(member.state()), "state already changed");
      store.state(member.character(), "READY");
      store.project(member.character(), room.stage(), "READY");
      return;
    }
    require("READY".equals(member.state()), "cannot unready now");
    for (RoomSql.Seat seat : room.seats()) {
      reset(room, seat);
    }
  }

  private void leave(SocialBody body, boolean kick) throws SQLException {
    String requested = kick ? body.id() : null;
    body.done();
    RoomSql.Room room = store.current(actor);
    RoomSql.Seat member = room.member(actor);
    if (kick) {
      require(member.owner() && room.guest().name().equals(requested), "not the room owner or wrong target");
    }
    if (member.owner() && !kick) {
      for (RoomSql.Seat seat : room.seats()) {
        store.project(seat.character(), room.stage(), "LEFT");
      }
      store.change("DELETE FROM p14_auto_room WHERE id=? AND owner_id=?", room.number(), actor.characterId());
      return;
    }
    int guest = room.guest().character();
    store.change("DELETE FROM p14_auto_seat WHERE character_id=? AND room_id=?", guest, room.number());
    store.project(guest, room.stage(), "LEFT");
    reset(room, room.seats().getFirst());
  }

  private void reset(RoomSql.Room room, RoomSql.Seat seat) throws SQLException {
    store.update("DELETE FROM p14_auto_card WHERE character_id=?", seat.character());
    store.state(seat.character(), "WAITING");
    store.project(seat.character(), room.stage(), seat.owner() ? "ROOM_OPEN" : "JOINED");
  }

  private List<PlacedCard> loadDeck(int characterId, AutoBattleRules rules) throws SQLException {
    String sql = "SELECT card_id,pos_x,pos_y FROM p14_auto_card WHERE character_id=?"
        + " ORDER BY pos_x,pos_y,card_id";
    return store.read(sql, rs -> {
      String cardId = rs.getString(1);
      AutoBattleRules.Card meta = rules.cards().get(cardId);
      require(meta != null, "unknown card in deck");
      return new PlacedCard(cardId, rs.getInt(2), rs.getInt(3), meta.cost(), meta.attackType());
    }, characterId);
  }

  public static int loadRating(Connection conn, int characterId) throws SQLException {
    String sql = "SELECT rating FROM p14_auto_rating WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : BASE_RATING;
      }
    }
  }

  private void persistOutcome(
      RoomSql.Room room, RoomSql.Seat owner, RoomSql.Seat guest, BattleOutcome out, long now)
      throws SQLException {
    String logSql =
        "INSERT INTO p14_auto_battle_log(room_id,stage_id,owner_id,guest_id,winner_id,loser_id,"
            + "seed_hex,rounds,owner_power,guest_power,owner_rating_delta,guest_rating_delta,"
            + "winner_reward_gold,loser_reward_gold,settled_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
    store.update(logSql, room.number(), room.stage(), owner.character(), guest.character(),
        out.winnerId(), out.loserId(), out.seedHex(), out.rounds(), out.ownerPower(), out.guestPower(),
        out.ownerRatingDelta(), out.guestRatingDelta(), out.winnerRewardGold(), out.loserRewardGold(), now);
    upsertRating(owner.character(), out.ownerRatingDelta(), out.winnerId() == owner.character(), now);
    upsertRating(guest.character(), out.guestRatingDelta(), out.winnerId() == guest.character(), now);
    store.update("UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=2147483647",
        out.winnerRewardGold(), out.winnerId(), out.winnerRewardGold());
    store.update("UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=2147483647",
        out.loserRewardGold(), out.loserId(), out.loserRewardGold());
    store.update(
        "INSERT INTO p12_progression_state(character_id,state_key,state_value,level_value,updated_at)"
            + " VALUES(?,'autobattle_clears','SETTLED',1,?) ON CONFLICT(character_id,state_key)"
            + " DO UPDATE SET state_value='SETTLED',level_value=level_value+1,updated_at=excluded.updated_at",
        out.winnerId(), now);
    store.project(out.winnerId(), room.stage(), "SETTLED_WIN");
    store.update(
        "UPDATE p12_autobattle_session SET clear_count=COALESCE((SELECT level_value FROM"
            + " p12_progression_state WHERE character_id=? AND state_key='autobattle_clears'),0),"
            + " updated_at=? WHERE character_id=?",
        out.winnerId(), now, out.winnerId());
    store.project(out.loserId(), room.stage(), "SETTLED_LOSS");
  }

  private void upsertRating(int characterId, int delta, boolean won, long now) throws SQLException {
    String sql =
        "INSERT INTO p14_auto_rating(character_id,rating,wins,losses,updated_at) VALUES(?,?,?,?,?)"
            + " ON CONFLICT(character_id) DO UPDATE SET rating=max(0,rating+excluded.rating-?),"
            + "wins=wins+excluded.wins,losses=losses+excluded.losses,updated_at=excluded.updated_at";
    int next = Math.max(0, BASE_RATING + delta);
    store.update(sql, characterId, next, won ? 1 : 0, won ? 0 : 1, now, BASE_RATING);
  }

  public static BattleOutcome resolveDeterministic(
      int roomId,
      String stageId,
      int boardWidth,
      List<PlacedCard> ownerDeck,
      List<PlacedCard> guestDeck,
      int ownerId,
      int guestId,
      int ownerRating,
      int guestRating) {
    if (ownerDeck.isEmpty() || guestDeck.isEmpty()) {
      throw new BusinessRejectionException("empty deck");
    }
    String seedHex = computeSeed(roomId, stageId, ownerDeck, guestDeck);
    int[] ownerStats = boardStats(ownerDeck, Math.max(1, boardWidth));
    int[] guestStats = boardStats(guestDeck, Math.max(1, boardWidth));
    int ownerHp = ownerStats[0];
    int guestHp = guestStats[0];
    int rounds = 0;
    while (rounds < MAX_ROUNDS && ownerHp > 0 && guestHp > 0) {
      int roundBias = Character.digit(seedHex.charAt(rounds % seedHex.length()), 16);
      int ownerHit = Math.max(10, ownerStats[1] + (roundBias - 7) * 3);
      int guestHit = Math.max(10, guestStats[1] + (8 - roundBias) * 3);
      guestHp = Math.max(0, guestHp - ownerHit);
      ownerHp = Math.max(0, ownerHp - guestHit);
      rounds++;
    }
    double ownerRatio = (double) ownerHp / ownerStats[0];
    double guestRatio = (double) guestHp / guestStats[0];
    boolean ownerWins = ownerRatio > guestRatio
        || (ownerRatio == guestRatio && ownerStats[2] >= guestStats[2]);
    int winnerId = ownerWins ? ownerId : guestId;
    int loserId = ownerWins ? guestId : ownerId;
    double expectedOwner = 1.0 / (1.0 + Math.pow(10.0, (guestRating - ownerRating) / 400.0));
    int ownerDelta = (int) Math.round(ELO_K * ((ownerWins ? 1.0 : 0.0) - expectedOwner));
    int guestDelta = -ownerDelta;
    return new BattleOutcome(
        winnerId, loserId, seedHex, rounds, ownerStats[2], guestStats[2],
        ownerDelta, guestDelta, 150 + rounds * 10, 50);
  }

  private static int[] boardStats(List<PlacedCard> deck, int width) {
    int hp = 0;
    int atk = 0;
    Set<String> types = new HashSet<>();
    int frontThreshold = width / 2;
    for (PlacedCard card : deck) {
      hp += 180 + card.cost() * 120;
      String type = card.attackType() == null ? "" : card.attackType();
      types.add(type);
      boolean melee = type.toLowerCase(java.util.Locale.ROOT).contains("melee");
      int posBonus = (melee && card.x() >= frontThreshold) || (!melee && card.x() < frontThreshold) ? 18 : 6;
      atk += 30 + card.cost() * 28 + posBonus;
    }
    int synergy = types.size() * 15;
    return new int[] {hp, atk + synergy, hp + atk + synergy};
  }

  private static String computeSeed(
      int roomId, String stageId, List<PlacedCard> ownerDeck, List<PlacedCard> guestDeck) {
    StringBuilder sb = new StringBuilder();
    sb.append(roomId).append('|').append(stageId == null ? "" : stageId).append('|');
    appendDeck(sb, ownerDeck);
    sb.append('|');
    appendDeck(sb, guestDeck);
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(sb.toString().getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest, 0, 16);
    } catch (NoSuchAlgorithmException unreachable) {
      throw new IllegalStateException("SHA-256 unavailable", unreachable);
    }
  }

  private static void appendDeck(StringBuilder sb, List<PlacedCard> deck) {
    for (PlacedCard c : deck) {
      sb.append(c.cardId()).append('@').append(c.x()).append(',').append(c.y()).append(';');
    }
  }
}
