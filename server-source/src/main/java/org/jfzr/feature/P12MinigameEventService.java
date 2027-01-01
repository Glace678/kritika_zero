/* 【模块职责】独立管理纸飞机(0x12BB)、按键连打(0x4B53/0x9734)与盖楼(0xA3D1)的状态机与发奖。
 * 【上游入口与下游输出】P12EventSessionService 委派四条小游戏路由；写入 p12_minigame_state、每日限次表及钱包。
 * 【线程模型与不变量】建表在独立幂等 ensureSchema 提交；单次请求在原子事务内完成限次占坑、扣费、状态更新与防溢出 CAS 发奖。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更阈值、防作弊上限或事务逻辑后运行 P12MinigameEventRegression 与 Phase19ProgressionProof。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L073_EventRewardLedgerGuard;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

/** Independent SQLite-backed state machines for Wave 5 Paper Airplane, Keypush, and Building. */
public final class P12MinigameEventService {
  public static final String GAME_PAPER_AIRPLANE = "PAPER_AIRPLANE";
  public static final String GAME_KEYPUSH = "KEYPUSH";
  public static final String GAME_BUILDING = "BUILDING";
  public static final String GAME_GENERIC = "GENERIC_MINIGAME";

  public static final String EVENT_KEY_PAPER_AIRPLANE = "minigame:paper_airplane";
  public static final String EVENT_KEY_KEYPUSH = "minigame:keypush";
  public static final String EVENT_KEY_BUILDING = "minigame:building";
  public static final String EVENT_KEY_GENERIC_MINIGAME = "minigame:generic";

  public static final String TICKET_PAPER_AIRPLANE = "minigame_paper_airplane_ticket";
  public static final String TICKET_KEYPUSH = "minigame_keypush_ticket";
  public static final String TICKET_BUILDING = "minigame_building_ticket";
  public static final String TICKET_GENERIC = "minigame_generic_ticket";

  public static final String REWARD_PAPER_AIRPLANE = "minigame_paper_airplane_reward";
  public static final String REWARD_PAPER_AIRPLANE_JACKPOT = "minigame_paper_airplane_jackpot";
  public static final String REWARD_KEYPUSH = "minigame_keypush_reward";
  public static final String REWARD_BUILDING = "minigame_building_reward";
  public static final String REWARD_GENERIC = "minigame_generic_reward";
  public static final String REWARD_ITEM_GENERIC = "Event_Bind_EnhanceStone";
  public static final String REWARD_ITEM_BUILDING = "Event_Bind_EnhanceStone";
  public static final String REWARD_ITEM_ID = "Event_Bind_EnhanceStone";

  public static final int PAPER_AIRPLANE_MIN_DISTANCE = 50;
  public static final int PAPER_AIRPLANE_MAX_DISTANCE = 1000;
  public static final int PAPER_AIRPLANE_JACKPOT_THRESHOLD = 800;
  public static final int KEYPUSH_MAX_SCORE = 100_000;
  public static final long KEYPUSH_MIN_ELAPSED_MS = 1_000L;
  public static final long KEYPUSH_MAX_SESSION_MS = 60_000L;
  public static final long KEYPUSH_MAX_SCORE_PER_SECOND = 250L;
  public static final int BUILDING_MAX_STEP = 5;
  public static final int BUILDING_MAX_FLOOR = 10_000;

  public static final int PAPER_AIRPLANE_DAILY_LIMIT = 5;
  public static final int KEYPUSH_DAILY_LIMIT = 5;
  public static final int BUILDING_DAILY_LIMIT = 5;
  public static final int GENERIC_DAILY_LIMIT = 5;

  public static final long PAPER_AIRPLANE_GOLD_COST = 1_000L;
  public static final long PAPER_AIRPLANE_NORMAL_GOLD_REWARD = 400L;
  public static final long PAPER_AIRPLANE_MAX_GOLD_REWARD = 1_500L;
  public static final long KEYPUSH_GOLD_COST = 500L;
  public static final long KEYPUSH_MAX_GOLD_REWARD = 450L;
  public static final long BUILDING_GOLD_COST = 1_000L;
  public static final long BUILDING_MAX_GOLD_REWARD = 800L;
  public static final long GENERIC_GOLD_COST = 500L;
  public static final long GENERIC_GOLD_REWARD = 600L;
  public static final long BUILDING_EVENT_BONUS_GOLD = 700L;

  private static final String SCHEMA_DDL = """
      CREATE TABLE IF NOT EXISTS p12_minigame_state (
        character_id INTEGER NOT NULL,
        game_type TEXT NOT NULL CHECK(game_type IN ('PAPER_AIRPLANE', 'KEYPUSH', 'BUILDING', 'GENERIC_MINIGAME')),
        play_count INTEGER NOT NULL DEFAULT 0 CHECK(play_count >= 0),
        current_value INTEGER NOT NULL DEFAULT 0 CHECK(current_value >= 0),
        best_score INTEGER NOT NULL DEFAULT 0 CHECK(best_score >= 0),
        active_session INTEGER NOT NULL DEFAULT 0 CHECK(active_session IN (0, 1)),
        jackpot_count INTEGER NOT NULL DEFAULT 0 CHECK(jackpot_count >= 0),
        last_play_date TEXT NOT NULL DEFAULT '',
        updated_at INTEGER NOT NULL,
        challenge_nonce INTEGER NOT NULL DEFAULT 0,
        expires_at INTEGER NOT NULL DEFAULT 0,
        challenge_params TEXT NOT NULL DEFAULT '',
        PRIMARY KEY (character_id, game_type)
      )""";

