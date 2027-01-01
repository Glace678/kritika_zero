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
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.PvpMatchService;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

public final class AutoBattleRooms {
  public static final String OPPONENT_END_PUSH_KEY = "_p14AutoBattleOpponentEndPush";
  private static final int KICK = 0x6162;
  private static final int CHANGE_POSITION = 0x92C8;
  private static final int POSITIONED = 0x2EC2;
  private static final int ELO_K = 32;
  private static final int MAX_ROUNDS = 10;
  private static final int MAX_ROOM_TITLE_LENGTH = 32;
  private static final String PENDING_PREFIX = "SETTLED_PENDING:";
  private static final SecureRandom SEED_RNG = new SecureRandom();
  private static final int BATTLE_NONCE_BYTES = 16;

  public record OpponentEndPush(
      int characterId,
      int battleId,
      Map<String, Object> replyFields,
      boolean goldSync) {}

  private record Commit(Map<String, Object> fields, Map<Integer, String> changes) {}

  private record TimeoutResolution(
      boolean resolved, RoomSql.Seat winner, RoomSql.Seat loser, int battleId) {
    static final TimeoutResolution NONE = new TimeoutResolution(false, null, null, 0);
    static final TimeoutResolution MUTUAL_RESET = new TimeoutResolution(true, null, null, 0);
  }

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
  private final Packet packet;
  private final Map<String, Object> fields = new HashMap<>();

  private AutoBattleRooms(
      Connection connection, RoomSql store, CommunityIdentity actor, Packet packet) {
    this.connection = connection;
    this.store = store;
    this.actor = actor;
    this.packet = packet;
  }

