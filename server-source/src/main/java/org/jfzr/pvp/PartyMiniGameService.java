// 【模块职责】基于 SQLite 管理组队小游戏回合、棋盘位置、计时、真实计分与排名奖励。
// 【上游入口与下游输出】P12SocialService 按 7 个 PartyMiniGameSystem opcode 委派至此。
// 【线程模型与不变量】所有修改走 runAtomic；彻底移除固定加分假桩，结算奖励严格幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更棋盘或奖励规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.GoldSender;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.PartyAndRankActivity;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class PartyMiniGameService {
  public static final int BOARD_TILES = 24;
  public static final int DEFAULT_TIME_LIMIT_SEC = 180;
  public static final int DEFAULT_TURN_TIMEOUT_SEC = 15;
  public static final int DEFAULT_LOBBY_READY_TIMEOUT_SEC = 60;
  public static final int MIN_PLAYERS = 2;
  public static final int MAX_PLAYERS = 4;
  public static final int MIN_MODE_TYPE = 1;
  public static final int MAX_MODE_TYPE = 1000;
  public static final int RANK_ENTRY_TYPE16 =
      OpcodeHash.hash16("Apple::Protocol::FromServer::PartyMiniGameSystem::EndEventStage::RankInfo");
  public static final String ACTIVITY_RANK_ID = "PARTY_MINIGAME";
  public static final String TIMEOUT_SCHEDULER_FLAG = "jfzr.minigame.timeoutScheduler.enabled";
  public static final int S2C_TILE_REWARD = 30382;
  public static final long MINIGAME_REWARD_COOLDOWN_MS = 60_000L;
  public static final int DAILY_REWARD_MATCH_LIMIT = 10;
  public static final long MIN_REWARD_DURATION_MS = 10_000L;
  public static final int MAX_TILE_STONES_PER_MATCH = 2;
  public static final int OP_START = 0x029F;
  public static final int OP_ACTION = 0x63BE;
  public static final int OP_GOAL_EVENT_STAGE = 0x7391;
  public static final int OP_AUTO_MATCHING = 0x808B;
  public static final int OP_READY = 0x8268;
  public static final int OP_SELECT_MODE = 0x8627;
  public static final int OP_END_EVENT_STAGE = 0xB86D;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_START, OP_ACTION, OP_GOAL_EVENT_STAGE, OP_AUTO_MATCHING,
      OP_READY, OP_SELECT_MODE, OP_END_EVENT_STAGE);

  static final ConcurrentHashMap<Long, ConcurrentHashMap<Integer, Integer>>
      MATCH_PLAYER_SERIALS = new ConcurrentHashMap<>();

  @FunctionalInterface
  public interface RoomWalletSyncHook {
    void syncWallet(long matchId, int characterId, long rewardGold);
  }

  @FunctionalInterface
  public interface TileRewardPushHook {
    void pushTileReward(long matchId, int characterId, TileRewardGrant grant, Packet packet);
  }

  public record TileRewardGrant(int actorSerial, String itemId, int count, int tilePosition) {}

  public record TimeoutSweepResult(int lobbiesCleaned, int turnsAdvanced, int matchesSettled) {}

  private static volatile LongSupplier clockMillis = System::currentTimeMillis;
  private static volatile RoomWalletSyncHook roomWalletSyncHook;
  private static volatile TileRewardPushHook tileRewardPushHook;
  private static volatile IntPredicate onlineSessionChecker;

  private PartyMiniGameService() {}

  public record StartMatchResult(
      boolean started, long matchId, int firstActorId, int firstPlayerIndex, int boardIndex) {}

  public record ActionResult(
      long matchId, int turnNumber, int diceRoll, int prevPos, int newPos,
      int deltaScore, int totalScore, int timeOverCount, int nextActorId,
      TileRewardGrant tileReward, List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {
    public ActionResult(
        long matchId, int turnNumber, int diceRoll, int prevPos, int newPos,
        int deltaScore, int totalScore, int timeOverCount, int nextActorId) {
      this(matchId, turnNumber, diceRoll, prevPos, newPos,
          deltaScore, totalScore, timeOverCount, nextActorId, null, List.of());
    }
  }

  public record PlayerFinalRow(
      int rank, int characterId, String playerName, int score, long lapTimeMs, long rewardGold,
      int tileStones) {
    public PlayerFinalRow(
        int rank, int characterId, String playerName, int score, long lapTimeMs, long rewardGold) {
      this(rank, characterId, playerName, score, lapTimeMs, rewardGold, 0);
    }
  }

  public record EndStageResult(
      long matchId, boolean newlySettled, List<PlayerFinalRow> rankings,
      Map<Integer, List<P12StockSaveBridge.InventorySlotSync>> syncedSlotsByCharacter) {
    public EndStageResult(long matchId, boolean newlySettled, List<PlayerFinalRow> rankings) {
      this(matchId, newlySettled, rankings, Map.of());
    }

    public List<P12StockSaveBridge.InventorySlotSync> syncedSlotsFor(int characterId) {
      if (syncedSlotsByCharacter == null || characterId <= 0) {
        return List.of();
      }
      return syncedSlotsByCharacter.getOrDefault(characterId, List.of());
    }
  }

  public static int resolvePlayerSerial(long matchId, int characterId) {
    if (matchId <= 0L || characterId <= 0) {
      return characterId;
    }
    ConcurrentHashMap<Integer, Integer> roomSerials = MATCH_PLAYER_SERIALS.get(matchId);
    if (roomSerials != null) {
      Integer serial = roomSerials.get(characterId);
      if (serial != null && serial > 0) {
        return serial;
      }
    }
    return PartyMiniGameBroadcaster.resolveSerial(matchId, characterId);
  }

  static void registerPlayerSerial(long matchId, int characterId, Session session) {
    if (matchId <= 0L || characterId <= 0 || session == null) {
      return;
    }
    int serial = session.playerSerial();
    if (serial > 0) {
      MATCH_PLAYER_SERIALS
          .computeIfAbsent(matchId, ignored -> new ConcurrentHashMap<>())
          .put(characterId, serial);
    }
  }

  static void unregisterPlayerSerial(long matchId, int characterId, boolean closeMatch) {
    if (matchId <= 0L) {
      return;
    }
    if (closeMatch) {
      MATCH_PLAYER_SERIALS.remove(matchId);
      return;
    }
    ConcurrentHashMap<Integer, Integer> roomSerials = MATCH_PLAYER_SERIALS.get(matchId);
    if (roomSerials != null) {
      roomSerials.remove(characterId);
      if (roomSerials.isEmpty()) {
        MATCH_PLAYER_SERIALS.remove(matchId, roomSerials);
      }
    }
  }

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  public static void setClock(LongSupplier clock) {
    clockMillis = clock != null ? clock : System::currentTimeMillis;
  }

  public static void resetClock() {
    clockMillis = System::currentTimeMillis;
  }

  static long nowMillis() {
    return clockMillis.getAsLong();
  }

  static IntPredicate onlineCheckerSnapshot() {
    return onlineSessionChecker;
  }

  public static void setRoomWalletSyncHook(RoomWalletSyncHook hook) {
    roomWalletSyncHook = hook;
  }

  public static void setTileRewardPushHook(TileRewardPushHook hook) {
    tileRewardPushHook = hook;
  }

  public static void setOnlineSessionChecker(IntPredicate checker) {
    onlineSessionChecker = checker;
  }

  public static void bindSessionWalletSync(GameContext context) {
    if (context == null) {
      roomWalletSyncHook = null;
      return;
    }
    roomWalletSyncHook = (matchId, characterId, rewardGold) -> {
      Session target = findOnlineSession(context, characterId);
      if (target != null) {
        GoldSender.sendVerbatim(context, target);
      }
    };
  }

  public static void bindOnlineSessionChecker(GameContext context) {
    if (context == null) {
      onlineSessionChecker = null;
      return;
    }
    onlineSessionChecker = characterId -> findOnlineSession(context, characterId) != null;
  }

  private static Session findOnlineSession(GameContext context, int characterId) {
    if (context == null || context.sessions() == null || characterId <= 0) {
      return null;
    }
    for (Session session : context.sessions().all()) {
      if (session != null && !session.isRevoked() && session.characterId() == characterId) {
        return session;
      }
    }
    return null;
  }

  public static Packet buildTileRewardPacket(TileRewardGrant grant) {
    if (grant == null || !P12BinaryWireCodec.supportsS2c(S2C_TILE_REWARD)) {
      return null;
    }
    return PartyMiniGameBroadcaster.encodeTileReward(
        grant.actorSerial(), grant.itemId(), grant.count(), grant.tilePosition());
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    PartyMiniGameSchema.ensure(conn);
  }

  public static long autoMatch(
      P12WaveStateDao dao, int characterId, String playerName, int modeType) {
    return PartyMiniGameLobby.autoMatch(dao, characterId, playerName, modeType);
  }

  public static boolean selectMode(P12WaveStateDao dao, long matchId, int actorId, int modeType) {
    return PartyMiniGameLobby.selectMode(dao, matchId, actorId, modeType);
  }

  public static boolean setReady(P12WaveStateDao dao, long matchId, int characterId, boolean ready) {
    return PartyMiniGameLobby.setReady(dao, matchId, characterId, ready);
  }

  public static boolean startMatch(P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    return startMatchDetailed(dao, matchId, actorId, nowMillis).started();
  }

  public static StartMatchResult startMatchDetailed(
      P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    if (dao == null || matchId <= 0L || actorId <= 0) {
      return new StartMatchResult(false, matchId, 0, 0, 0);
    }
    return dao.runAtomic(true, conn -> PartyMiniGameLobby.startMatchAtomic(conn, matchId, actorId, nowMillis));
  }

  public static ActionResult performAction(
      P12WaveStateDao dao, long matchId, int characterId, int requestedRoll, long nowMillis) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      throw new BusinessRejectionException("Invalid minigame action");
    }
    int dice = requestedRoll >= 1 && requestedRoll <= 6
        ? requestedRoll
        : 1 + (int) (Math.abs((nowMillis ^ (characterId * 31L)) % 6L));
    return dao.runAtomic(true, conn -> PartyMiniGameBoard.actionAtomic(conn, matchId, characterId, dice, nowMillis));
  }

  public static long goalEventStage(
      P12WaveStateDao dao, long matchId, int characterId, long nowMillis) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      throw new BusinessRejectionException("Invalid minigame goal report");
    }
    return dao.runAtomic(true, conn -> PartyMiniGameBoard.goalEventStageAtomic(conn, matchId, characterId, nowMillis));
  }

  public static EndStageResult endEventStage(P12WaveStateDao dao, long matchId, long nowMillis) {
    return endEventStage(dao, matchId, 0, nowMillis);
  }

  public static EndStageResult endEventStage(
      P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    if (dao == null || matchId <= 0L || actorId < 0) {
      throw new BusinessRejectionException("Invalid minigame end request");
    }
    EndStageResult result = dao.runAtomic(true, conn -> PartyMiniGameSettlement.settle(conn, matchId, actorId, nowMillis));
    if (result != null && result.newlySettled()) {
      unregisterPlayerSerial(result.matchId(), 0, true);
      PartyMiniGameBroadcaster.clearRoom(result.matchId());
    }
    afterMatchSettled(dao, result, 0);
    return result;
  }

  static void afterMatchSettled(
      P12WaveStateDao dao, EndStageResult result, int excludeWalletSyncCharacterId) {
    if (result == null || !result.newlySettled()) {
      return;
    }
    for (PlayerFinalRow row : result.rankings()) {
      if (row.score() > 0 && row.rewardGold() > 0L) {
        PartyAndRankActivity.addActivityScore(
            dao, ACTIVITY_RANK_ID, row.characterId(), row.playerName(), row.score());
      }
    }
    RoomWalletSyncHook hook = roomWalletSyncHook;
    if (hook == null) {
      return;
    }
    IntPredicate onlineChecker = onlineSessionChecker;
    for (PlayerFinalRow row : result.rankings()) {
      // A positive acting player receives the wallet packet in the direct reply.
      if (row.characterId() == excludeWalletSyncCharacterId && row.rewardGold() > 0L) {
        continue;
      }
      if (onlineChecker == null || onlineChecker.test(row.characterId())) {
        hook.syncWallet(result.matchId(), row.characterId(), row.rewardGold());
      }
    }
  }

  public static void setPacketSender(BiConsumer<Session, Packet> sender) {
    PartyMiniGameBroadcaster.setPacketSender(sender);
  }

  public static void resetPacketSender() {
    PartyMiniGameBroadcaster.resetPacketSender();
  }

  public static int roomSessionCount(long matchId) {
    return PartyMiniGameBroadcaster.roomSessionCount(matchId);
  }

  public static boolean hasRoom(long matchId) {
    return PartyMiniGameBroadcaster.hasRoom(matchId);
  }

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    PartyMiniGamePackets.handlePacket(dao, characterId, session, packet, overrides);
  }

  public static boolean kickPlayer(P12WaveStateDao dao, long matchId, int targetCharacterId) {
    return PartyMiniGameRoster.kickPlayer(dao, matchId, targetCharacterId);
  }

  public static void onDisconnect(P12WaveStateDao dao, int characterId) {
    PartyMiniGameRoster.onDisconnect(dao, characterId);
  }

  static void notifyTileReward(
      long matchId, int characterId, int serial, TileRewardGrant rawGrant) {
    TileRewardPushHook hook = tileRewardPushHook;
    if (hook == null) {
      return;
    }
    TileRewardGrant grant = new TileRewardGrant(
        serial, rawGrant.itemId(), rawGrant.count(), rawGrant.tilePosition());
    hook.pushTileReward(matchId, characterId, grant, buildTileRewardPacket(grant));
  }

  public static int cleanupStaleMatchesOnStartup(P12WaveStateDao dao, long nowMillis) {
    return PartyMiniGameTimeouts.cleanupStaleMatchesOnStartup(dao, nowMillis);
  }

  public static TimeoutSweepResult processTimeouts(P12WaveStateDao dao) {
    return PartyMiniGameTimeouts.processTimeouts(dao, nowMillis());
  }

  public static TimeoutSweepResult processTimeouts(P12WaveStateDao dao, long nowMillis) {
    return PartyMiniGameTimeouts.processTimeouts(dao, nowMillis);
  }

  public static void startTimeoutScheduler(P12WaveStateDao dao, long intervalMillis) {
    PartyMiniGameTimeouts.startTimeoutScheduler(dao, intervalMillis);
  }

  public static void stopTimeoutScheduler() {
    PartyMiniGameTimeouts.stopTimeoutScheduler();
  }
}