  private static final String REWARD_CLAIM_DDL = """
      CREATE TABLE IF NOT EXISTS p12_minigame_reward_claim (
        character_id INTEGER NOT NULL,
        game_type TEXT NOT NULL,
        business_day TEXT NOT NULL,
        milestone_value INTEGER NOT NULL DEFAULT 0,
        reward_item_id TEXT NOT NULL,
        reward_count INTEGER NOT NULL CHECK(reward_count > 0),
        gold_granted INTEGER NOT NULL DEFAULT 0 CHECK(gold_granted >= 0),
        claimed_at INTEGER NOT NULL,
        PRIMARY KEY (character_id, game_type, business_day))""";

  private static final String DAILY_PARTICIPATION_DDL = """
      CREATE TABLE IF NOT EXISTS p12_event_daily_participation(
        character_id INTEGER NOT NULL, event_key TEXT NOT NULL, business_day TEXT NOT NULL,
        play_count INTEGER NOT NULL DEFAULT 0 CHECK(play_count >= 0), updated_at INTEGER NOT NULL,
        PRIMARY KEY(character_id,event_key,business_day)
      ) WITHOUT ROWID""";

  private static final String DAILY_PARTICIPATION_UPSERT = """
      INSERT INTO p12_event_daily_participation(character_id,event_key,business_day,play_count,updated_at)
      VALUES(?,?,?,1,?)
      ON CONFLICT(character_id,event_key,business_day) DO UPDATE SET
        play_count=play_count+1, updated_at=excluded.updated_at
      WHERE play_count < ?""";

  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();
  private static final Set<String> GENERIC_CLEAR_TOKENS = ConcurrentHashMap.newKeySet();
  private static volatile LongSupplier genericClockMs = System::currentTimeMillis;

  static void setGenericClockForTest(LongSupplier clock) {
    genericClockMs = clock == null ? System::currentTimeMillis : clock;
  }

  static void clearGenericClearTokensForTest() {
    GENERIC_CLEAR_TOKENS.clear();
  }

  public record MinigameState(
      int playCount, int currentValue, int bestScore, boolean activeSession,
      int jackpotCount, String lastPlayDate, long updatedAt,
      long challengeNonce, long challengeExpiresAt, String challengeParams) {
    public MinigameState(
        int playCount, int currentValue, int bestScore, boolean activeSession,
        int jackpotCount, String lastPlayDate, long updatedAt) {
      this(playCount, currentValue, bestScore, activeSession, jackpotCount, lastPlayDate, updatedAt,
          0L, 0L, "");
    }
  }

  private record PaperAirplaneOutcome(
      int distance, int maxDistance, boolean jackpot, List<InventorySlotSync> syncedSlots) {}

  private record KeypushStartOutcome(
      int playCount, boolean goldChanged, P12KeypushChallenge.ChallengeSpec challenge) {}

  private record GenericPlayOutcome(int playCount, boolean goldChanged) {}

  private record ValueSyncOutcome(int value, List<InventorySlotSync> syncedSlots) {}

  private record ClaimSync(boolean goldUpdated, List<FeatureDb.InventoryChange> items) {}

  private static final class SchemaGate {
    private volatile boolean committed;

    void ensure(P12WaveStateDao stateDao) {
      if (committed) {
        return;
      }
      synchronized (this) {
        if (committed) {
          return;
        }
        stateDao.runAtomic(true, connection -> {
          ensureSchema(connection);
          return null;
        });
        committed = true;
      }
    }
  }

