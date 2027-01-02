// 【模块职责】基于 SQLite 管理组队小游戏回合、棋盘位置、计时、真实计分与排名奖励。
// 【上游入口与下游输出】P12SocialService 按 7 个 PartyMiniGameSystem opcode 委派至此。
// 【线程模型与不变量】所有修改走 runAtomic；彻底移除固定加分假桩，结算奖励严格幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更棋盘或奖励规则后运行 PhaseEPvpRaidRegression。
package org.jfzr.pvp;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.IntPredicate;
import java.util.function.LongSupplier;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.expansion.l007.L007ActionAntiCheatShield;
import org.jfzr.expansion.l007.L007ActionAntiCheatShield.ShieldDecision;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.GoldSender;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.PartyAndRankActivity;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.world.zenithboss.WorldBossQueries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PartyMiniGameService {
  private static final Logger log = LoggerFactory.getLogger(PartyMiniGameService.class);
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
  private static final String TILE_REWARD_ITEM_ID = "Event_Bind_EnhanceStone";
  private static final long DAY_MS = 86_400_000L;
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

  private static final ConcurrentHashMap<Long, ConcurrentHashMap<Integer, Integer>>
      MATCH_PLAYER_SERIALS = new ConcurrentHashMap<>();

  private record TileRewardSpec(String itemId, int count) {}

  private static final Map<Integer, TileRewardSpec> TILE_REWARD_TABLE = Map.of(
      0, new TileRewardSpec("Event_Bind_EnhanceStone", 1),
      6, new TileRewardSpec("Event_Bind_EnhanceStone", 1),
      12, new TileRewardSpec("Event_Bind_EnhanceStone", 1),
      18, new TileRewardSpec("Event_Bind_EnhanceStone", 1));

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
  private static final Object SCHEDULER_LOCK = new Object();
  private static ScheduledExecutorService timeoutScheduler;

  private static final String[] SCHEMA_DDL = {
    "CREATE TABLE IF NOT EXISTS minigame_match (match_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "party_id TEXT NOT NULL,mode_type INTEGER NOT NULL,board_index INTEGER NOT NULL,"
        + "state TEXT NOT NULL,host_id INTEGER NOT NULL DEFAULT 0,"
        + "current_turn INTEGER NOT NULL DEFAULT 0,"
        + "max_rounds INTEGER NOT NULL DEFAULT 10,active_actor_id INTEGER NOT NULL DEFAULT 0,"
        + "created_at INTEGER NOT NULL DEFAULT 0,turn_started_at INTEGER NOT NULL DEFAULT 0,"
        + "started_at INTEGER NOT NULL DEFAULT 0,time_limit_sec INTEGER NOT NULL DEFAULT 180,"
        + "ended_at INTEGER NOT NULL DEFAULT 0,reward_granted INTEGER NOT NULL DEFAULT 0)",
    "CREATE TABLE IF NOT EXISTS minigame_player (match_id INTEGER NOT NULL,"
        + "character_id INTEGER NOT NULL,player_name TEXT NOT NULL,"
        + "is_ready INTEGER NOT NULL DEFAULT 0,board_position INTEGER NOT NULL DEFAULT 0,"
        + "score INTEGER NOT NULL DEFAULT 0,laps_completed INTEGER NOT NULL DEFAULT 0,"
        + "lap_time_ms INTEGER NOT NULL DEFAULT 0,"
        + "time_over_count INTEGER NOT NULL DEFAULT 0,rank_order INTEGER NOT NULL DEFAULT 0,"
        + "reward_gold INTEGER NOT NULL DEFAULT 0,reward_claimed INTEGER NOT NULL DEFAULT 0,"
        + "pending_tile_stones INTEGER NOT NULL DEFAULT 0,"
        + "granted_tile_stones INTEGER NOT NULL DEFAULT 0,"
        + "updated_at INTEGER NOT NULL,PRIMARY KEY (match_id,character_id))",
    "CREATE TABLE IF NOT EXISTS minigame_round_log (log_id INTEGER PRIMARY KEY AUTOINCREMENT,"
        + "match_id INTEGER NOT NULL,round_number INTEGER NOT NULL,character_id INTEGER NOT NULL,"
        + "dice_roll INTEGER NOT NULL,prev_position INTEGER NOT NULL,new_position INTEGER NOT NULL,"
        + "delta_score INTEGER NOT NULL,is_auto_timeout INTEGER NOT NULL DEFAULT 0,"
        + "created_at INTEGER NOT NULL)"
  };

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

  private static void registerPlayerSerial(long matchId, int characterId, Session session) {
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

  private static void unregisterPlayerSerial(long matchId, int characterId, boolean closeMatch) {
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

  public static void resetAntiCheatState(int characterId) {
    L007ActionAntiCheatShield.shared().resetCharacterState(characterId);
  }

  private static long nowMillis() {
    return clockMillis.getAsLong();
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
    try (Statement stmt = conn.createStatement()) {
      for (String ddl : SCHEMA_DDL) {
        stmt.execute(ddl);
      }
    }
    ensureColumn(conn, "minigame_match", "host_id", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "minigame_match", "created_at", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "minigame_match", "turn_started_at", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "minigame_player", "laps_completed", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "minigame_player", "pending_tile_stones", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "minigame_player", "granted_tile_stones", "INTEGER NOT NULL DEFAULT 0");
    ensureColumn(conn, "minigame_round_log", "is_auto_timeout", "INTEGER NOT NULL DEFAULT 0");
  }

  private static void ensureColumn(
      Connection conn, String table, String column, String definition) throws SQLException {
    try (Statement stmt = conn.createStatement();
        ResultSet rs = stmt.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return;
        }
      }
    }
    try (Statement alter = conn.createStatement()) {
      alter.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }
  }

  public static long autoMatch(
      P12WaveStateDao dao, int characterId, String playerName, int modeType) {
    if (dao == null || characterId <= 0) {
      return 0L;
    }
    long matchedId = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      long activeMatch = findActiveMatchIdInConn(conn, characterId);
      if (activeMatch > 0L) {
        return activeMatch;
      }
      long now = nowMillis();
      long accountId = PvpMatchStore.resolveAccountId(conn, characterId);
      if (accountId > 0L && hasSameAccountActiveMatch(conn, characterId, accountId)) {
        return 0L;
      }
      long matchId = findOpenLobby(conn, modeType, accountId);
      if (matchId <= 0L) {
        matchId = createLobby(conn, characterId, modeType, now);
      }
      upsertPlayer(conn, matchId, characterId, playerName, now);
      return matchId;
    });
    if (matchedId > 0L) {
      L007ActionAntiCheatShield.shared().registerActiveMatch(characterId, matchedId);
    }
    return matchedId;
  }

  private static boolean hasSameAccountActiveMatch(
      Connection conn, int characterId, long accountId) throws SQLException {
    String sql = "SELECT 1 FROM minigame_match m "
        + "JOIN minigame_player p ON p.match_id=m.match_id "
        + "JOIN game_character gc ON gc.id=p.character_id "
        + "WHERE m.state<>'ENDED' AND p.character_id<>? AND gc.account_id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setLong(2, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long findOpenLobby(Connection conn, int modeType, long accountId)
      throws SQLException {
    IntPredicate checker = onlineSessionChecker;
    String sql = accountId > 0L
        ? "SELECT m.match_id FROM minigame_match m WHERE m.state='LOBBY' AND m.mode_type=? "
            + "AND (SELECT COUNT(*) FROM minigame_player p WHERE p.match_id=m.match_id) < ? "
            + "AND NOT EXISTS (SELECT 1 FROM minigame_player p "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE p.match_id=m.match_id AND gc.account_id=?) "
            + "ORDER BY m.match_id ASC"
        : "SELECT m.match_id FROM minigame_match m WHERE m.state='LOBBY' AND m.mode_type=? "
            + "AND (SELECT COUNT(*) FROM minigame_player p WHERE p.match_id=m.match_id) < ? "
            + "ORDER BY m.match_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, modeType);
      ps.setInt(2, MAX_PLAYERS);
      if (accountId > 0L) {
        ps.setLong(3, accountId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          long candidateId = rs.getLong(1);
          if (checker == null || hasOnlineMember(conn, candidateId, checker)) {
            return candidateId;
          }
        }
        return 0L;
      }
    }
  }

  private static boolean hasOnlineMember(
      Connection conn, long matchId, IntPredicate checker) throws SQLException {
    for (int memberId : loadRemainingPlayerIds(conn, matchId)) {
      if (checker.test(memberId)) {
        return true;
      }
    }
    return false;
  }

  private static long createLobby(
      Connection conn, int hostId, int modeType, long now) throws SQLException {
    String sql = "INSERT INTO minigame_match(party_id,mode_type,board_index,state,host_id,"
        + "created_at,time_limit_sec) VALUES(?,?,1,'LOBBY',?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, "mg-" + hostId);
      ps.setInt(2, modeType);
      ps.setInt(3, hostId);
      ps.setLong(4, now);
      ps.setInt(5, DEFAULT_TIME_LIMIT_SEC);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  public static boolean selectMode(P12WaveStateDao dao, long matchId, int actorId, int modeType) {
    if (dao == null || matchId <= 0L || actorId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET mode_type=? WHERE match_id=? AND state='LOBBY' AND host_id=?")) {
        ps.setInt(1, modeType);
        ps.setLong(2, matchId);
        ps.setInt(3, actorId);
        if (ps.executeUpdate() == 1) {
          return true;
        }
      }
      healStaleMatchIndexInConn(conn, matchId, actorId);
      return false;
    });
  }

  public static boolean setReady(P12WaveStateDao dao, long matchId, int characterId, boolean ready) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      return false;
    }
    return dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_player SET is_ready=?, updated_at=? WHERE match_id=? AND character_id=? "
              + "AND EXISTS (SELECT 1 FROM minigame_match WHERE match_id=? AND state='LOBBY')")) {
        ps.setInt(1, ready ? 1 : 0);
        ps.setLong(2, nowMillis());
        ps.setLong(3, matchId);
        ps.setInt(4, characterId);
        ps.setLong(5, matchId);
        if (ps.executeUpdate() == 1) {
          return true;
        }
      }
      healStaleMatchIndexInConn(conn, matchId, characterId);
      return false;
    });
  }

  public static boolean startMatch(P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    return startMatchDetailed(dao, matchId, actorId, nowMillis).started();
  }

  public static StartMatchResult startMatchDetailed(
      P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    if (dao == null || matchId <= 0L || actorId <= 0) {
      return new StartMatchResult(false, matchId, 0, 0, 0);
    }
    return dao.runAtomic(true, conn -> startMatchAtomic(conn, matchId, actorId, nowMillis));
  }

  private static StartMatchResult startMatchAtomic(
      Connection conn, long matchId, int actorId, long nowMillis) throws SQLException {
    ensureSchema(conn);
    int boardIndex = 1;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, host_id, board_index FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
          return new StartMatchResult(false, matchId, 0, 0, 0);
        }
        String state = rs.getString(1);
        if ("ENDED".equals(state)) {
          L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
          return new StartMatchResult(false, matchId, 0, 0, 0);
        }
        if (!"LOBBY".equals(state) || rs.getInt(2) != actorId) {
          if (!isPlayerInMatch(conn, matchId, actorId)) {
            L007ActionAntiCheatShield.shared().unregisterActiveMatch(actorId);
          }
          return new StartMatchResult(false, matchId, 0, 0, 0);
        }
        boardIndex = rs.getInt(3);
      }
    }
    List<Integer> orderedIds = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id, is_ready FROM minigame_player WHERE match_id=? ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          if (rs.getInt(2) == 0) {
            return new StartMatchResult(false, matchId, 0, 0, 0);
          }
          orderedIds.add(rs.getInt(1));
        }
      }
    }
    if (orderedIds.size() < MIN_PLAYERS) {
      return new StartMatchResult(false, matchId, 0, 0, 0);
    }
    int firstActorId = orderedIds.getFirst();
    int firstPlayerIndex = orderedIds.indexOf(firstActorId);
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_match SET state='PLAYING', active_actor_id=?, started_at=?, "
            + "turn_started_at=?, current_turn=0 WHERE match_id=? AND state='LOBBY'")) {
      ps.setInt(1, firstActorId);
      ps.setLong(2, nowMillis);
      ps.setLong(3, nowMillis);
      ps.setLong(4, matchId);
      if (ps.executeUpdate() != 1) {
        return new StartMatchResult(false, matchId, 0, 0, 0);
      }
      return new StartMatchResult(true, matchId, firstActorId, firstPlayerIndex, boardIndex);
    }
  }

  public static ActionResult performAction(
      P12WaveStateDao dao, long matchId, int characterId, int requestedRoll, long nowMillis) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      throw new BusinessRejectionException("Invalid minigame action");
    }
    int dice = requestedRoll >= 1 && requestedRoll <= 6
        ? requestedRoll
        : L007ActionAntiCheatShield.shared().rollAuthoritativeDice();
    return dao.runAtomic(true, conn -> actionAtomic(conn, matchId, characterId, dice, nowMillis));
  }

  private record PlayerActionState(int prevPos, int prevScore, int timeOvers) {}

  private static ActionResult actionAtomic(
      Connection conn, long matchId, int characterId, int dice, long nowMillis) throws SQLException {
    ensureSchema(conn);
    long startedAt = 0L;
    int limitSec = DEFAULT_TIME_LIMIT_SEC;
    int turn = 0;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, current_turn, max_rounds, active_actor_id, started_at, time_limit_sec "
            + "FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
          throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
        }
        String state = rs.getString(1);
        if (!"PLAYING".equals(state)) {
          if ("ENDED".equals(state)) {
            L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
          }
          throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
        }
        int currentTurn = rs.getInt(2);
        int maxRounds = rs.getInt(3);
        if (rs.getInt(4) != characterId) {
          throw new BusinessRejectionException("Not active minigame actor: " + characterId);
        }
        if (currentTurn >= maxRounds) {
          throw new BusinessRejectionException("MiniGame max rounds reached: " + matchId);
        }
        turn = currentTurn + 1;
        startedAt = rs.getLong(5);
        limitSec = rs.getInt(6);
      }
    }
    boolean timedOut = startedAt > 0L && (nowMillis - startedAt) > limitSec * 1000L;
    PlayerActionState player = loadPlayerActionState(conn, matchId, characterId, timedOut);
    int rawNext = player.prevPos() + dice;
    boolean passedLap = rawNext >= BOARD_TILES;
    int newPos = rawNext % BOARD_TILES;
    int deltaScore = timedOut ? 0 : computeTileScore(dice, passedLap, newPos);
    int totalScore = Math.addExact(player.prevScore(), deltaScore);
    int nextActorId = findNextActorId(conn, matchId, characterId);
    recordActionRows(conn, matchId, turn, characterId, nextActorId, dice,
        player.prevPos(), newPos, passedLap, deltaScore, totalScore, player.timeOvers(), nowMillis);
    TileRewardOutcome tileOutcome = timedOut
        ? TileRewardOutcome.NONE
        : tryStageTileReward(conn, matchId, characterId, newPos, nowMillis);
    return new ActionResult(
        matchId, turn, dice, player.prevPos(), newPos, deltaScore, totalScore,
        player.timeOvers(), nextActorId, tileOutcome.grant(), tileOutcome.syncedSlots());
  }

  private record TileRewardOutcome(
      TileRewardGrant grant, List<P12StockSaveBridge.InventorySlotSync> syncedSlots) {
    private static final TileRewardOutcome NONE = new TileRewardOutcome(null, List.of());
  }

  private static TileRewardOutcome tryStageTileReward(
      Connection conn, long matchId, int characterId, int tilePosition, long nowMillis)
      throws SQLException {
    TileRewardSpec spec = TILE_REWARD_TABLE.get(tilePosition);
    if (spec == null || !isTileRewardItemUsable(conn, spec.itemId())) {
      return TileRewardOutcome.NONE;
    }
    int currentPending = queryPendingTileStones(conn, matchId, characterId);
    int remainingCap = Math.max(0, MAX_TILE_STONES_PER_MATCH - currentPending);
    int allowedDelta = Math.min(spec.count(), remainingCap);
    if (allowedDelta <= 0) {
      return TileRewardOutcome.NONE;
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_player SET pending_tile_stones=pending_tile_stones+?, updated_at=? "
            + "WHERE match_id=? AND character_id=?")) {
      up.setInt(1, allowedDelta);
      up.setLong(2, nowMillis);
      up.setLong(3, matchId);
      up.setInt(4, characterId);
      if (up.executeUpdate() != 1) {
        return TileRewardOutcome.NONE;
      }
    }
    TileRewardGrant grant = new TileRewardGrant(
        characterId, spec.itemId(), allowedDelta, tilePosition);
    return new TileRewardOutcome(grant, List.of());
  }

  private static int queryPendingTileStones(Connection conn, long matchId, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT pending_tile_stones FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? Math.max(0, rs.getInt(1)) : 0;
      }
    }
  }

  private static boolean isTileRewardItemUsable(Connection conn, String itemId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "ItemInfo")
        || !PvpMatchService.hasTable(conn, "inventory_tab_map")
        || !PvpMatchService.hasTable(conn, "character_inventory")) {
      return false;
    }
    String sql = "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m "
        + "ON m.code=i.InventoryTab AND m.code<>'PENDING' WHERE i.Id=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static PlayerActionState loadPlayerActionState(
      Connection conn, long matchId, int characterId, boolean timedOut) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT board_position, score, time_over_count FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          L007ActionAntiCheatShield.shared().unregisterActiveMatch(characterId);
          throw new BusinessRejectionException("Player not in minigame: " + characterId);
        }
        int timeOvers = rs.getInt(3) + (timedOut ? 1 : 0);
        return new PlayerActionState(rs.getInt(1), rs.getInt(2), timeOvers);
      }
    }
  }

  private static int findNextActorId(Connection conn, long matchId, int currentActorId)
      throws SQLException {
    List<Integer> players = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id FROM minigame_player WHERE match_id=? ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          players.add(rs.getInt(1));
        }
      }
    }
    int idx = players.indexOf(currentActorId);
    return players.get((idx + 1) % players.size());
  }

  private static int computeTileScore(int dice, boolean passedLap, int tile) {
    int tileBonus = 5;
    if (tile % 6 == 0) {
      tileBonus = 45;
    } else if (tile % 3 == 0) {
      tileBonus = 20;
    }
    int lapBonus = passedLap ? 120 : 0;
    return dice * 10 + tileBonus + lapBonus;
  }

  public static long goalEventStage(
      P12WaveStateDao dao, long matchId, int characterId, long nowMillis) {
    if (dao == null || matchId <= 0L || characterId <= 0) {
      throw new BusinessRejectionException("Invalid minigame goal report");
    }
    return dao.runAtomic(true, conn -> goalEventStageAtomic(conn, matchId, characterId, nowMillis));
  }

  private static long goalEventStageAtomic(
      Connection conn, long matchId, int characterId, long nowMillis) throws SQLException {
    ensureSchema(conn);
    long startedAt = 0L;
    int limitSec = DEFAULT_TIME_LIMIT_SEC;
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, started_at, time_limit_sec FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
          throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
        }
        String state = rs.getString(1);
        if (!"PLAYING".equals(state)) {
          if ("ENDED".equals(state)) {
            L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
          }
          throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
        }
        startedAt = rs.getLong(2);
        limitSec = rs.getInt(3);
      }
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT laps_completed, lap_time_ms FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          L007ActionAntiCheatShield.shared().unregisterActiveMatch(characterId);
          throw new BusinessRejectionException("Player not in minigame: " + characterId);
        }
        if (rs.getInt(1) < 1) {
          throw new BusinessRejectionException("Player has not completed a lap: " + characterId);
        }
        if (rs.getLong(2) != 0L) {
          throw new BusinessRejectionException("Player goal already recorded: " + characterId);
        }
      }
    }
    long lapMs = Math.max(1L, nowMillis - startedAt);
    long limitMs = Math.max(1000L, limitSec * 1000L);
    int speedBonus = lapMs < limitMs ? (int) ((limitMs - lapMs) / 1000L) : 0;
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_player SET lap_time_ms=?, score=score+?, updated_at=? "
            + "WHERE match_id=? AND character_id=? AND lap_time_ms=0")) {
      up.setLong(1, lapMs);
      up.setInt(2, speedBonus);
      up.setLong(3, nowMillis);
      up.setLong(4, matchId);
      up.setInt(5, characterId);
      if (up.executeUpdate() != 1) {
        throw new BusinessRejectionException("Player goal already recorded: " + characterId);
      }
    }
    return lapMs;
  }

  public static EndStageResult endEventStage(P12WaveStateDao dao, long matchId, long nowMillis) {
    return endEventStage(dao, matchId, 0, nowMillis);
  }

  public static EndStageResult endEventStage(
      P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    if (dao == null || matchId <= 0L || actorId < 0) {
      throw new BusinessRejectionException("Invalid minigame end request");
    }
    EndStageResult result = dao.runAtomic(true, conn -> endStageAtomic(conn, matchId, actorId, nowMillis));
    if (result != null && result.newlySettled()) {
      unregisterPlayerSerial(result.matchId(), 0, true);
      PartyMiniGameBroadcaster.clearRoom(result.matchId());
      L007ActionAntiCheatShield.shared().clearMatchIndex(result.matchId());
    }
    afterMatchSettled(dao, result, 0);
    return result;
  }

  private static EndStageResult endEventStageForPacket(
      P12WaveStateDao dao, long matchId, int actorId, long nowMillis) {
    if (dao == null || matchId <= 0L || actorId <= 0) {
      throw new BusinessRejectionException("Invalid minigame end request");
    }
    EndStageResult result =
        dao.runAtomic(true, conn -> endStageAtomic(conn, matchId, actorId, nowMillis));
    if (result != null && result.newlySettled()) {
      L007ActionAntiCheatShield.shared().clearMatchIndex(result.matchId());
    }
    afterMatchSettled(dao, result, actorId);
    return result;
  }

  private static void afterMatchSettled(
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
      if (excludeWalletSyncCharacterId > 0 && row.characterId() == excludeWalletSyncCharacterId) {
        continue;
      }
      if (row.rewardGold() > 0L && (onlineChecker == null || onlineChecker.test(row.characterId()))) {
        hook.syncWallet(result.matchId(), row.characterId(), row.rewardGold());
      }
    }
  }

  private static boolean hasPositiveRewardForActor(EndStageResult result, int actorId) {
    if (result == null || result.rankings() == null || actorId <= 0) {
      return false;
    }
    for (PlayerFinalRow row : result.rankings()) {
      if (row.characterId() == actorId && row.rewardGold() > 0L) {
        return true;
      }
    }
    return false;
  }

  private record MatchEndSnapshot(
      String state, int rewardGranted, int currentTurn, int maxRounds,
      long startedAt, int limitSec, int hostId) {}

  private static MatchEndSnapshot loadMatchEndSnapshot(Connection conn, long matchId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state, reward_granted, current_turn, max_rounds, started_at, time_limit_sec, host_id "
            + "FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
          throw new BusinessRejectionException("MiniGame match not found: " + matchId);
        }
        return new MatchEndSnapshot(
            rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
            rs.getLong(5), rs.getInt(6), rs.getInt(7));
      }
    }
  }

  private static boolean isPlayerInMatch(Connection conn, long matchId, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT 1 FROM minigame_player WHERE match_id=? AND character_id=?")) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static EndStageResult endStageAtomic(
      Connection conn, long matchId, int actorId, long nowMillis) throws SQLException {
    ensureSchema(conn);
    MatchEndSnapshot snap = loadMatchEndSnapshot(conn, matchId);
    if (actorId > 0 && !isPlayerInMatch(conn, matchId, actorId)) {
      L007ActionAntiCheatShield.shared().unregisterActiveMatch(actorId);
      throw new BusinessRejectionException("Player not in minigame: " + actorId);
    }
    if (snap.rewardGranted() != 0) {
      L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
      return new EndStageResult(matchId, false, loadRankedPlayers(conn, matchId, false));
    }
    if (!"PLAYING".equals(snap.state())) {
      if ("ENDED".equals(snap.state())) {
        L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
      }
      throw new BusinessRejectionException("MiniGame match not PLAYING: " + matchId);
    }
    List<PlayerFinalRow> ordered = loadRankedPlayers(conn, matchId, true);
    if (ordered.size() < MIN_PLAYERS) {
      throw new BusinessRejectionException("MiniGame has insufficient players: " + matchId);
    }
    boolean reachedMaxRounds = snap.currentTurn() >= snap.maxRounds();
    boolean timedOut = snap.startedAt() > 0L
        && (nowMillis - snap.startedAt()) >= snap.limitSec() * 1000L;
    boolean anyGoal = ordered.stream().anyMatch(row -> row.lapTimeMs() > 0L);
    boolean allGoals = ordered.stream().allMatch(row -> row.lapTimeMs() > 0L);
    boolean hostOrInternalGoalEnd = anyGoal && (actorId == 0 || actorId == snap.hostId());
    if (!reachedMaxRounds && !timedOut && !allGoals && !hostOrInternalGoalEnd) {
      throw new BusinessRejectionException("MiniGame completion condition not met: " + matchId);
    }
    int manualActionCount = queryManualActionCount(conn, matchId);
    if (manualActionCount == 0 && (timedOut || reachedMaxRounds)) {
      List<PlayerFinalRow> zeroRows = ordered.stream()
          .map(r -> new PlayerFinalRow(
              r.rank(), r.characterId(), r.playerName(), r.score(), r.lapTimeMs(), 0L, 0))
          .toList();
      updatePlayerSettlementRows(conn, matchId, zeroRows, nowMillis, false);
      closeMatchWithoutReward(conn, matchId, nowMillis);
      return new EndStageResult(matchId, true, zeroRows, Map.of());
    }
    List<PlayerFinalRow> cappedRows = applyRewardCaps(conn, ordered, snap.startedAt(), nowMillis);
    SettlementOutcome settled = settleMatchRows(conn, matchId, cappedRows, nowMillis);
    return new EndStageResult(matchId, true, settled.rankings(), settled.syncedByCharacter());
  }

  private record SettlementOutcome(
      List<PlayerFinalRow> rankings,
      Map<Integer, List<P12StockSaveBridge.InventorySlotSync>> syncedByCharacter) {}
  private static int queryManualActionCount(Connection conn, long matchId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM minigame_round_log WHERE match_id=? AND is_auto_timeout=0")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<PlayerFinalRow> applyRewardCaps(
      Connection conn, List<PlayerFinalRow> ordered, long startedAt, long nowMillis)
      throws SQLException {
    long[] accountIds = new long[ordered.size()];
    Set<Long> seenAccounts = new HashSet<>();
    boolean hasSameAccountPlayers = false;
    for (int i = 0; i < ordered.size(); i++) {
      long accountId = PvpMatchStore.resolveAccountId(conn, ordered.get(i).characterId());
      accountIds[i] = accountId;
      if (accountId > 0L && !seenAccounts.add(accountId)) {
        hasSameAccountPlayers = true;
      }
    }
    long matchDurationMs = startedAt > 0L ? nowMillis - startedAt : MIN_REWARD_DURATION_MS;
    List<PlayerFinalRow> capped = new ArrayList<>(ordered.size());
    for (int i = 0; i < ordered.size(); i++) {
      PlayerFinalRow row = ordered.get(i);
      boolean eligible = !hasSameAccountPlayers
          && (row.rewardGold() > 0L || row.tileStones() > 0)
          && isEligibleForMatchReward(
              conn, row.characterId(), accountIds[i], matchDurationMs, nowMillis);
      long gold = eligible ? row.rewardGold() : 0L;
      int stones = eligible ? Math.min(MAX_TILE_STONES_PER_MATCH, Math.max(0, row.tileStones())) : 0;
      capped.add(new PlayerFinalRow(
          row.rank(), row.characterId(), row.playerName(), row.score(), row.lapTimeMs(), gold, stones));
    }
    return capped;
  }

  private static boolean isEligibleForMatchReward(
      Connection conn, int characterId, long accountId, long matchDurationMs, long nowMillis)
      throws SQLException {
    if (matchDurationMs < MIN_REWARD_DURATION_MS) {
      return false;
    }
    long lastEndedAt = queryLastRewardedMatchEndedAt(conn, characterId, accountId);
    if (lastEndedAt > 0L && nowMillis - lastEndedAt < MINIGAME_REWARD_COOLDOWN_MS) {
      return false;
    }
    long dayStart = nowMillis - Math.floorMod(nowMillis, DAY_MS);
    return queryDailyRewardedMatchCount(conn, characterId, accountId, dayStart)
        < DAILY_REWARD_MATCH_LIMIT;
  }

  private static long queryLastRewardedMatchEndedAt(
      Connection conn, int characterId, long accountId) throws SQLException {
    String sql = accountId > 0L
        ? "SELECT COALESCE(MAX(m.ended_at), 0) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE m.state='ENDED' AND (p.reward_gold>0 OR p.granted_tile_stones>0) "
            + "AND gc.account_id=?"
        : "SELECT COALESCE(MAX(m.ended_at), 0) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "WHERE m.state='ENDED' AND (p.reward_gold>0 OR p.granted_tile_stones>0) "
            + "AND p.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (accountId > 0L) {
        ps.setLong(1, accountId);
      } else {
        ps.setInt(1, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int queryDailyRewardedMatchCount(
      Connection conn, int characterId, long accountId, long dayStart) throws SQLException {
    String sql = accountId > 0L
        ? "SELECT COUNT(*) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "JOIN game_character gc ON gc.id=p.character_id "
            + "WHERE m.state='ENDED' AND (p.reward_gold>0 OR p.granted_tile_stones>0) "
            + "AND m.ended_at>=? AND gc.account_id=?"
        : "SELECT COUNT(*) FROM minigame_player p "
            + "JOIN minigame_match m ON m.match_id=p.match_id "
            + "WHERE m.state='ENDED' AND (p.reward_gold>0 OR p.granted_tile_stones>0) "
            + "AND m.ended_at>=? AND p.character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, dayStart);
      if (accountId > 0L) {
        ps.setLong(2, accountId);
      } else {
        ps.setInt(2, characterId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static SettlementOutcome settleMatchRows(
      Connection conn, long matchId, List<PlayerFinalRow> ordered, long nowMillis)
      throws SQLException {
    SettlementOutcome outcome = updatePlayerSettlementRows(conn, matchId, ordered, nowMillis, true);
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET state='ENDED', reward_granted=1, ended_at=? WHERE match_id=?")) {
      up.setLong(1, nowMillis);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
    return outcome;
  }

  private static SettlementOutcome updatePlayerSettlementRows(
      Connection conn, long matchId, List<PlayerFinalRow> ordered, long nowMillis,
      boolean creditWallets) throws SQLException {
    List<PlayerFinalRow> finalRows = new ArrayList<>(ordered.size());
    Map<Integer, List<P12StockSaveBridge.InventorySlotSync>> syncedByChar = new LinkedHashMap<>();
    for (PlayerFinalRow row : ordered) {
      List<P12StockSaveBridge.InventorySlotSync> slots = creditWallets && row.tileStones() > 0
          ? grantSettledTileStones(conn, matchId, row.characterId(), row.tileStones())
          : List.of();
      int grantedStones = slots.isEmpty() ? 0 : row.tileStones();
      if (!slots.isEmpty()) {
        syncedByChar.put(row.characterId(), slots);
      }
      persistPlayerSettlementRow(conn, matchId, row, grantedStones, nowMillis);
      if (creditWallets && row.rewardGold() > 0L) {
        PvpMatchStore.creditWalletIfPresent(conn, row.characterId(), row.rewardGold(), 0L);
      }
      finalRows.add(new PlayerFinalRow(
          row.rank(), row.characterId(), row.playerName(), row.score(), row.lapTimeMs(),
          row.rewardGold(), grantedStones));
    }
    return new SettlementOutcome(List.copyOf(finalRows), Map.copyOf(syncedByChar));
  }

  private static void persistPlayerSettlementRow(
      Connection conn, long matchId, PlayerFinalRow row, int grantedStones, long nowMillis)
      throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_player SET rank_order=?, reward_gold=?, pending_tile_stones=0, "
            + "granted_tile_stones=?, reward_claimed=1, updated_at=? "
            + "WHERE match_id=? AND character_id=?")) {
      up.setInt(1, row.rank());
      up.setLong(2, row.rewardGold());
      up.setInt(3, grantedStones);
      up.setLong(4, nowMillis);
      up.setLong(5, matchId);
      up.setInt(6, row.characterId());
      up.executeUpdate();
    }
  }

  private static List<P12StockSaveBridge.InventorySlotSync> grantSettledTileStones(
      Connection conn, long matchId, int characterId, int stones) throws SQLException {
    if (stones <= 0 || !isTileRewardItemUsable(conn, TILE_REWARD_ITEM_ID)) {
      return List.of();
    }
    try {
      List<FeatureDb.InventoryChange> changes =
          RewardInventory.give(conn, characterId, TILE_REWARD_ITEM_ID, stones);
      if (changes.isEmpty()) {
        return List.of();
      }
      List<P12StockSaveBridge.InventorySlotSync> slots = new ArrayList<>(changes.size());
      for (FeatureDb.InventoryChange change : changes) {
        slots.add(new P12StockSaveBridge.InventorySlotSync(
            change.item().tab(), change.item().slot(), change.added()));
      }
      return List.copyOf(slots);
    } catch (RewardInventory.Full full) {
      log.warn("[minigame] settled tile reward skipped (inventory full) match={} char={} stones={}",
          matchId, characterId, stones);
      return List.of();
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception ex) {
      log.warn("[minigame] settled tile reward skipped match={} char={} stones={}: {}",
          matchId, characterId, stones, ex.getMessage());
      return List.of();
    }
  }

  private static List<PlayerFinalRow> loadRankedPlayers(
      Connection conn, long matchId, boolean computeRewards) throws SQLException {
    String sql = "SELECT p.character_id, p.player_name, p.score, p.lap_time_ms, p.reward_gold, "
        + "p.pending_tile_stones, p.granted_tile_stones, "
        + "(SELECT COUNT(*) FROM minigame_round_log r "
        + "WHERE r.match_id=p.match_id AND r.character_id=p.character_id AND r.is_auto_timeout=0) AS action_count "
        + "FROM minigame_player p WHERE p.match_id=? "
        + "ORDER BY p.score DESC, CASE WHEN p.lap_time_ms>0 THEN p.lap_time_ms ELSE 999999999 END ASC, "
        + "p.character_id ASC";
    List<PlayerFinalRow> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        int rank = 1;
        while (rs.next()) {
          int score = rs.getInt(3);
          int actionCount = rs.getInt(8);
          long reward = rs.getLong(5);
          int stones = Math.max(0, rs.getInt(7));
          if (computeRewards) {
            boolean inactive = actionCount == 0 && score == 0;
            reward = inactive ? 0L : rewardForRank(rank, score);
            stones = inactive ? 0 : Math.min(MAX_TILE_STONES_PER_MATCH, Math.max(0, rs.getInt(6)));
          }
          out.add(new PlayerFinalRow(
              rank++, rs.getInt(1), rs.getString(2), score, rs.getLong(4), reward, stones));
        }
      }
    }
    return out;
  }

  private static long rewardForRank(int rank, int score) {
    long base = 100L;
    if (rank == 1) {
      base = 500L;
    } else if (rank == 2) {
      base = 300L;
    } else if (rank == 3) {
      base = 200L;
    }
    return base + Math.max(0L, score);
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

  private record DispatchOutcome(
      long matchId, int s2cOpcode, ActionResult actionResult, EndStageResult endResult,
      boolean pointsChanged) {}

  private record DisconnectOutcome(
      long matchId, String state, String playerName, int nextActorId, boolean closedEarly) {}

  public static void handlePacket(
      P12WaveStateDao dao, int characterId, Session session, Packet packet,
      Map<String, Object> overrides) {
    if (dao == null || packet == null || overrides == null) {
      return;
    }
    int op = packet.opcode();
    long now = nowMillis();
    String name = session != null && session.account() != null ? session.account() : "";
    int serial = PartyMiniGameBroadcaster.resolveSerialFromSession(session, characterId);
    overrides.put("ActorSerial", serial);
    try {
      DispatchOutcome outcome =
          dispatchPacket(dao, characterId, session, name, serial, op, packet.body(), now, overrides);
      overrides.put("Result", 0);
      publishAfterDispatch(dao, outcome, characterId, serial, session, overrides);
    } catch (BusinessRejectionException rejected) {
      overrides.put("Result", 1);
      if (op == OP_GOAL_EVENT_STAGE || op == OP_END_EVENT_STAGE) {
        overrides.put("zenith.suppressUnresolvedReply", true);
      }
    }
  }

  private static DispatchOutcome dispatchPacket(
      P12WaveStateDao dao, int characterId, Session session, String name, int serial, int op,
      byte[] body, long now, Map<String, Object> overrides) {
    if (op == OP_AUTO_MATCHING) {
      int modeType = decodeModeType(body, "AutoMatching");
      long matchedId = autoMatch(dao, characterId, name, modeType);
      if (matchedId <= 0L) {
        throw new BusinessRejectionException("Auto match failed: " + characterId);
      }
      registerPlayerSerial(matchedId, characterId, session);
      return new DispatchOutcome(matchedId, 0, null, null, false);
    }
    if (L007ActionAntiCheatShield.GUARDED_OPCODES.contains(op)) {
      ShieldDecision decision =
          L007ActionAntiCheatShield.shared().guardPacket(dao, characterId, op, body, now);
      if (!decision.allowed()) {
        throw new BusinessRejectionException(decision.reason() + ": " + decision.detail());
      }
      long matchId = decision.matchId();
      registerPlayerSerial(matchId, characterId, session);
      return dispatchGuardedMatchPacket(
          dao, matchId, characterId, serial, op, decision.authoritativeDice(), now, overrides);
    }
    return dispatchLobbyPacket(dao, characterId, session, op, body, now, overrides);
  }

  private static DispatchOutcome dispatchGuardedMatchPacket(
      P12WaveStateDao dao, long matchId, int characterId, int serial, int op,
      int authoritativeDice, long now, Map<String, Object> overrides) {
    if (op == OP_ACTION) {
      ActionResult res = performAction(dao, matchId, characterId, authoritativeDice, now);
      overrides.put("TotalTurnCount", (long) res.turnNumber());
      overrides.put("DiceNumber", (long) res.diceRoll());
      overrides.put("NewPosition", (long) res.newPos());
      overrides.put("TimeOverCount", (long) res.timeOverCount());
      overrides.put("NextActorSerial", resolvePlayerSerial(matchId, res.nextActorId()));
      if (!res.syncedSlots().isEmpty()) {
        overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, res.syncedSlots());
      }
      if (res.tileReward() != null) {
        notifyTileReward(matchId, characterId, serial, res.tileReward());
      }
      return new DispatchOutcome(
          matchId, PartyMiniGameBroadcaster.S2C_ACTION, res, null, res.deltaScore() > 0);
    }
    if (op == OP_GOAL_EVENT_STAGE) {
      long lapMs = goalEventStage(dao, matchId, characterId, now);
      overrides.put("PlayerSerial", resolvePlayerSerial(matchId, characterId));
      overrides.put("LapTime", lapMs / 1000.0f);
      return new DispatchOutcome(matchId, PartyMiniGameBroadcaster.S2C_GOAL_EVENT_STAGE, null, null, true);
    }
    EndStageResult endResult = endEventStageForPacket(dao, matchId, characterId, now);
    overrides.put("Rank", encodeRankPayload(endResult.matchId(), endResult.rankings()));
    overrides.put("IsFinalSector", true);
    if (endResult.newlySettled() && hasPositiveRewardForActor(endResult, characterId)) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    List<P12StockSaveBridge.InventorySlotSync> actorSlots = endResult.syncedSlotsFor(characterId);
    if (endResult.newlySettled() && !actorSlots.isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, actorSlots);
    }
    return new DispatchOutcome(
        endResult.matchId(), PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, null, endResult, false);
  }

  private static DispatchOutcome dispatchLobbyPacket(
      P12WaveStateDao dao, int characterId, Session session, int op,
      byte[] body, long now, Map<String, Object> overrides) {
    if (op == OP_START) {
      validateStartBody(body);
      long matchId = requireActiveMatchReadOnly(dao, characterId, session);
      StartMatchResult started = startMatchDetailed(dao, matchId, characterId, now);
      if (!started.started()) {
        throw new BusinessRejectionException("Start minigame rejected: " + matchId);
      }
      overrides.put("FirstPlayerIndex", (long) started.firstPlayerIndex());
      overrides.put("MarbleBoardIndex", (long) started.boardIndex());
      overrides.put("ActorSerial", resolvePlayerSerial(matchId, started.firstActorId()));
      return new DispatchOutcome(matchId, PartyMiniGameBroadcaster.S2C_START, null, null, false);
    }
    if (op == OP_READY) {
      boolean isReady = decodeReadyFlag(body);
      long matchId = requireActiveMatchReadOnly(dao, characterId, session);
      if (!setReady(dao, matchId, characterId, isReady)) {
        throw new BusinessRejectionException("Ready rejected: " + matchId);
      }
      overrides.put("IsReady", isReady);
      return new DispatchOutcome(matchId, PartyMiniGameBroadcaster.S2C_READY, null, null, false);
    }
    if (op == OP_SELECT_MODE) {
      int modeType = decodeModeType(body, "SelectMode");
      long matchId = requireActiveMatchReadOnly(dao, characterId, session);
      if (!selectMode(dao, matchId, characterId, modeType)) {
        throw new BusinessRejectionException("Select mode rejected: " + matchId);
      }
      List<Integer> memberIds = loadOrderedMatchPlayers(dao, matchId);
      overrides.put("Type", modeType);
      overrides.put("PlayerSerialList", encodePlayerSerialList(matchId, memberIds));
      return new DispatchOutcome(
          matchId, PartyMiniGameBroadcaster.S2C_SELECT_MODE, null, null, false);
    }
    long matchId = requireActiveMatchReadOnly(dao, characterId, session);
    return new DispatchOutcome(matchId, 0, null, null, false);
  }

  private static long requireActiveMatchReadOnly(
      P12WaveStateDao dao, int characterId, Session session) {
    long matchId = findActiveMatchId(dao, characterId);
    if (matchId <= 0L) {
      throw new BusinessRejectionException("No active minigame match: " + characterId);
    }
    registerPlayerSerial(matchId, characterId, session);
    return matchId;
  }

  private static void enqueueActorPush(Map<String, Object> overrides, Packet packet) {
    if (overrides == null || packet == null) {
      return;
    }
    Object existing = overrides.get(WorldBossQueries.PUSH_PACKETS_KEY);
    List<Packet> queue;
    if (existing instanceof ArrayList<?> list) {
      @SuppressWarnings("unchecked")
      List<Packet> mutable = (List<Packet>) list;
      queue = mutable;
    } else if (existing instanceof List<?> list) {
      queue = new ArrayList<>(list.size() + 1);
      for (Object item : list) {
        if (item instanceof Packet existingPacket) {
          queue.add(existingPacket);
        }
      }
      overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, queue);
    } else {
      queue = new ArrayList<>(2);
      overrides.put(WorldBossQueries.PUSH_PACKETS_KEY, queue);
    }
    queue.add(packet);
  }

  private static void publishAfterDispatch(
      P12WaveStateDao dao, DispatchOutcome outcome, int characterId, int serial, Session session,
      Map<String, Object> overrides) {
    if (outcome == null || outcome.matchId() <= 0L) {
      return;
    }
    if (outcome.endResult() != null) {
      publishEndStage(outcome.matchId(), characterId, session, outcome.endResult(), overrides);
      return;
    }
    PartyMiniGameBroadcaster.register(outcome.matchId(), characterId, session);
    if (outcome.s2cOpcode() > 0) {
      PartyMiniGameBroadcaster.broadcastReplyToOthers(
          outcome.matchId(), characterId, outcome.s2cOpcode(), overrides);
    }
    if (outcome.actionResult() != null) {
      publishTileRewardIfEarned(
          outcome.matchId(), characterId, serial, outcome.actionResult(), overrides);
    }
    if (outcome.pointsChanged()) {
      publishChangedEventPoints(dao, outcome.matchId(), characterId, overrides);
    }
  }

  private static void publishEndStage(
      long matchId, int actorId, Session session, EndStageResult endResult,
      Map<String, Object> overrides) {
    if (!endResult.newlySettled()) {
      L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
      PartyMiniGameBroadcaster.broadcastReplyToOthers(
          matchId, actorId, PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, overrides);
      return;
    }
    PartyMiniGameBroadcaster.register(matchId, actorId, session);
    Map<Integer, Session> members = PartyMiniGameBroadcaster.clearRoom(matchId);
    unregisterPlayerSerial(matchId, actorId, true);
    L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
    Packet endPush = PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_NORMAL);
    enqueueActorPush(overrides, endPush);
    if (members.isEmpty()) {
      return;
    }
    Packet stageReply =
        P12BinaryWireCodec.encodeS2c(PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, overrides);
    PartyMiniGameBroadcaster.deliverToMap(members, actorId, stageReply);
    PartyMiniGameBroadcaster.deliverToMap(members, actorId, endPush);
  }

  private static void publishTileRewardIfEarned(
      long matchId, int actorId, int serial, ActionResult action, Map<String, Object> overrides) {
    if (action.deltaScore() <= 0 || action.newPos() % 3 != 0) {
      return;
    }
    long count = action.newPos() % 6 == 0 ? 45L : 20L;
    Packet rewardPush =
        PartyMiniGameBroadcaster.encodeTileReward(serial, "Gold", count, action.newPos());
    PartyMiniGameBroadcaster.broadcastToOthers(matchId, actorId, rewardPush);
    enqueueActorPush(overrides, rewardPush);
  }

  private static void publishChangedEventPoints(
      P12WaveStateDao dao, long matchId, int actorId, Map<String, Object> overrides) {
    if (!PartyMiniGameBroadcaster.hasRoom(matchId)) {
      return;
    }
    Map<Integer, Integer> scores = loadMatchScores(dao, matchId);
    if (scores.isEmpty()) {
      return;
    }
    Packet pointPush = PartyMiniGameBroadcaster.encodeChangedEventPoint(matchId, scores);
    PartyMiniGameBroadcaster.broadcastToOthers(matchId, actorId, pointPush);
    enqueueActorPush(overrides, pointPush);
  }

  private static Map<Integer, Integer> loadMatchScores(P12WaveStateDao dao, long matchId) {
    return dao.runRead(conn -> {
      if (!PvpMatchService.hasTable(conn, "minigame_player")) {
        return Map.of();
      }
      Map<Integer, Integer> scores = new LinkedHashMap<>();
      String sql = "SELECT character_id, score FROM minigame_player WHERE match_id=? ORDER BY character_id ASC";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, matchId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            scores.put(rs.getInt(1), rs.getInt(2));
          }
        }
      }
      return scores;
    });
  }

  public static boolean kickPlayer(P12WaveStateDao dao, long matchId, int targetCharacterId) {
    if (dao == null || targetCharacterId <= 0) {
      return false;
    }
    DisconnectOutcome outcome =
        dao.runAtomic(true, conn -> removePlayerAtomic(conn, matchId, targetCharacterId));
    if (outcome == null) {
      return false;
    }
    syncShieldOnPlayerRemoved(outcome, targetCharacterId);
    publishPlayerRemoved(outcome, targetCharacterId, true);
    return true;
  }

  private static int decodeModeType(byte[] body, String opName) {
    if (body == null || body.length == 0) {
      return MIN_MODE_TYPE;
    }
    if (body.length != 4) {
      throw new BusinessRejectionException(opName + " invalid payload length: " + body.length);
    }
    int modeType = (int) new PacketReader(body).u32();
    if (modeType < MIN_MODE_TYPE || modeType > MAX_MODE_TYPE) {
      throw new BusinessRejectionException(opName + " modeType out of range: " + modeType);
    }
    return modeType;
  }

  private static boolean decodeReadyFlag(byte[] body) {
    if (body == null || body.length == 0) {
      return true;
    }
    if (body.length != 1) {
      throw new BusinessRejectionException("Ready invalid payload length: " + body.length);
    }
    int raw = new PacketReader(body).u8();
    if (raw > 1) {
      throw new BusinessRejectionException("Ready invalid bool byte: " + raw);
    }
    return raw == 1;
  }

  private static void validateStartBody(byte[] body) {
    if (body == null || body.length == 0) {
      return;
    }
    if (body.length != 4) {
      throw new BusinessRejectionException("Start invalid payload length: " + body.length);
    }
    int startParam = (int) new PacketReader(body).u32();
    if (startParam < 0) {
      throw new BusinessRejectionException("Start invalid parameter: " + startParam);
    }
  }

  private static List<Integer> loadOrderedMatchPlayers(P12WaveStateDao dao, long matchId) {
    return dao.runRead(conn -> {
      if (!PvpMatchService.hasTable(conn, "minigame_player")) {
        return List.of();
      }
      return loadRemainingPlayerIds(conn, matchId);
    });
  }

  private static ContainerPayload encodePlayerSerialList(long matchId, List<Integer> characterIds) {
    if (characterIds == null || characterIds.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(characterIds.size());
    for (int charId : characterIds) {
      items.add(new PacketWriter().u32(resolvePlayerSerial(matchId, charId)).toByteArray());
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  private static ContainerPayload encodeRankPayload(long matchId, List<PlayerFinalRow> rankings) {
    if (rankings == null || rankings.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(rankings.size());
    for (PlayerFinalRow row : rankings) {
      String playerName = row.playerName() == null ? "" : row.playerName();
      byte[] encoded = new PacketWriter()
          .u32(row.rank())
          .u32(resolvePlayerSerial(matchId, row.characterId()))
          .bytes(RoleListBuilder.wstr(playerName))
          .u32(row.score())
          .u64(row.lapTimeMs())
          .u64(row.rewardGold())
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, RANK_ENTRY_TYPE16);
  }

  public static void onDisconnect(P12WaveStateDao dao, int characterId) {
    if (dao == null || characterId <= 0) {
      return;
    }
    DisconnectOutcome outcome =
        dao.runAtomic(true, conn -> removePlayerAtomic(conn, 0L, characterId));
    if (outcome != null) {
      syncShieldOnPlayerRemoved(outcome, characterId);
    }
    publishPlayerRemoved(outcome, characterId, false);
  }

  private static void syncShieldOnPlayerRemoved(DisconnectOutcome outcome, int characterId) {
    if (outcome.closedEarly()) {
      L007ActionAntiCheatShield.shared().clearMatchIndex(outcome.matchId());
    } else {
      L007ActionAntiCheatShield.shared().unregisterActiveMatch(characterId);
    }
  }

  private static DisconnectOutcome removePlayerAtomic(
      Connection conn, long requiredMatchId, int characterId) throws SQLException {
    if (!PvpMatchService.hasTable(conn, "minigame_match")
        || !PvpMatchService.hasTable(conn, "minigame_player")) {
      return null;
    }
    long matchId = 0L;
    String state = "";
    int activeActorId = 0;
    int hostId = 0;
    String playerName = "";
    String sql = requiredMatchId > 0L
        ? "SELECT m.match_id, m.state, m.active_actor_id, m.host_id, p.player_name "
            + "FROM minigame_match m JOIN minigame_player p ON p.match_id=m.match_id "
            + "WHERE p.character_id=? AND m.match_id=? AND m.state<>'ENDED' LIMIT 1"
        : "SELECT m.match_id, m.state, m.active_actor_id, m.host_id, p.player_name "
            + "FROM minigame_match m JOIN minigame_player p ON p.match_id=m.match_id "
            + "WHERE p.character_id=? AND m.state<>'ENDED' ORDER BY m.match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      if (requiredMatchId > 0L) {
        ps.setLong(2, requiredMatchId);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        matchId = rs.getLong(1);
        state = rs.getString(2);
        activeActorId = rs.getInt(3);
        hostId = rs.getInt(4);
        playerName = rs.getString(5);
      }
    }
    try (PreparedStatement del = conn.prepareStatement(
        "DELETE FROM minigame_player WHERE match_id=? AND character_id=?")) {
      del.setLong(1, matchId);
      del.setInt(2, characterId);
      del.executeUpdate();
    }
    return finalizePlayerRemovalAtomic(
        conn, matchId, state, activeActorId, hostId, characterId, playerName);
  }

  private static DisconnectOutcome finalizePlayerRemovalAtomic(
      Connection conn, long matchId, String state, int activeActorId, int hostId,
      int characterId, String playerName) throws SQLException {
    List<Integer> remaining = loadRemainingPlayerIds(conn, matchId);
    long now = nowMillis();
    if ("LOBBY".equals(state)) {
      if (remaining.isEmpty()) {
        closeMatchWithoutReward(conn, matchId, now);
        unregisterPlayerSerial(matchId, characterId, true);
        return new DisconnectOutcome(matchId, state, playerName, 0, true);
      }
      unregisterPlayerSerial(matchId, characterId, false);
      if (hostId == characterId) {
        transferMatchHost(conn, matchId, remaining.getFirst());
      }
      return new DisconnectOutcome(matchId, state, playerName, 0, false);
    }
    if ("PLAYING".equals(state)) {
      if (remaining.size() < 2) {
        closeMatchWithoutReward(conn, matchId, now);
        unregisterPlayerSerial(matchId, characterId, true);
        return new DisconnectOutcome(matchId, state, playerName, 0, true);
      }
      unregisterPlayerSerial(matchId, characterId, false);
      if (hostId == characterId) {
        transferMatchHost(conn, matchId, remaining.getFirst());
      }
      int nextActor = activeActorId;
      if (activeActorId == characterId) {
        nextActor = selectNextActor(remaining, characterId);
        try (PreparedStatement up = conn.prepareStatement(
            "UPDATE minigame_match SET active_actor_id=?, turn_started_at=? WHERE match_id=?")) {
          up.setInt(1, nextActor);
          up.setLong(2, now);
          up.setLong(3, matchId);
          up.executeUpdate();
        }
      }
      return new DisconnectOutcome(matchId, state, playerName, nextActor, false);
    }
    return new DisconnectOutcome(matchId, state, playerName, 0, false);
  }

  private static void notifyTileReward(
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
    if (dao == null) {
      return 0;
    }
    List<Long> staleMatchIds = new ArrayList<>();
    int updated = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      try (PreparedStatement clear = conn.prepareStatement(
          "UPDATE minigame_player SET pending_tile_stones=0, updated_at=? "
              + "WHERE match_id IN (SELECT match_id FROM minigame_match WHERE state IN ('LOBBY','PLAYING'))")) {
        clear.setLong(1, nowMillis);
        clear.executeUpdate();
      }
      try (PreparedStatement sel = conn.prepareStatement(
          "SELECT match_id FROM minigame_match WHERE state IN ('LOBBY','PLAYING')");
          ResultSet rs = sel.executeQuery()) {
        while (rs.next()) {
          staleMatchIds.add(rs.getLong(1));
        }
      }
      try (PreparedStatement ps = conn.prepareStatement(
          "UPDATE minigame_match SET state='ENDED', reward_granted=1, ended_at=? "
              + "WHERE state IN ('LOBBY','PLAYING')")) {
        ps.setLong(1, nowMillis);
        return ps.executeUpdate();
      }
    });
    MATCH_PLAYER_SERIALS.clear();
    for (long staleId : staleMatchIds) {
      PartyMiniGameBroadcaster.clearRoom(staleId);
      L007ActionAntiCheatShield.shared().clearMatchIndex(staleId);
    }
    return updated;
  }

  private record RemovedMember(int characterId, String playerName) {}

  private record LobbyKickEvent(
      long matchId, List<RemovedMember> removedMembers, boolean lobbyClosed) {}

  private record TurnAdvanceEvent(
      long matchId, int actorId, int turnNumber, int diceRoll, int newPos,
      int timeOverCount, int nextActorId) {}

  private record TimeoutSweepBatch(
      TimeoutSweepResult result, List<LobbyKickEvent> lobbyEvents,
      List<TurnAdvanceEvent> turnEvents, List<EndStageResult> settledMatches) {}

  private record DepartedMember(String playerName, int actorSerial) {}

  public static TimeoutSweepResult processTimeouts(P12WaveStateDao dao) {
    return processTimeouts(dao, nowMillis());
  }

  public static TimeoutSweepResult processTimeouts(P12WaveStateDao dao, long nowMillis) {
    if (dao == null) {
      return new TimeoutSweepResult(0, 0, 0);
    }
    List<Long> closedLobbyIds = new ArrayList<>();
    TimeoutSweepBatch batch = dao.runAtomic(true, conn -> {
      ensureSchema(conn);
      List<LobbyKickEvent> lobbyEvents = new ArrayList<>();
      List<TurnAdvanceEvent> turnEvents = new ArrayList<>();
      List<EndStageResult> settledMatches = new ArrayList<>();
      int lobbiesCleaned = sweepExpiredLobbies(conn, nowMillis, lobbyEvents, closedLobbyIds);
      int[] playingCounts = sweepPlayingTimeouts(conn, nowMillis, turnEvents, settledMatches);
      return new TimeoutSweepBatch(
          new TimeoutSweepResult(lobbiesCleaned, playingCounts[0], playingCounts[1]),
          lobbyEvents,
          turnEvents,
          settledMatches);
    });
    for (long closedLobbyId : closedLobbyIds) {
      unregisterPlayerSerial(closedLobbyId, 0, true);
      PartyMiniGameBroadcaster.clearRoom(closedLobbyId);
      L007ActionAntiCheatShield.shared().clearMatchIndex(closedLobbyId);
    }
    for (LobbyKickEvent event : batch.lobbyEvents()) {
      for (RemovedMember member : event.removedMembers()) {
        L007ActionAntiCheatShield.shared().unregisterActiveMatch(member.characterId());
      }
      if (event.lobbyClosed()) {
        L007ActionAntiCheatShield.shared().clearMatchIndex(event.matchId());
      }
      publishLobbyKickEvent(event);
    }
    for (TurnAdvanceEvent event : batch.turnEvents()) {
      publishTurnAdvanceEvent(event);
    }
    for (EndStageResult settled : batch.settledMatches()) {
      unregisterPlayerSerial(settled.matchId(), 0, true);
      PartyMiniGameBroadcaster.clearRoom(settled.matchId());
      L007ActionAntiCheatShield.shared().clearMatchIndex(settled.matchId());
      publishTimeoutSettledMatch(dao, settled);
    }
    return batch.result();
  }

  private static int sweepExpiredLobbies(
      Connection conn, long nowMillis, List<LobbyKickEvent> lobbyEvents, List<Long> closedLobbyIds) throws SQLException {
    long cutoff = nowMillis - DEFAULT_LOBBY_READY_TIMEOUT_SEC * 1000L;
    List<long[]> expiredLobbies = loadExpiredLobbies(conn, cutoff);
    int cleaned = 0;
    for (long[] lobby : expiredLobbies) {
      long matchId = lobby[0];
      int hostId = (int) lobby[1];
      List<RemovedMember> removedMembers = loadUnreadyMembers(conn, matchId);
      try (PreparedStatement del = conn.prepareStatement(
          "DELETE FROM minigame_player WHERE match_id=? AND is_ready=0")) {
        del.setLong(1, matchId);
        del.executeUpdate();
      }
      List<Integer> remaining = loadRemainingPlayerIds(conn, matchId);
      boolean lobbyClosed = remaining.isEmpty();
      if (lobbyClosed) {
        closeMatchWithoutReward(conn, matchId, nowMillis);
        closedLobbyIds.add(matchId);
      } else {
        updateRemainingLobbyHostAndTimestamp(conn, matchId, hostId, remaining, nowMillis);
      }
      lobbyEvents.add(new LobbyKickEvent(matchId, List.copyOf(removedMembers), lobbyClosed));
      cleaned++;
    }
    return cleaned;
  }

  private static List<long[]> loadExpiredLobbies(Connection conn, long cutoff) throws SQLException {
    List<long[]> expiredLobbies = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT match_id, host_id FROM minigame_match "
            + "WHERE state='LOBBY' AND created_at > 0 AND created_at <= ?")) {
      ps.setLong(1, cutoff);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          expiredLobbies.add(new long[] {rs.getLong(1), rs.getInt(2)});
        }
      }
    }
    return expiredLobbies;
  }

  private static List<RemovedMember> loadUnreadyMembers(Connection conn, long matchId)
      throws SQLException {
    List<RemovedMember> removed = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id, player_name FROM minigame_player "
            + "WHERE match_id=? AND is_ready=0 ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          removed.add(new RemovedMember(rs.getInt(1), rs.getString(2)));
        }
      }
    }
    return removed;
  }

  private static void updateRemainingLobbyHostAndTimestamp(
      Connection conn, long matchId, int hostId, List<Integer> remaining, long nowMillis)
      throws SQLException {
    if (!remaining.contains(hostId)) {
      transferMatchHost(conn, matchId, remaining.getFirst());
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET created_at=? WHERE match_id=? AND state='LOBBY'")) {
      up.setLong(1, nowMillis);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
  }

  private record PlayingMatchRow(
      long matchId, int currentTurn, int maxRounds, int activeActorId,
      long startedAt, long turnStartedAt, int limitSec) {}

  private static int[] sweepPlayingTimeouts(
      Connection conn, long nowMillis, List<TurnAdvanceEvent> turnEvents,
      List<EndStageResult> newlySettledMatches) throws SQLException {
    List<PlayingMatchRow> rows = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT match_id, current_turn, max_rounds, active_actor_id, started_at, "
            + "turn_started_at, time_limit_sec FROM minigame_match WHERE state='PLAYING'")) {
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new PlayingMatchRow(
              rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
              rs.getLong(5), rs.getLong(6), rs.getInt(7)));
        }
      }
    }
    int turnsAdvanced = 0;
    int matchesSettled = 0;
    long turnTimeoutMs = DEFAULT_TURN_TIMEOUT_SEC * 1000L;
    for (PlayingMatchRow row : rows) {
      boolean matchTimedOut = row.startedAt() > 0L
          && (nowMillis - row.startedAt()) >= row.limitSec() * 1000L;
      if (row.currentTurn() >= row.maxRounds() || matchTimedOut) {
        EndStageResult settled = endStageAtomic(conn, row.matchId(), 0, nowMillis);
        if (settled.newlySettled()) {
          newlySettledMatches.add(settled);
          matchesSettled++;
        }
        continue;
      }
      long turnAnchor = row.turnStartedAt() > 0L ? row.turnStartedAt() : row.startedAt();
      if (turnAnchor > 0L && (nowMillis - turnAnchor) >= turnTimeoutMs && row.activeActorId() > 0) {
        TurnAdvanceEvent advanced = advanceTimedOutTurn(conn, row, nowMillis);
        if (advanced != null) {
          turnEvents.add(advanced);
          turnsAdvanced++;
        }
      }
    }
    return new int[] {turnsAdvanced, matchesSettled};
  }

  private static TurnAdvanceEvent advanceTimedOutTurn(
      Connection conn, PlayingMatchRow row, long nowMillis) throws SQLException {
    int actorId = row.activeActorId();
    int nextActorId = findNextActorId(conn, row.matchId(), actorId);
    int nextTurn = row.currentTurn() + 1;
    try (PreparedStatement guard = conn.prepareStatement(
        "UPDATE minigame_match SET current_turn=?, active_actor_id=?, turn_started_at=? "
            + "WHERE match_id=? AND state='PLAYING' AND active_actor_id=? AND current_turn=?")) {
      guard.setInt(1, nextTurn);
      guard.setInt(2, nextActorId);
      guard.setLong(3, nowMillis);
      guard.setLong(4, row.matchId());
      guard.setInt(5, actorId);
      guard.setInt(6, row.currentTurn());
      if (guard.executeUpdate() != 1) {
        return null;
      }
    }
    PlayerActionState player = loadPlayerActionState(conn, row.matchId(), actorId, true);
    int dice = 1 + (int) (Math.abs((nowMillis ^ (actorId * 31L)) % 6L));
    int newPos = (player.prevPos() + dice) % BOARD_TILES;
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_player SET board_position=?, time_over_count=?, updated_at=? "
            + "WHERE match_id=? AND character_id=?")) {
      ps.setInt(1, newPos);
      ps.setInt(2, player.timeOvers());
      ps.setLong(3, nowMillis);
      ps.setLong(4, row.matchId());
      ps.setInt(5, actorId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO minigame_round_log(match_id,round_number,character_id,dice_roll,"
            + "prev_position,new_position,delta_score,is_auto_timeout,created_at) "
            + "VALUES(?,?,?,?,?,?,0,1,?)")) {
      ps.setLong(1, row.matchId());
      ps.setInt(2, nextTurn);
      ps.setInt(3, actorId);
      ps.setInt(4, dice);
      ps.setInt(5, player.prevPos());
      ps.setInt(6, newPos);
      ps.setLong(7, nowMillis);
      ps.executeUpdate();
    }
    return new TurnAdvanceEvent(
        row.matchId(), actorId, nextTurn, dice, newPos, player.timeOvers(), nextActorId);
  }

  private static void publishLobbyKickEvent(LobbyKickEvent event) {
    if (event == null || event.matchId() <= 0L) {
      return;
    }
    long matchId = event.matchId();
    List<DepartedMember> departed = new ArrayList<>(event.removedMembers().size());
    for (RemovedMember member : event.removedMembers()) {
      int cachedSerial = resolvePlayerSerial(matchId, member.characterId());
      Session removedSession = PartyMiniGameBroadcaster.unregister(matchId, member.characterId());
      int departedSerial = removedSession != null && removedSession.playerSerial() > 0
          ? removedSession.playerSerial()
          : cachedSerial;
      if (removedSession != null) {
        PartyMiniGameBroadcaster.sendSafe(removedSession, PartyMiniGameBroadcaster.encodeKick());
      }
      unregisterPlayerSerial(matchId, member.characterId(), false);
      departed.add(new DepartedMember(member.playerName(), departedSerial));
    }
    if (event.lobbyClosed()) {
      Map<Integer, Session> residual = PartyMiniGameBroadcaster.clearRoom(matchId);
      unregisterPlayerSerial(matchId, 0, true);
      for (DepartedMember item : departed) {
        Packet leavePush = PartyMiniGameBroadcaster.encodeLeave(
            item.playerName(), item.actorSerial(), 0);
        PartyMiniGameBroadcaster.deliverToMap(residual, 0, leavePush);
      }
      return;
    }
    for (DepartedMember item : departed) {
      Packet leavePush = PartyMiniGameBroadcaster.encodeLeave(
          item.playerName(), item.actorSerial(), 0);
      PartyMiniGameBroadcaster.broadcastToAll(matchId, leavePush);
    }
  }

  private static void publishTurnAdvanceEvent(TurnAdvanceEvent event) {
    if (event == null || event.matchId() <= 0L) {
      return;
    }
    long matchId = event.matchId();
    Packet actionPush = PartyMiniGameBroadcaster.encodeAction(
        resolvePlayerSerial(matchId, event.actorId()),
        event.turnNumber(),
        event.diceRoll(),
        event.newPos(),
        event.timeOverCount(),
        resolvePlayerSerial(matchId, event.nextActorId()));
    PartyMiniGameBroadcaster.broadcastToAll(matchId, actionPush);
  }

  private static void publishTimeoutSettledMatch(P12WaveStateDao dao, EndStageResult settled) {
    if (settled == null || !settled.newlySettled()) {
      return;
    }
    afterMatchSettled(dao, settled, 0);
    long matchId = settled.matchId();
    Map<String, Object> stageFields = new LinkedHashMap<>();
    stageFields.put("Rank", encodeRankPayload(matchId, settled.rankings()));
    stageFields.put("IsFinalSector", true);
    Packet stageReply = P12BinaryWireCodec.encodeS2c(
        PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, stageFields);
    Packet endPush = PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_NORMAL);
    Map<Integer, Session> members = PartyMiniGameBroadcaster.clearRoom(matchId);
    unregisterPlayerSerial(matchId, 0, true);
    PartyMiniGameBroadcaster.deliverToMap(members, 0, stageReply);
    PartyMiniGameBroadcaster.deliverToMap(members, 0, endPush);
  }

  public static void startTimeoutScheduler(P12WaveStateDao dao, long intervalMillis) {
    if (dao == null || !Boolean.parseBoolean(System.getProperty(TIMEOUT_SCHEDULER_FLAG, "true"))) {
      return;
    }
    long safeInterval = Math.max(250L, intervalMillis);
    synchronized (SCHEDULER_LOCK) {
      stopTimeoutSchedulerLocked();
      ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "minigame-timeout-scheduler");
        thread.setDaemon(true);
        return thread;
      });
      exec.scheduleWithFixedDelay(() -> {
        try {
          processTimeouts(dao);
        } catch (RuntimeException ex) {
          log.warn("[minigame] timeout sweep failed: {}", ex.getMessage(), ex);
        }
      }, safeInterval, safeInterval, TimeUnit.MILLISECONDS);
      timeoutScheduler = exec;
    }
  }

  public static void stopTimeoutScheduler() {
    synchronized (SCHEDULER_LOCK) {
      stopTimeoutSchedulerLocked();
    }
  }

  private static void stopTimeoutSchedulerLocked() {
    if (timeoutScheduler != null) {
      timeoutScheduler.shutdownNow();
      timeoutScheduler = null;
    }
  }

  private static void publishPlayerRemoved(
      DisconnectOutcome outcome, int characterId, boolean sendKick) {
    if (outcome == null) {
      return;
    }
    Session removedSession = PartyMiniGameBroadcaster.unregister(outcome.matchId(), characterId);
    if (sendKick && removedSession != null) {
      PartyMiniGameBroadcaster.sendSafe(removedSession, PartyMiniGameBroadcaster.encodeKick());
    }
    int departedSerial = PartyMiniGameBroadcaster.resolveSerialFromSession(removedSession, characterId);
    int nextActorSerial = outcome.nextActorId() > 0
        ? PartyMiniGameBroadcaster.resolveSerial(outcome.matchId(), outcome.nextActorId())
        : 0;
    Packet leavePush =
        PartyMiniGameBroadcaster.encodeLeave(outcome.playerName(), departedSerial, nextActorSerial);
    if (outcome.closedEarly()) {
      Map<Integer, Session> remaining = PartyMiniGameBroadcaster.clearRoom(outcome.matchId());
      PartyMiniGameBroadcaster.deliverToMap(remaining, 0, leavePush);
      if ("PLAYING".equals(outcome.state()) && !remaining.isEmpty()) {
        Packet endPush =
            PartyMiniGameBroadcaster.encodeEnd(PartyMiniGameBroadcaster.END_TYPE_EARLY_CLOSE);
        PartyMiniGameBroadcaster.deliverToMap(remaining, 0, endPush);
      }
      return;
    }
    PartyMiniGameBroadcaster.broadcastToAll(outcome.matchId(), leavePush);
  }

  private static List<Integer> loadRemainingPlayerIds(Connection conn, long matchId) throws SQLException {
    List<Integer> ids = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT character_id FROM minigame_player WHERE match_id=? ORDER BY character_id ASC")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getInt(1));
        }
      }
    }
    return ids;
  }

  private static void transferMatchHost(Connection conn, long matchId, int newHostId)
      throws SQLException {
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET host_id=? WHERE match_id=? AND state IN ('LOBBY','PLAYING')")) {
      up.setInt(1, newHostId);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
  }

  private static void closeMatchWithoutReward(Connection conn, long matchId, long now) throws SQLException {
    try (PreparedStatement clear = conn.prepareStatement(
        "UPDATE minigame_player SET pending_tile_stones=0, updated_at=? WHERE match_id=?")) {
      clear.setLong(1, now);
      clear.setLong(2, matchId);
      clear.executeUpdate();
    }
    try (PreparedStatement up = conn.prepareStatement(
        "UPDATE minigame_match SET state='ENDED', reward_granted=1, ended_at=? WHERE match_id=?")) {
      up.setLong(1, now);
      up.setLong(2, matchId);
      up.executeUpdate();
    }
  }

  private static int selectNextActor(List<Integer> remaining, int departedId) {
    for (int id : remaining) {
      if (id > departedId) {
        return id;
      }
    }
    return remaining.getFirst();
  }


  private static long findActiveMatchId(P12WaveStateDao dao, int characterId) {
    return L007ActionAntiCheatShield.shared().resolveActiveMatchReadOnly(dao, characterId);
  }

  private static void healStaleMatchIndexInConn(Connection conn, long matchId, int characterId)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT state FROM minigame_match WHERE match_id=?")) {
      ps.setLong(1, matchId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next() || "ENDED".equals(rs.getString(1))) {
          L007ActionAntiCheatShield.shared().clearMatchIndex(matchId);
          return;
        }
      }
    }
    if (!isPlayerInMatch(conn, matchId, characterId)) {
      L007ActionAntiCheatShield.shared().unregisterActiveMatch(characterId);
    }
  }

  private static long findActiveMatchIdInConn(Connection conn, int characterId)
      throws SQLException {
    String sql = "SELECT m.match_id FROM minigame_match m JOIN minigame_player p "
        + "ON p.match_id=m.match_id WHERE p.character_id=? AND m.state<>'ENDED' "
        + "ORDER BY m.match_id DESC LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void upsertPlayer(
      Connection conn, long matchId, int characterId, String name, long now) throws SQLException {
    String sql = "INSERT OR IGNORE INTO minigame_player(match_id,character_id,player_name,updated_at) "
        + "VALUES(?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, matchId);
      ps.setInt(2, characterId);
      ps.setString(3, name == null ? "" : name);
      ps.setLong(4, now);
      ps.executeUpdate();
    }
  }

  private static void recordActionRows(
      Connection conn, long matchId, int turn, int characterId, int nextActorId, int dice,
      int prevPos, int newPos, boolean passedLap, int deltaScore, int totalScore, int timeOvers,
      long now) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_player SET board_position=?, score=?, time_over_count=?, "
            + "laps_completed=laps_completed+?, updated_at=? WHERE match_id=? AND character_id=?")) {
      ps.setInt(1, newPos);
      ps.setInt(2, totalScore);
      ps.setInt(3, timeOvers);
      ps.setInt(4, passedLap ? 1 : 0);
      ps.setLong(5, now);
      ps.setLong(6, matchId);
      ps.setInt(7, characterId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "UPDATE minigame_match SET current_turn=?, active_actor_id=?, turn_started_at=? WHERE match_id=?")) {
      ps.setInt(1, turn);
      ps.setInt(2, nextActorId);
      ps.setLong(3, now);
      ps.setLong(4, matchId);
      ps.executeUpdate();
    }
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO minigame_round_log(match_id,round_number,character_id,dice_roll,"
            + "prev_position,new_position,delta_score,is_auto_timeout,created_at) "
            + "VALUES(?,?,?,?,?,?,?,0,?)")) {
      ps.setLong(1, matchId);
      ps.setInt(2, turn);
      ps.setInt(3, characterId);
      ps.setInt(4, dice);
      ps.setInt(5, prevPos);
      ps.setInt(6, newPos);
      ps.setInt(7, deltaScore);
      ps.setLong(8, now);
      ps.executeUpdate();
    }
  }
}