  public static Map<Integer, String> apply(
      P12WaveStateDao dao, int character, Session session, Packet packet, Map<String, Object> reply) {
    try {
      require(character > 0 && session.characterId() == character, "unselected character");
      if (packet.opcode() == OP_AUTOBATTLE_ROOM_LIST) {
        Map<String, Object> fields = dao.runRead(connection -> {
          CommunityIdentity actor = CommunityIdentity.owner(connection, session);
          require(actor.characterId() == character, "character changed");
          Map<String, Object> result = new HashMap<>();
          RoomWire.listReadOnly(connection, new SocialBody(packet), result);
          return Map.copyOf(result);
        });
        reply.putAll(fields);
        return Map.of();
      }
      Commit committed = dao.runAtomic(true, connection -> {
        CommunityIdentity actor = CommunityIdentity.owner(connection, session);
        require(actor.characterId() == character, "character changed");
        AutoBattleRooms handler = new AutoBattleRooms(connection, new RoomSql(connection), actor, packet);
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
      case OP_AUTOBATTLE_TELEPORT_VILLAGE -> teleportToVillage(body);
      case KICK -> leave(body, true);
      case OP_AUTOBATTLE_READY -> ready(body);
      case OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED -> startingCountDownEnded(body);
      case OP_AUTOBATTLE_SELECT_CARD -> {
        if (resolveCardSelectionTimeout()) {
          return;
        }
        new CardSelection(store, actor).select(body, fields);
      }
      case OP_AUTOBATTLE_FINISH -> {
        if (resolveCardSelectionTimeout()) {
          return;
        }
        new CardSelection(store, actor).finish(body, fields);
      }
      case CHANGE_POSITION -> {
        if (resolveCardSelectionTimeout()) {
          return;
        }
        new CardSelection(store, actor).move(body);
      }
      case POSITIONED -> {
        if (resolveCardSelectionTimeout()) {
          return;
        }
        new CardSelection(store, actor).positioned(body);
      }
      case OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED -> battleCountDownEnded(body);
      case OP_AUTOBATTLE_START_NEXT_ROUND -> startNextRound(body);
      case OP_AUTOBATTLE_END -> endBattle(body);
      default -> throw new BusinessRejectionException("no server transition for this notification");
    }
  }

  private void teleportToVillage(SocialBody body) throws SQLException {
    leave(body, false);
    fields.put("Result", 0);
  }

  private void startingCountDownEnded(SocialBody body) throws SQLException {
    body.done();
    RoomSql.Room room = store.current(actor);
    require(room.seats().size() == 2, "missing opponent");
    requireNoPendingReceipt(room);
    RoomSql.Seat owner = room.seats().getFirst();
    RoomSql.Seat guest = room.guest();
    if (RoomSql.PHASE_CARD_SELECT.equals(room.phase())) {
      require(!("WAITING".equals(owner.state()) || "WAITING".equals(guest.state())), "not both ready");
      if (room.phaseDeadlineAt() <= 0L) {
        store.updatePhaseDeadline(room.number(),
            System.currentTimeMillis() + RoomSql.cardSelectTimeoutMs());
      }
      store.project(actor.characterId(), room.stage(), RoomSql.PHASE_CARD_SELECT);
      return;
    }
    require(RoomSql.PHASE_LOBBY.equals(room.phase()), "invalid room phase");
    require("READY".equals(owner.state()) && "READY".equals(guest.state()), "both players must be ready");
    store.updatePhase(room.number(), RoomSql.PHASE_CARD_SELECT,
        System.currentTimeMillis() + RoomSql.cardSelectTimeoutMs());
    store.project(actor.characterId(), room.stage(), RoomSql.PHASE_CARD_SELECT);
  }

  private void battleCountDownEnded(SocialBody body) throws SQLException {
    body.done();
    RoomSql.Room room = store.current(actor);
    require(room.seats().size() == 2, "missing opponent");
    requireNoPendingReceipt(room);
    require(RoomSql.PHASE_CARD_SELECT.equals(room.phase())
        || RoomSql.PHASE_BATTLE_ACTIVE.equals(room.phase()), "invalid phase for battle start");
    RoomSql.Seat owner = room.seats().getFirst();
    RoomSql.Seat guest = room.guest();
    require("POSITIONED".equals(owner.state()) && "POSITIONED".equals(guest.state()),
        "both players must be positioned");
    if (!RoomSql.PHASE_BATTLE_ACTIVE.equals(room.phase())) {
      store.updatePhase(room.number(), RoomSql.PHASE_BATTLE_ACTIVE, 0L);
    }
    store.project(actor.characterId(), room.stage(), RoomSql.PHASE_BATTLE_ACTIVE);
  }

  private void startNextRound(SocialBody body) throws SQLException {
    body.done();
    RoomSql.Room room = store.current(actor);
    require(room.seats().size() == 2, "missing opponent");
    requireNoPendingReceipt(room);
    require(RoomSql.PHASE_BATTLE_ACTIVE.equals(room.phase()), "battle not active for next round");
    require(room.roundNo() < MAX_ROUNDS, "max rounds reached");
    RoomSql.Seat owner = room.seats().getFirst();
    RoomSql.Seat guest = room.guest();
    require("POSITIONED".equals(owner.state()) && "POSITIONED".equals(guest.state()),
        "both players must be positioned");
    RoomSql.Seat member = room.member(actor);
    RoomSql.Seat rival = member.owner() ? guest : owner;
    int pendingActor = room.nextRoundActorId();
    if (pendingActor == 0 || pendingActor == actor.characterId()) {
      if (pendingActor != actor.characterId()) {
        store.updateNextRoundActor(room.number(), actor.characterId());
      }
      return;
    }
    require(pendingActor == rival.character(), "stale next round vote");
    store.updateRoomState(
        room.number(),
        RoomSql.PHASE_CARD_SELECT,
        room.roundNo() + 1,
        nextBattleNonce(),
        System.currentTimeMillis() + RoomSql.cardSelectTimeoutMs());
    for (RoomSql.Seat seat : room.seats()) {
      store.update("DELETE FROM p14_auto_card WHERE character_id=?", seat.character());
      store.state(seat.character(), "READY");
      store.project(seat.character(), room.stage(), RoomSql.PHASE_CARD_SELECT);
    }
  }

  private void endBattle(SocialBody body) throws SQLException {
    body.done();
    RoomSql.PendingReceipt pending = store.findPendingReceipt(actor.characterId());
    if (pending != null) {
      claimPendingReceipt(pending);
      return;
    }
    RoomSql.Room room = store.current(actor);
    RoomSql.Seat member = room.member(actor);
    if (isPendingState(member.state())) {
      claimLegacySeatReceipt(room, member);
      return;
    }
    long now = System.currentTimeMillis();
    TimeoutResolution timeout = resolvePhaseTimeoutIfExpired(room, now);
    if (timeout.resolved()) {
      replyTimeoutEnd(room, member, timeout, now);
      return;
    }
    require(room.seats().size() == 2, "missing opponent");
    require(RoomSql.PHASE_BATTLE_ACTIVE.equals(room.phase()), "battle countdown not ended");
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
    String battleNonce = ensureBattleNonce(room.battleNonce());
    BattleOutcome raw = resolveDeterministic(room.number(), room.stage(), rules.width(),
        ownerDeck, guestDeck, owner.character(), guest.character(), ownerRating, guestRating,
        battleNonce);
    boolean rated = RoomSql.canScorePair(connection, owner.character(), guest.character(), false, now);
    int ownerDelta = rated ? raw.ownerRatingDelta() : 0;
    int guestDelta = rated ? raw.guestRatingDelta() : 0;
    int winnerGold = store.cappedGold(raw.winnerId(), raw.winnerRewardGold(), now);
    int loserGold = store.cappedGold(raw.loserId(), raw.loserRewardGold(), now);
    BattleOutcome settled = new BattleOutcome(raw.winnerId(), raw.loserId(), raw.seedHex(),
        raw.rounds(), raw.ownerPower(), raw.guestPower(), ownerDelta,
        guestDelta, winnerGold, loserGold);
    int battleId = store.persistOutcome(room, owner, guest, settled, now, true, rated);
    store.updateRoomState(room.number(), RoomSql.PHASE_LOBBY, 1, nextBattleNonce(), 0L);
    RoomSql.Seat rival = member.owner() ? guest : owner;
    reset(room, member);
    store.savePendingReceipt(rival.character(), battleId, room.number(), rival.owner(), now);
    store.update("DELETE FROM p14_auto_card WHERE character_id=?", rival.character());
    store.state(rival.character(), PENDING_PREFIX + battleId);
    boolean ownerWon = settled.winnerId() == owner.character();
    int wonTeamType = ownerWon ? 0 : 1;
    String winnerName = ownerWon ? owner.name() : guest.name();
    putEndReply(settled.rounds(), wonTeamType, winnerName, member.owner());
    int actorGold = member.character() == settled.winnerId() ? winnerGold : loserGold;
    if (actorGold > 0) {
      fields.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    int rivalGold = rival.character() == settled.winnerId() ? winnerGold : loserGold;
    Map<String, Object> rivalReply = Map.of(
        "Result", 0,
        "CurrentRound", settled.rounds(),
        "WonTeamType", wonTeamType,
        "WonTeamPlayerId", winnerName,
        "IsRoomOwner", rival.owner());
    fields.put(OPPONENT_END_PUSH_KEY,
        new OpponentEndPush(rival.character(), battleId, rivalReply, rivalGold > 0));
  }

  private void replyTimeoutEnd(
      RoomSql.Room room, RoomSql.Seat member, TimeoutResolution timeout, long now)
      throws SQLException {
    if (timeout.winner() == null || timeout.battleId() <= 0) {
      SocialBody.reject(packet, fields);
      return;
    }
    RoomSql.Seat rival = member.owner() ? room.guest() : room.seats().getFirst();
    int wonTeamType = timeout.winner().owner() ? 0 : 1;
    String winnerName = timeout.winner().name();
    store.savePendingReceipt(rival.character(), timeout.battleId(), room.number(), rival.owner(), now);
    store.state(rival.character(), PENDING_PREFIX + timeout.battleId());
    putEndReply(0, wonTeamType, winnerName, member.owner());
    Map<String, Object> rivalReply = Map.of(
        "Result", 0,
        "CurrentRound", 0,
        "WonTeamType", wonTeamType,
        "WonTeamPlayerId", winnerName,
        "IsRoomOwner", rival.owner());
    fields.put(OPPONENT_END_PUSH_KEY,
        new OpponentEndPush(rival.character(), timeout.battleId(), rivalReply, false));
  }

  private void claimPendingReceipt(RoomSql.PendingReceipt pending) throws SQLException {
    ensureBattleSchema(connection);
    RoomSql.Receipt receipt = store.loadReceipt(pending.battleId(), pending.roomId(), actor.characterId());
    require(store.consumePendingReceipt(actor.characterId(), pending.battleId()) == 1,
        "settlement receipt already claimed");
    populateReceiptReply(receipt);
    RoomSql.Room liveRoom = store.findCurrent(actor);
    if (liveRoom != null && liveRoom.number() == pending.roomId()) {
      RoomSql.Seat liveMember = liveRoom.member(actor);
      if ((PENDING_PREFIX + pending.battleId()).equals(liveMember.state())) {
        reset(liveRoom, liveMember);
      }
    }
  }

  private void claimLegacySeatReceipt(RoomSql.Room room, RoomSql.Seat member) throws SQLException {
    ensureBattleSchema(connection);
    int battleId = parsePendingBattleId(member.state());
    RoomSql.Receipt receipt = store.loadReceipt(battleId, room.number(), actor.characterId());
    populateReceiptReply(receipt);
    store.deletePendingReceipt(actor.characterId());
    reset(room, member);
  }

  private void populateReceiptReply(RoomSql.Receipt receipt) throws SQLException {
    String winnerName = store.characterName(receipt.winnerId());
    int wonTeamType = receipt.winnerId() == receipt.ownerId() ? 0 : 1;
    putEndReply(receipt.rounds(), wonTeamType, winnerName, actor.characterId() == receipt.ownerId());
    int actorGold = actor.characterId() == receipt.winnerId()
        ? receipt.winnerGold() : receipt.loserGold();
    if (actorGold > 0) {
      fields.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
  }

  public static boolean consumePendingReceiptForPush(
      P12WaveStateDao dao, int characterId, int battleId) {
    if (dao == null || characterId <= 0 || battleId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> consumePendingReceiptForPushAtomic(conn, characterId, battleId));
  }

  private static boolean consumePendingReceiptForPushAtomic(
      Connection conn, int characterId, int battleId) throws SQLException {
    ensureBattleSchema(conn);
    if (RoomSql.consumePendingReceipt(conn, characterId, battleId) != 1) {
      return false;
    }
    if (!RoomSql.hasRoomSchema(conn)) {
      return true;
    }
    RoomSql.SeatSnapshot seat = RoomSql.findSeat(conn, characterId);
    if (seat == null || !(PENDING_PREFIX + battleId).equals(seat.state())) {
      return true;
    }
    RoomSql.RoomMeta meta = RoomSql.loadRoomMeta(conn, seat.roomId());
    if (PvpMatchService.hasTable(conn, "p14_auto_card")) {
      RoomSql.execUpdate(conn, "DELETE FROM p14_auto_card WHERE character_id=?", characterId);
    }
    RoomSql.execUpdate(conn, "UPDATE p14_auto_seat SET state='WAITING' WHERE character_id=?",
        characterId);
    if (meta != null) {
      RoomSql.projectSession(conn, characterId, meta.stageId(),
          seat.seat() == 0 ? "ROOM_OPEN" : "JOINED", System.currentTimeMillis());
    }
    return true;
  }

  private void putEndReply(int round, int wonTeamType, String winnerName, boolean isOwner) {
    fields.put("CurrentRound", round);
    fields.put("WonTeamType", wonTeamType);
    fields.put("WonTeamPlayerId", winnerName);
    fields.put("IsRoomOwner", isOwner);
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
    if (opponent != null && isDisconnectPhaseTimedOut(meta, now)) {
      resolveDisconnectTimeout(conn, self, opponent, meta, now);
    } else if (opponent != null && isMatchCommitted(meta, self, opponent)) {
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
    if (opponent != null && !isPendingState(opponent.state())) {
      if (PvpMatchService.hasTable(conn, "p14_auto_card")) {
        RoomSql.execUpdate(conn, "DELETE FROM p14_auto_card WHERE character_id=?", opponent.characterId());
      }
      RoomSql.execUpdate(conn, "UPDATE p14_auto_seat SET state='WAITING' WHERE character_id=?",
          opponent.characterId());
      RoomSql.projectSession(conn, opponent.characterId(), meta.stageId(), "ROOM_OPEN", now);
    }
    if (RoomSql.hasRoomColumn(conn, "phase") && RoomSql.hasRoomColumn(conn, "round_no")) {
      boolean hasNonce = RoomSql.hasRoomColumn(conn, "battle_nonce");
      boolean hasNextActor = RoomSql.hasRoomColumn(conn, "next_round_actor_id");
      boolean hasDeadline = RoomSql.hasRoomColumn(conn, "phase_deadline_at");
      List<String> sets = new ArrayList<>(List.of("phase='LOBBY'", "round_no=1"));
      List<Object> params = new ArrayList<>();
      if (hasNonce) {
        sets.add("battle_nonce=?");
        params.add(nextBattleNonce());
      }
      if (hasNextActor) {
        sets.add("next_round_actor_id=0");
      }
      if (hasDeadline) {
        sets.add("phase_deadline_at=0");
      }
      params.add(self.roomId());
      RoomSql.execUpdate(
          conn,
          "UPDATE p14_auto_room SET " + String.join(",", sets) + " WHERE id=?",
          params.toArray());
    }
    return List.of(characterId);
  }

  private static boolean isDisconnectPhaseTimedOut(RoomSql.RoomMeta meta, long now) {
    return RoomSql.PHASE_CARD_SELECT.equals(meta.phase())
        && meta.phaseDeadlineAt() > 0L
        && now >= meta.phaseDeadlineAt();
  }

  private static void resolveDisconnectTimeout(
      Connection conn,
      RoomSql.SeatSnapshot self,
      RoomSql.SeatSnapshot opponent,
      RoomSql.RoomMeta meta,
      long now) throws SQLException {
    if (isPendingState(self.state()) || isPendingState(opponent.state())) {
      return;
    }
    int selfProgress = seatProgress(self.state());
    int opponentProgress = seatProgress(opponent.state());
    if (selfProgress == opponentProgress || Math.max(selfProgress, opponentProgress) < 2) {
      return;
    }
    int winnerId = selfProgress > opponentProgress ? self.characterId() : opponent.characterId();
    int loserId = selfProgress > opponentProgress ? opponent.characterId() : self.characterId();
    recordForfeitByReason(conn, self.roomId(), meta, winnerId, loserId, "FORFEIT_TIMEOUT", now);
  }

  private static RoomSql.SeatSnapshot findOpponentSeat(List<RoomSql.SeatSnapshot> seats, int selfId) {
    for (RoomSql.SeatSnapshot seat : seats) {
      if (seat.characterId() != selfId) {
        return seat;
      }
    }
    return null;
  }

  private static void recordDisconnectForfeit(
      Connection conn, int roomId, RoomSql.RoomMeta meta, int winnerId, int loserId, long now)
      throws SQLException {
    recordForfeitByReason(conn, roomId, meta, winnerId, loserId, "FORFEIT_DISCONNECT", now);
  }

  private static void recordForfeitByReason(
      Connection conn,
      int roomId,
      RoomSql.RoomMeta meta,
      int winnerId,
      int loserId,
      String seedHex,
      long now) throws SQLException {
    ensureBattleSchema(conn);
    int ownerId = meta.ownerId();
    int guestId = ownerId == winnerId ? loserId : winnerId;
    boolean ownerWins = winnerId == ownerId;
    boolean rated = RoomSql.canScorePair(conn, ownerId, guestId, true, now);
    int ownerDelta = rated ? computeOwnerEloDelta(conn, ownerId, guestId, ownerWins) : 0;
    BattleOutcome forfeit = new BattleOutcome(winnerId, loserId, seedHex, 0, 0, 0,
        ownerDelta, -ownerDelta, 0, 0);
    RoomSql.recordForfeitOutcome(conn, roomId, meta.stageId(), ownerId, guestId, forfeit, now, rated);
  }

  private static int computeOwnerEloDelta(
      Connection conn, int ownerId, int guestId, boolean ownerWins) throws SQLException {
    int ownerRating = loadRating(conn, ownerId);
    int guestRating = loadRating(conn, guestId);
    double expectedOwner = 1.0 / (1.0 + Math.pow(10.0, (guestRating - ownerRating) / 400.0));
    return (int) Math.round(ELO_K * ((ownerWins ? 1.0 : 0.0) - expectedOwner));
  }

  public static void ensureBattleSchema(Connection conn) throws SQLException {
    RoomSql.ensureBattleSchema(conn);
  }

  private void create(SocialBody body) throws SQLException {
    String title = body.id();
    require(title.length() <= MAX_ROOM_TITLE_LENGTH, "room title too long");
    int cost = body.number();
    require(cost == 0, "room requires a separate settlement");
    require(body.u16() == 1 && body.u16() == 0, "only public rooms are supported");
    String stageId = body.id();
    body.done();
    String stage = AutoBattleRules.configured().stage(stageId);
    store.requireFree(actor.characterId());
    String sql = """
        INSERT INTO p14_auto_room(title,stage_id,owner_id,cost,battle_nonce) VALUES(?,?,?,?,?)
        ON CONFLICT(owner_id) DO NOTHING RETURNING id
        """;
    int number = store.scalar(sql, title, stage, actor.characterId(), cost, nextBattleNonce());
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
      require("WAITING".equals(member.state()) && !store.hasPendingReceipt(member.character()),
          "state already changed");
      store.state(member.character(), "READY");
      store.project(member.character(), room.stage(), "READY");
      return;
    }
    if (resolvePhaseTimeoutIfExpired(room, System.currentTimeMillis()).resolved()) {
      return;
    }
    require("READY".equals(member.state()), "cannot unready now");
    RoomSql.Seat opponent = member.owner() ? room.guest() : room.seats().getFirst();
    require(!isCombatLocked(opponent.state()), "opponent already locked");
    require(!isMatchCommitted(room), "match already committed");
    store.updateRoomState(room.number(), RoomSql.PHASE_LOBBY, 1, nextBattleNonce(), 0L);
    for (RoomSql.Seat seat : room.seats()) {
      if (!isPendingState(seat.state())) {
        reset(room, seat);
      }
    }
  }

  private void leave(SocialBody body, boolean kick) throws SQLException {
    String requested = kick ? body.id() : null;
    body.done();
    if (!kick && store.purgeDeletedOwnerRoomForCharacter(actor.characterId())) {
      fields.put("Result", 0);
      return;
    }
    RoomSql.Room room = store.current(actor);
    if (resolvePhaseTimeoutIfExpired(room, System.currentTimeMillis()).resolved()) {
      room = store.current(actor);
    }
    RoomSql.Seat member = room.member(actor);
    boolean committed = room.seats().size() == 2 && isMatchCommitted(room);
    if (kick) {
      RoomSql.Seat guest = room.guest();
      require(member.owner() && guest.name().equals(requested),
          "not the room owner or wrong target");
      require(!committed, "cannot kick after match committed");
      require(!isPendingState(guest.state()) && !store.hasPendingReceipt(guest.character()),
          "cannot kick with pending settlement receipt");
    }
    if (!kick && committed) {
      settleForfeit(room, member);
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
    store.updateRoomState(room.number(), RoomSql.PHASE_LOBBY, 1, nextBattleNonce(), 0L);
    RoomSql.Seat owner = room.seats().getFirst();
    if (!isPendingState(owner.state())) {
      reset(room, owner);
    }
  }

  private boolean resolveCardSelectionTimeout() throws SQLException {
    RoomSql.Room room = store.current(actor);
    requireNoPendingReceipt(room);
    if (resolvePhaseTimeoutIfExpired(room, System.currentTimeMillis()).resolved()) {
      SocialBody.reject(packet, fields);
      return true;
    }
    return false;
  }

  private TimeoutResolution resolvePhaseTimeoutIfExpired(RoomSql.Room room, long now)
      throws SQLException {
    if (room.seats().size() != 2
        || !RoomSql.PHASE_CARD_SELECT.equals(room.phase())
        || room.phaseDeadlineAt() <= 0L
        || now < room.phaseDeadlineAt()) {
      return TimeoutResolution.NONE;
    }
    RoomSql.Seat owner = room.seats().getFirst();
    RoomSql.Seat guest = room.guest();
    if (isPendingState(owner.state()) || isPendingState(guest.state())) {
      return TimeoutResolution.NONE;
    }
    int ownerProgress = seatProgress(owner.state());
    int guestProgress = seatProgress(guest.state());
    RoomSql.Seat winner = null;
    RoomSql.Seat loser = null;
    int battleId = 0;
    if (ownerProgress != guestProgress && Math.max(ownerProgress, guestProgress) >= 2) {
      winner = ownerProgress > guestProgress ? owner : guest;
      loser = ownerProgress > guestProgress ? guest : owner;
      battleId = settleTimeoutForfeit(room, owner, guest, winner, loser, now);
    }
    store.updateRoomState(room.number(), RoomSql.PHASE_LOBBY, 1, nextBattleNonce(), 0L);
    for (RoomSql.Seat seat : room.seats()) {
      if (!isPendingState(seat.state())) {
        reset(room, seat);
      }
    }
    return winner == null
        ? TimeoutResolution.MUTUAL_RESET
        : new TimeoutResolution(true, winner, loser, battleId);
  }

  private int settleTimeoutForfeit(
      RoomSql.Room room,
      RoomSql.Seat owner,
      RoomSql.Seat guest,
      RoomSql.Seat winner,
      RoomSql.Seat loser,
      long now) throws SQLException {
    ensureBattleSchema(connection);
    boolean ownerWins = winner.owner();
    boolean rated = RoomSql.canScorePair(connection, owner.character(), guest.character(), true, now);
    int ownerDelta = rated
        ? computeOwnerEloDelta(connection, owner.character(), guest.character(), ownerWins) : 0;
    BattleOutcome forfeit = new BattleOutcome(winner.character(), loser.character(),
        "FORFEIT_TIMEOUT", 0, 0, 0, ownerDelta, -ownerDelta, 0, 0);
    return store.persistOutcome(room, owner, guest, forfeit, now, false, rated);
  }

  private static int seatProgress(String state) {
    if ("POSITIONED".equals(state)) {
      return 3;
    }
    if ("LOCKED".equals(state)) {
      return 2;
    }
    if ("READY".equals(state)) {
      return 1;
    }
    return 0;
  }

  private void settleForfeit(RoomSql.Room room, RoomSql.Seat leaver) throws SQLException {
    ensureBattleSchema(connection);
    RoomSql.Seat owner = room.seats().getFirst();
    RoomSql.Seat guest = room.guest();
    boolean ownerWins = !leaver.owner();
    long now = System.currentTimeMillis();
    boolean rated = RoomSql.canScorePair(connection, owner.character(), guest.character(), true, now);
    int ownerDelta = rated ? computeOwnerEloDelta(connection, owner.character(), guest.character(), ownerWins) : 0;
    int winnerId = ownerWins ? owner.character() : guest.character();
    int loserId = ownerWins ? guest.character() : owner.character();
    BattleOutcome forfeit = new BattleOutcome(winnerId, loserId, "forfeit", 0, 0, 0,
        ownerDelta, -ownerDelta, 0, 0);
    store.persistOutcome(room, owner, guest, forfeit, now, false, rated);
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
    return RoomSql.loadRating(conn, characterId);
  }

  private void requireNoPendingReceipt() throws SQLException {
    requireNoPendingReceipt(store.current(actor));
  }

  private void requireNoPendingReceipt(RoomSql.Room room) throws SQLException {
    for (RoomSql.Seat seat : room.seats()) {
      require(!isPendingState(seat.state()) && !store.hasPendingReceipt(seat.character()),
          "settlement receipt pending");
    }
  }

  private static boolean isMatchCommitted(RoomSql.Room room) {
    if (room.roundNo() > 1 || RoomSql.PHASE_BATTLE_ACTIVE.equals(room.phase())) {
      return true;
    }
    for (RoomSql.Seat seat : room.seats()) {
      if (isCombatLocked(seat.state())) {
        return true;
      }
    }
    return false;
  }

  private static boolean isMatchCommitted(
      RoomSql.RoomMeta meta, RoomSql.SeatSnapshot self, RoomSql.SeatSnapshot opponent) {
    return meta.roundNo() > 1
        || RoomSql.PHASE_BATTLE_ACTIVE.equals(meta.phase())
        || isCombatLocked(self.state())
        || isCombatLocked(opponent.state());
  }

  private static boolean isCombatLocked(String state) {
    return "LOCKED".equals(state) || "POSITIONED".equals(state);
  }

  private static boolean isPendingState(String state) {
    return state != null && state.startsWith(PENDING_PREFIX);
  }

  private static int parsePendingBattleId(String state) {
    try {
      int id = Integer.parseInt(state.substring(PENDING_PREFIX.length()));
      require(id > 0, "invalid receipt id");
      return id;
    } catch (NumberFormatException invalid) {
      throw new BusinessRejectionException("invalid receipt id");
    }
  }

  private static String nextBattleNonce() {
    byte[] bytes = new byte[BATTLE_NONCE_BYTES];
    SEED_RNG.nextBytes(bytes);
    return HexFormat.of().formatHex(bytes);
  }

  private static String ensureBattleNonce(String current) {
    return current == null || current.isBlank() ? nextBattleNonce() : current;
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
    return resolveDeterministic(
        roomId, stageId, boardWidth, ownerDeck, guestDeck, ownerId, guestId, ownerRating, guestRating, "");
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
      int guestRating,
      String serverNonce) {
    if (ownerDeck.isEmpty() || guestDeck.isEmpty()) {
      throw new BusinessRejectionException("empty deck");
    }
    String seedHex = computeSeed(roomId, stageId, ownerDeck, guestDeck, serverNonce);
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
      int roomId,
      String stageId,
      List<PlacedCard> ownerDeck,
      List<PlacedCard> guestDeck,
      String serverNonce) {
    StringBuilder sb = new StringBuilder();
    sb.append(roomId).append('|').append(stageId == null ? "" : stageId).append('|');
    appendDeck(sb, ownerDeck);
    sb.append('|');
    appendDeck(sb, guestDeck);
    if (serverNonce != null && !serverNonce.isEmpty()) {
      sb.append('|').append(serverNonce);
    }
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