  private P12MinigameEventService() {}

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(SCHEMA_DDL);
      statement.execute(DAILY_PARTICIPATION_DDL);
      statement.execute(REWARD_CLAIM_DDL);
      P12KeypushChallenge.ensureColumns(statement);
    }
  }

  private static void ensureSchemaCommitted(P12WaveStateDao stateDao) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing state dao");
    SchemaGate gate;
    synchronized (SCHEMA_GATES) {
      gate = SCHEMA_GATES.computeIfAbsent(stateDao.database(), ignored -> new SchemaGate());
    }
    gate.ensure(stateDao);
  }

  public static void handlePaperAirplane(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handlePaperAirplane(
        stateDao,
        characterId,
        packet,
        overrides,
        P12EventConfigStore.monotonicNowMillis(System.currentTimeMillis()));
  }

  static void handlePaperAirplane(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid paper airplane actor");
    parseOptionalInt(packet.body(), 0, PAPER_AIRPLANE_MAX_DISTANCE, "paper airplane");
    requireEventActive(stateDao, EVENT_KEY_PAPER_AIRPLANE, nowMillis);
    ensureSchemaCommitted(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    PaperAirplaneOutcome outcome = stateDao.runAtomic(
        true, connection -> runPaperAirplaneTx(connection, characterId, businessDay, nowMillis));
    overrides.put("Result", 0);
    overrides.put("CurrentDistance", outcome.distance());
    overrides.put("MaxDistance", outcome.maxDistance());
    overrides.put("IsJackpot", outcome.jackpot());
    P12EventRewardBridge.markGoldSync(overrides);
    P12EventRewardBridge.markInventorySync(overrides, outcome.syncedSlots());
  }

  public static void handleKeypushStart(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleKeypushStart(
        stateDao,
        characterId,
        packet,
        overrides,
        P12EventConfigStore.monotonicNowMillis(System.currentTimeMillis()));
  }

  static void handleKeypushStart(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid keypush start actor");
    parseOptionalInt(packet.body(), 0, Integer.MAX_VALUE, "keypush start");
    requireEventActive(stateDao, EVENT_KEY_KEYPUSH, nowMillis);
    ensureSchemaCommitted(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    KeypushStartOutcome outcome = stateDao.runAtomic(
        true, connection -> runKeypushStartTx(connection, characterId, businessDay, nowMillis));
    overrides.put("Result", 0);
    overrides.put("PlayCount", outcome.playCount());
    if (outcome.goldChanged()) {
      P12EventRewardBridge.markGoldSync(overrides);
    }
    overrides.put("ChallengeSeed", outcome.challenge().nonce());
    overrides.put("ExpiresAt", outcome.challenge().expiresAt());
    overrides.put("SequenceLength", outcome.challenge().sequenceLength());
  }

  public static void handleKeypushReward(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleKeypushReward(
        stateDao,
        characterId,
        packet,
        overrides,
        P12EventConfigStore.monotonicNowMillis(System.currentTimeMillis()));
  }

  static void handleKeypushReward(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid keypush reward actor");
    P12KeypushChallenge.Submission submission = P12KeypushChallenge.decodeSubmission(packet.body());
    requireEventActive(stateDao, EVENT_KEY_KEYPUSH, nowMillis);
    ensureSchemaCommitted(stateDao);
    ValueSyncOutcome outcome = stateDao.runAtomic(
        true,
        connection -> runKeypushRewardTx(connection, characterId, submission, nowMillis));
    overrides.put("Result", 0);
    overrides.put("HighestScore", outcome.value());
    P12EventRewardBridge.markGoldSync(overrides);
    P12EventRewardBridge.markInventorySync(overrides, outcome.syncedSlots());
  }

  public static void handleBuilding(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleBuilding(
        stateDao,
        characterId,
        packet,
        overrides,
        P12EventConfigStore.monotonicNowMillis(System.currentTimeMillis()));
  }

  static void handleBuilding(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid building actor");
    int rawStep = parseOptionalInt(packet.body(), 0, BUILDING_MAX_STEP, "building step");
    int step = rawStep == 0 ? 1 : rawStep;
    requireEventActive(stateDao, EVENT_KEY_BUILDING, nowMillis);
    ensureSchemaCommitted(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    ValueSyncOutcome outcome = stateDao.runAtomic(
        true, connection -> runBuildingTx(connection, characterId, step, businessDay, nowMillis));
    overrides.put("Result", 0);
    overrides.put("BuildingFloorCount", outcome.value());
    P12EventRewardBridge.markGoldSync(overrides);
    P12EventRewardBridge.markInventorySync(overrides, outcome.syncedSlots());
  }

  public static void handleMiniGamePlay(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleMiniGamePlay(
        stateDao, characterId, (Session) null, packet, overrides);
  }

  public static void handleMiniGamePlay(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    handleMiniGamePlay(
        stateDao, characterId, resolveSessionKey(clientSession, characterId),
        packet, overrides, genericClockMs.getAsLong());
  }

  static void handleMiniGamePlay(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    handleMiniGamePlay(
        stateDao, characterId, resolveSessionKey(null, characterId), packet, overrides, nowMillis);
  }

  static void handleMiniGamePlay(
      P12WaveStateDao stateDao, int characterId, String sessionKey, Packet packet,
      Map<String, Object> overrides, long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid minigame play actor");
    int mode = parseOptionalInt(packet.body(), 0, 100, "minigame play");
    requireEventActive(stateDao, EVENT_KEY_GENERIC_MINIGAME, nowMillis);
    ensureSchemaCommitted(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    GenericPlayOutcome outcome =
        stateDao.runAtomic(
            true,
            connection -> runGenericPlayTx(connection, characterId, mode, businessDay, nowMillis));
    L073_EventRewardLedgerGuard.issueAuthoritativeClearToken(
        sessionKey, genericActivityKey(characterId, nowMillis), GENERIC_CLEAR_TOKENS);
    overrides.put("Result", 0);
    if (outcome.goldChanged()) {
      P12EventRewardBridge.markGoldSync(overrides);
    }
  }

  public static void handleMiniGameReward(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleMiniGameReward(stateDao, characterId, (Session) null, packet, overrides);
  }

  public static void handleMiniGameReward(
      P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    handleMiniGameReward(
        stateDao, characterId, resolveSessionKey(clientSession, characterId),
        packet, overrides, genericClockMs.getAsLong());
  }

  static void handleMiniGameReward(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    handleMiniGameReward(
        stateDao, characterId, resolveSessionKey(null, characterId), packet, overrides, nowMillis);
  }

  static void handleMiniGameReward(
      P12WaveStateDao stateDao, int characterId, String sessionKey, Packet packet,
      Map<String, Object> overrides, long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid minigame reward actor");
    int score = parseOptionalInt(packet.body(), 0, KEYPUSH_MAX_SCORE, "minigame reward");
    requireEventActive(stateDao, EVENT_KEY_GENERIC_MINIGAME, nowMillis);
    ensureSchemaCommitted(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    ClaimSync sync = stateDao.runAtomic(
        true,
        connection -> runGenericRewardTx(
            connection, characterId, sessionKey, score, businessDay, nowMillis));
    overrides.put("Result", 0);
    applyClaimSync(overrides, sync);
  }

  public static void handleBuildingEventReward(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    handleBuildingEventReward(stateDao, characterId, packet, overrides, System.currentTimeMillis());
  }

  static void handleBuildingEventReward(
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides,
      long nowMillis) {
    SocialBody.require(characterId > 0 && packet != null, "invalid building reward actor");
    int minFloor = parseOptionalInt(packet.body(), 0, BUILDING_MAX_FLOOR, "building reward");
    requireEventActive(stateDao, EVENT_KEY_BUILDING, nowMillis);
    ensureSchemaCommitted(stateDao);
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    ClaimSync sync = stateDao.runAtomic(
        true,
        connection -> runBuildingRewardTx(connection, characterId, minFloor, businessDay, nowMillis));
    overrides.put("Result", 0);
    applyClaimSync(overrides, sync);
  }

  public static MinigameState loadState(
      P12WaveStateDao stateDao, int characterId, String gameType) {
    ensureSchemaCommitted(stateDao);
    return stateDao.runAtomic(false, connection -> selectState(connection, characterId, gameType));
  }

  private static void requireEventActive(
      P12WaveStateDao stateDao, String eventKey, long nowMillis) {
    if (!P12EventConfigStore.isEventActive(stateDao, eventKey, nowMillis)) {
      throw new BusinessRejectionException("minigame event is not active: " + eventKey);
    }
  }

  private static void requireEventActiveInTx(
      Connection connection, String eventKey, long nowMillis) throws SQLException {
    if (!P12EventConfigStore.isEventActiveInTx(connection, eventKey, nowMillis)) {
      throw new BusinessRejectionException("minigame event is not active: " + eventKey);
    }
  }

  private static PaperAirplaneOutcome runPaperAirplaneTx(
      Connection connection, int characterId, String businessDay, long nowMillis)
      throws SQLException {
    requireEventActiveInTx(connection, EVENT_KEY_PAPER_AIRPLANE, nowMillis);
    String effectiveDay = claimDailyQuota(
        connection, characterId, EVENT_KEY_PAPER_AIRPLANE, businessDay,
        PAPER_AIRPLANE_DAILY_LIMIT, nowMillis);
    consumeEntryCost(
        connection, characterId, TICKET_PAPER_AIRPLANE, 1, PAPER_AIRPLANE_GOLD_COST, nowMillis);
    MinigameState prev = selectState(connection, characterId, GAME_PAPER_AIRPLANE);
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    int distance = computeFlightDistance();
    int bestDistance = Math.max(prev == null ? 0 : prev.bestScore(), distance);
    boolean jackpot = distance >= PAPER_AIRPLANE_JACKPOT_THRESHOLD;
    int prevJackpots = prev == null ? 0 : prev.jackpotCount();
    int jackpotCount = jackpot ? Math.addExact(prevJackpots, 1) : prevJackpots;
    MinigameState next = new MinigameState(
        nextPlayCount, distance, bestDistance, false, jackpotCount, effectiveDay, nowMillis);
    upsertState(connection, characterId, GAME_PAPER_AIRPLANE, next);
    String rewardKey = jackpot ? REWARD_PAPER_AIRPLANE_JACKPOT : REWARD_PAPER_AIRPLANE;
    long goldReward = jackpot ? PAPER_AIRPLANE_MAX_GOLD_REWARD : PAPER_AIRPLANE_NORMAL_GOLD_REWARD;
    int tokenReward = jackpot ? 3 : 1;
    List<InventorySlotSync> syncedSlots = grantReward(
        connection, characterId, rewardKey, goldReward, tokenReward, nowMillis,
        P12EventSessionService.OP_EVENT_PAPER_AIRPLANE, "minigame_paper_airplane",
        "l073:0x12BB:" + characterId + ":" + nextPlayCount + ":" + nowMillis);
    return new PaperAirplaneOutcome(distance, bestDistance, jackpot, syncedSlots);
  }

  private static KeypushStartOutcome runKeypushStartTx(
      Connection connection, int characterId, String businessDay, long nowMillis)
      throws SQLException {
    requireEventActiveInTx(connection, EVENT_KEY_KEYPUSH, nowMillis);
    MinigameState prev = selectState(connection, characterId, GAME_KEYPUSH);
    if (prev != null && prev.activeSession()
        && (prev.challengeExpiresAt() <= 0L || nowMillis <= prev.challengeExpiresAt())) {
      throw new BusinessRejectionException("keypush session already active");
    }
    String effectiveDay = claimDailyQuota(
        connection, characterId, EVENT_KEY_KEYPUSH, businessDay, KEYPUSH_DAILY_LIMIT, nowMillis);
    boolean goldChanged = consumeEntryCost(
        connection, characterId, TICKET_KEYPUSH, 1, KEYPUSH_GOLD_COST, nowMillis);
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    int prevValue = prev == null ? 0 : prev.currentValue();
    int prevBest = prev == null ? 0 : prev.bestScore();
    int prevJackpots = prev == null ? 0 : prev.jackpotCount();
    P12KeypushChallenge.ChallengeSpec challenge = P12KeypushChallenge.issue(nowMillis);
    MinigameState next = new MinigameState(
        nextPlayCount, prevValue, prevBest, true, prevJackpots, effectiveDay, nowMillis,
        challenge.nonce(), challenge.expiresAt(), challenge.params());
    upsertState(connection, characterId, GAME_KEYPUSH, next);
    return new KeypushStartOutcome(nextPlayCount, goldChanged, challenge);
  }

  private static ValueSyncOutcome runKeypushRewardTx(
      Connection connection, int characterId, P12KeypushChallenge.Submission submission,
      long nowMillis)
      throws SQLException {
    requireEventActiveInTx(connection, EVENT_KEY_KEYPUSH, nowMillis);
    MinigameState prev = selectState(connection, characterId, GAME_KEYPUSH);
    if (prev == null || !prev.activeSession()) {
      throw new BusinessRejectionException("keypush session not active");
    }
    long elapsedMs = nowMillis - prev.updatedAt();
    int score = P12KeypushChallenge.evaluateScore(
        prev.challengeNonce(),
        prev.challengeExpiresAt(),
        prev.challengeParams(),
        submission,
        elapsedMs,
        nowMillis);
    int bestScore = Math.max(prev.bestScore(), score);
    String settleSql = "UPDATE p12_minigame_state "
        + "SET current_value = ?, best_score = ?, active_session = 0, "
        + "challenge_nonce = 0, expires_at = 0, challenge_params = '', updated_at = ? "
        + "WHERE character_id = ? AND game_type = ? AND active_session = 1 AND challenge_nonce = ?";
    try (PreparedStatement statement = connection.prepareStatement(settleSql)) {
      statement.setInt(1, score);
      statement.setInt(2, bestScore);
      statement.setLong(3, nowMillis);
      statement.setInt(4, characterId);
      statement.setString(5, GAME_KEYPUSH);
      statement.setLong(6, prev.challengeNonce());
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("keypush session already settled");
      }
    }
    long goldReward = Math.min(KEYPUSH_MAX_GOLD_REWARD, 100L + (score / 500L) * 50L);
    int tokenReward = Math.max(1, Math.min(5, 1 + score / 2_000));
    List<InventorySlotSync> syncedSlots = grantReward(
        connection, characterId, REWARD_KEYPUSH, goldReward, tokenReward, nowMillis,
        P12EventSessionService.OP_EVENT_KEYPUSH_REWARD, "minigame_keypush",
        "l073:0x9734:" + characterId + ":" + prev.challengeNonce());
    return new ValueSyncOutcome(bestScore, syncedSlots);
  }

  private static ValueSyncOutcome runBuildingTx(
      Connection connection, int characterId, int step, String businessDay, long nowMillis)
      throws SQLException {
    requireEventActiveInTx(connection, EVENT_KEY_BUILDING, nowMillis);
    String effectiveDay = claimDailyQuota(
        connection, characterId, EVENT_KEY_BUILDING, businessDay, BUILDING_DAILY_LIMIT, nowMillis);
    MinigameState prev = selectState(connection, characterId, GAME_BUILDING);
    int prevFloor = prev == null ? 0 : prev.currentValue();
    int nextFloor = Math.addExact(prevFloor, step);
    if (nextFloor > BUILDING_MAX_FLOOR) {
      throw new BusinessRejectionException("building floor cap reached");
    }
    long totalGoldCost = Math.multiplyExact(BUILDING_GOLD_COST, step);
    consumeEntryCost(connection, characterId, TICKET_BUILDING, step, totalGoldCost, nowMillis);
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    int bestFloor = Math.max(prev == null ? 0 : prev.bestScore(), nextFloor);
    int prevJackpots = prev == null ? 0 : prev.jackpotCount();
    MinigameState next = new MinigameState(
        nextPlayCount, nextFloor, bestFloor, false, prevJackpots, effectiveDay, nowMillis);
    upsertState(connection, characterId, GAME_BUILDING, next);
    int tier = Math.min(10, 1 + nextFloor / 5);
    long goldReward = Math.min(BUILDING_MAX_GOLD_REWARD, 300L + 50L * tier);
    List<InventorySlotSync> syncedSlots = grantReward(
        connection, characterId, REWARD_BUILDING, goldReward, tier, nowMillis,
        P12EventSessionService.OP_EVENT_BUILDING, "minigame_building",
        "l073:0xA3D1:" + characterId + ":" + nextPlayCount + ":" + nowMillis);
    return new ValueSyncOutcome(bestFloor, syncedSlots);
  }

  private static GenericPlayOutcome runGenericPlayTx(
      Connection connection, int characterId, int mode, String businessDay, long nowMillis)
      throws SQLException {
    MinigameState prev = selectState(connection, characterId, GAME_GENERIC);
    if (prev != null && prev.activeSession()) {
      throw new BusinessRejectionException("generic minigame session already active");
    }
    String effectiveDay =
        resolveEffectiveDay(connection, characterId, EVENT_KEY_GENERIC_MINIGAME, businessDay);
    if (currentDailyCount(connection, characterId, EVENT_KEY_GENERIC_MINIGAME, effectiveDay)
        >= GENERIC_DAILY_LIMIT) {
      throw new BusinessRejectionException("daily minigame limit reached");
    }
    boolean goldChanged =
        consumeEntryCost(connection, characterId, TICKET_GENERIC, 1, GENERIC_GOLD_COST, nowMillis);
    int nextPlayCount = prev == null ? 1 : Math.addExact(prev.playCount(), 1);
    int prevBest = prev == null ? 0 : prev.bestScore();
    int prevJackpots = prev == null ? 0 : prev.jackpotCount();
    MinigameState next = new MinigameState(
        nextPlayCount, mode, prevBest, true, prevJackpots, effectiveDay, nowMillis);
    upsertState(connection, characterId, GAME_GENERIC, next);
    return new GenericPlayOutcome(nextPlayCount, goldChanged);
  }

  private static ClaimSync runGenericRewardTx(
      Connection connection, int characterId, String sessionKey, int score,
      String businessDay, long nowMillis) throws SQLException {
    MinigameState prev = selectState(connection, characterId, GAME_GENERIC);
    if (prev == null || !prev.activeSession()) {
      throw new BusinessRejectionException("generic minigame session not active");
    }
    int validScore = L073_EventRewardLedgerGuard.validateMinigameElapsedAndScore(
        prev.updatedAt(), nowMillis, KEYPUSH_MIN_ELAPSED_MS, KEYPUSH_MAX_SESSION_MS,
        KEYPUSH_MAX_SCORE_PER_SECOND, score);
    String effectiveDay = claimDailyQuota(
        connection, characterId, EVENT_KEY_GENERIC_MINIGAME, businessDay,
        GENERIC_DAILY_LIMIT, nowMillis);
    insertRewardClaimInTx(
        connection, characterId, GAME_GENERIC, effectiveDay, validScore,
        REWARD_ITEM_GENERIC, 1, GENERIC_GOLD_REWARD, nowMillis);
    int bestScore = Math.max(prev.bestScore(), validScore);
    String settleSql = "UPDATE p12_minigame_state "
        + "SET current_value = ?, best_score = ?, active_session = 0, updated_at = ? "
        + "WHERE character_id = ? AND game_type = ? AND active_session = 1";
    try (PreparedStatement stmt = connection.prepareStatement(settleSql)) {
      stmt.setInt(1, validScore);
      stmt.setInt(2, bestScore);
      stmt.setLong(3, nowMillis);
      stmt.setInt(4, characterId);
      stmt.setString(5, GAME_GENERIC);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("generic minigame session already settled");
      }
    }
    String requestKey = "l073:0x3458:" + characterId + ":" + effectiveDay + ":" + prev.updatedAt();
    grantProgressAndGold(
        connection, characterId, REWARD_GENERIC, GENERIC_GOLD_REWARD, 1, nowMillis,
        P12EventSessionService.OP_EVENT_MINIGAME_REWARD, "minigame_generic", requestKey);
    List<FeatureDb.InventoryChange> items = grantStockItemIfAvailable(
        connection, characterId, REWARD_ITEM_GENERIC, 1);
    L073_EventRewardLedgerGuard.consumeAuthoritativeClearToken(
        sessionKey, genericActivityKey(characterId, prev.updatedAt()), GENERIC_CLEAR_TOKENS);
    return new ClaimSync(true, items);
  }

  private static ClaimSync runBuildingRewardTx(
      Connection connection, int characterId, int minFloor, String businessDay, long nowMillis)
      throws SQLException {
    MinigameState building = selectState(connection, characterId, GAME_BUILDING);
    if (building == null || building.playCount() <= 0 || building.currentValue() <= 0) {
      throw new BusinessRejectionException("no completed building record");
    }
    if (minFloor > 0 && building.currentValue() < minFloor) {
      throw new BusinessRejectionException("building floor requirement not met");
    }
    String effectiveDay =
        resolveEffectiveDay(connection, characterId, EVENT_KEY_BUILDING, businessDay);
    insertRewardClaimInTx(
        connection, characterId, GAME_BUILDING, effectiveDay, building.currentValue(),
        REWARD_ITEM_BUILDING, 1, BUILDING_EVENT_BONUS_GOLD, nowMillis);
    String requestKey = "l073:0xBF01:" + characterId + ":" + effectiveDay;
    grantProgressAndGold(
        connection, characterId, REWARD_BUILDING, BUILDING_EVENT_BONUS_GOLD, 1, nowMillis,
        P12EventSessionService.OP_EVENT_BUILDING_REWARD, "minigame_building_bonus", requestKey);
    List<FeatureDb.InventoryChange> items = grantStockItemIfAvailable(
        connection, characterId, REWARD_ITEM_BUILDING, 1);
    return new ClaimSync(true, items);
  }

  private static void insertRewardClaimInTx(
      Connection connection,
      int characterId,
      String gameType,
      String businessDay,
      int milestone,
      String itemId,
      int count,
      long goldReward,
      long nowMillis)
      throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO p12_minigame_reward_claim "
            + "(character_id, game_type, business_day, milestone_value, reward_item_id, "
            + "reward_count, gold_granted, claimed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, gameType);
      stmt.setString(3, businessDay);
      stmt.setInt(4, milestone);
      stmt.setString(5, itemId);
      stmt.setInt(6, count);
      stmt.setLong(7, goldReward);
      stmt.setLong(8, nowMillis);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("minigame reward already claimed today: " + gameType);
      }
    }
  }

  private static List<FeatureDb.InventoryChange> grantStockItemIfAvailable(
      Connection connection, int characterId, String itemId, int count) throws SQLException {
    if (!P12StockSaveBridge.isEnabled()
        || !TradeModels.tableExists(connection, "character_inventory")
        || !TradeModels.tableExists(connection, "character_inventory_expansion")
        || !TradeModels.tableExists(connection, "InventoryExtendLevelInfo")
        || !TradeModels.tableExists(connection, "ItemInfo")
        || !TradeModels.tableExists(connection, "inventory_tab_map")) {
      return List.of();
    }
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
            + "AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return List.of();
        }
      }
    }
    try {
      return RewardInventory.give(connection, characterId, itemId, count);
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException("inventory full for minigame reward");
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException("minigame reward grant failed: " + failure.getMessage());
    }
  }

  private static void applyClaimSync(Map<String, Object> overrides, ClaimSync sync) {
    if (sync.goldUpdated()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!sync.items().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, sync.items());
    }
  }

  private static int computeFlightDistance() {
    return ThreadLocalRandom.current()
        .nextInt(PAPER_AIRPLANE_MIN_DISTANCE, PAPER_AIRPLANE_MAX_DISTANCE + 1);
  }

  private static int currentDailyCount(
      Connection connection, int characterId, String eventKey, String businessDay)
      throws SQLException {
    String sql = "SELECT play_count FROM p12_event_daily_participation "
        + "WHERE character_id = ? AND event_key = ? AND business_day = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
      statement.setString(3, businessDay);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static String resolveEffectiveDay(
      Connection connection, int characterId, String eventKey, String businessDay)
      throws SQLException {
    String sql = "SELECT MAX(business_day) FROM p12_event_daily_participation "
        + "WHERE character_id = ? AND event_key = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          String maxDay = rows.getString(1);
          if (maxDay != null && businessDay.compareTo(maxDay) < 0) {
            return maxDay;
          }
        }
      }
    }
    return businessDay;
  }

  private static String claimDailyQuota(
      Connection connection, int characterId, String eventKey, String businessDay,
      int dailyLimit, long nowMillis) throws SQLException {
    String effectiveDay = resolveEffectiveDay(connection, characterId, eventKey, businessDay);
    try (PreparedStatement statement = connection.prepareStatement(DAILY_PARTICIPATION_UPSERT)) {
      statement.setInt(1, characterId);
      statement.setString(2, eventKey);
      statement.setString(3, effectiveDay);
      statement.setLong(4, nowMillis);
      statement.setInt(5, dailyLimit);
      if (statement.executeUpdate() != 1) {
        throw new BusinessRejectionException("daily minigame limit reached");
      }
    }
    return effectiveDay;
  }

  private static int parseOptionalInt(byte[] body, int min, int max, String label) {
    if (body == null || body.length == 0) {
      return 0;
    }
    return parseExactInt(body, min, max, label);
  }

  private static int parseExactInt(byte[] body, int min, int max, String label) {
    SocialBody.require(body != null && body.length == 4, "invalid " + label + " payload");
    int value = P12WireDecoders.readIntAt(body, 0);
    SocialBody.require(value >= min && value <= max, label + " out of range");
    return value;
  }

  private static boolean consumeEntryCost(
      Connection connection, int characterId, String ticketKey, int ticketCost,
      long goldCost, long nowMillis) throws SQLException {
    SocialBody.require(ticketCost >= 1, "invalid ticket cost");
    String consumeTicketSql = "UPDATE p12_event_progress "
        + "SET progress_value = progress_value - ?, updated_at = ? "
        + "WHERE character_id = ? AND event_key = ? AND progress_value >= ?";
    try (PreparedStatement statement = connection.prepareStatement(consumeTicketSql)) {
      statement.setInt(1, ticketCost);
      statement.setLong(2, nowMillis);
      statement.setInt(3, characterId);
      statement.setString(4, ticketKey);
      statement.setInt(5, ticketCost);
      if (statement.executeUpdate() == 1) {
        return false;
      }
    }
    StockLedgerRows.adjustCharacterWallet(connection, characterId, -goldCost, 0L);
    return true;
  }

  private static void grantProgressAndGold(
      Connection connection, int characterId, String rewardKey,
      long goldReward, int tokenReward, long nowMillis,
      int opcode, String sourceTag, String requestKey) throws SQLException {
    String grantTokenSql = "INSERT INTO p12_event_progress "
        + "(character_id, event_key, progress_value, updated_at) VALUES (?, ?, ?, ?) "
        + "ON CONFLICT(character_id, event_key) DO UPDATE SET "
        + "progress_value = progress_value + excluded.progress_value, "
        + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(grantTokenSql)) {
      statement.setInt(1, characterId);
      statement.setString(2, rewardKey);
      statement.setInt(3, tokenReward);
      statement.setLong(4, nowMillis);
      statement.executeUpdate();
    }
    long[] nextWallet = StockLedgerRows.adjustCharacterWallet(connection, characterId, goldReward, 0L);
    if (goldReward > 0L) {
      boolean recorded = L073_EventRewardLedgerGuard.recordEventRewardGoldLedger(
          connection, characterId, opcode, sourceTag, requestKey, goldReward, nextWallet[0]);
      L073_EventRewardLedgerGuard.requireLedgerRecorded(goldReward, recorded);
    }
  }

  private static List<InventorySlotSync> grantReward(
      Connection connection, int characterId, String rewardKey,
      long goldReward, int tokenReward, long nowMillis,
      int opcode, String sourceTag, String requestKey) throws SQLException {
    grantProgressAndGold(
        connection, characterId, rewardKey, goldReward, tokenReward, nowMillis,
        opcode, sourceTag, requestKey);
    return P12EventRewardBridge.grantRewardItemInTx(
        connection,
        characterId,
        REWARD_ITEM_ID,
        tokenReward,
        null,
        "inventory full for minigame reward");
  }

  private static String resolveSessionKey(Session clientSession, int characterId) {
    if (clientSession != null && clientSession.id() != null && !clientSession.id().isBlank()) {
      return clientSession.id().trim();
    }
    return "char:" + characterId;
  }

  private static String genericActivityKey(int characterId, long startedAtMs) {
    return "minigame:generic:" + characterId + ":" + startedAtMs;
  }

  private static MinigameState selectState(
      Connection connection, int characterId, String gameType) throws SQLException {
    String sql = "SELECT play_count, current_value, best_score, active_session, jackpot_count, "
        + "last_play_date, updated_at, challenge_nonce, expires_at, challenge_params "
        + "FROM p12_minigame_state WHERE character_id = ? AND game_type = ?";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, gameType);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new MinigameState(
            rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getInt(4) == 1,
            rows.getInt(5), rows.getString(6), rows.getLong(7),
            rows.getLong(8), rows.getLong(9), rows.getString(10));
      }
    }
  }

  private static void upsertState(
      Connection connection, int characterId, String gameType, MinigameState state)
      throws SQLException {
    String sql = "INSERT INTO p12_minigame_state "
        + "(character_id, game_type, play_count, current_value, best_score, active_session, "
        + "jackpot_count, last_play_date, updated_at, challenge_nonce, expires_at, challenge_params) "
        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
        + "ON CONFLICT(character_id, game_type) DO UPDATE SET "
        + "play_count = excluded.play_count, current_value = excluded.current_value, "
        + "best_score = excluded.best_score, active_session = excluded.active_session, "
        + "jackpot_count = excluded.jackpot_count, last_play_date = excluded.last_play_date, "
        + "updated_at = excluded.updated_at, challenge_nonce = excluded.challenge_nonce, "
        + "expires_at = excluded.expires_at, challenge_params = excluded.challenge_params";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, gameType);
      statement.setInt(3, state.playCount());
      statement.setInt(4, state.currentValue());
      statement.setInt(5, state.bestScore());
      statement.setInt(6, state.activeSession() ? 1 : 0);
      statement.setInt(7, state.jackpotCount());
      statement.setString(8, state.lastPlayDate());
      statement.setLong(9, state.updatedAt());
      statement.setLong(10, state.challengeNonce());
      statement.setLong(11, state.challengeExpiresAt());
      statement.setString(12, state.challengeParams());
      statement.executeUpdate();
    }
  }
}
