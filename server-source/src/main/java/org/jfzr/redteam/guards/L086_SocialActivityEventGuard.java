/* 【模块职责】为 P12SocialActivityEventService 写入路由提供事务内单调时钟、窗口复核、驻村停留时长核验与可选账号去重守卫。
 * 【上游入口与下游输出】供 P12SocialActivityEventService(0x69A9/0x1B0B/0x6326)在 runAtomic(true) 内单行调用；复用 P12EventConfigStore 与 fail-closed 发奖语义。
 * 【线程模型与不变量】无可变静态状态；单调时钟经 P12EventConfigStore.monotonicNowMillis 推进；任一校验失败抛 BusinessRejectionException 整单回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改停留阈值、去重策略或发奖桥接后运行 L086_SocialActivityEventRaceTest 与 P12C11EventRoutesRegression。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.DailyGrants;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.P12EventConfigStore;
import org.jfzr.feature.P12SocialActivityEventService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

/**
 * Zero-conflict production guard capsule for {@link P12SocialActivityEventService} write routes
 * ({@code 0x69A9}, {@code 0x1B0B}, {@code 0x6326}).
 *
 * <p>Closes zero-stay/empty-packet parking village claims, pre-transaction event-window TOCTOU,
 * and cross-06:00 CST clock-rollback replays while preserving original reward values (600 gold + 1
 * {@code Event_Bind_EnhanceStone}) and leaving read-only {@code 0xD347} power ranking untouched.
 */
public final class L086_SocialActivityEventGuard {
  public static final int DEFAULT_MIN_STAY_MINUTES = 10;
  public static final int MAX_STAY_MINUTES = 1_440;
  public static final long PARKING_VILLAGE_GOLD_REWARD =
      P12SocialActivityEventService.PARKING_VILLAGE_GOLD_REWARD;
  public static final String REWARD_ITEM_PARKING_VILLAGE =
      P12SocialActivityEventService.REWARD_ITEM_PARKING_VILLAGE;
  public static final int PARKING_VILLAGE_ITEM_COUNT = 1;

  private static final long MILLIS_PER_MINUTE = 60_000L;
  private static final String TABLE_PARKING_CLAIM = "p12_parking_village_claim";
  private static final String FULL_BAG_MESSAGE = "inventory full for activity reward";

  public static final ParkingClaimPolicy DEFAULT_POLICY =
      new ParkingClaimPolicy(DEFAULT_MIN_STAY_MINUTES, false, false);

  /** Immutable monotonic clock and 06:00 CST business-day snapshot sampled inside a transaction. */
  public record TxEventStamp(
      long monotonicNowMillis, LocalDate businessDay, String businessDayKey) {
    public TxEventStamp {
      Objects.requireNonNull(businessDay, "businessDay");
      Objects.requireNonNull(businessDayKey, "businessDayKey");
    }
  }

  /** Configurable policy for {@code 0x1B0B} parking village stay verification and deduplication. */
  public record ParkingClaimPolicy(
      int minStayMinutes, boolean requireTownPresence, boolean dedupByAccount) {
    public ParkingClaimPolicy {
      if (minStayMinutes <= 0 || minStayMinutes > MAX_STAY_MINUTES) {
        throw new IllegalArgumentException(
            "minStayMinutes must be in [1, " + MAX_STAY_MINUTES + "]");
      }
    }
  }

  /** Stock sync outcome returned from a guarded reward claim. */
  public record RewardSync(boolean goldUpdated, List<FeatureDb.InventoryChange> items) {
    public RewardSync {
      items = items == null ? List.of() : List.copyOf(items);
    }
  }

  /**
   * Callback allowing {@link P12SocialActivityEventService} to pass its package-private
   * {@code P12EventRewardBridge.grantRewardBundleStrictInTx} directly on 1-line wiring while
   * keeping this guard capsule fail-closed in standalone execution.
   */
  @FunctionalInterface
  public interface RewardBundleGrantor {
    RewardSync grantStrictInTx(
        Connection connection,
        int characterId,
        long goldDelta,
        String itemId,
        int itemCount,
        String fullMessage)
        throws SQLException;
  }

  /** In-transaction write callback receiving the validated monotonic {@link TxEventStamp}. */
  @FunctionalInterface
  public interface GuardedTxAction<T> {
    T run(Connection connection, TxEventStamp stamp) throws SQLException;
  }

  private L086_SocialActivityEventGuard() {}

  /**
   * Executes a guarded write action inside {@code stateDao.runAtomic(true, ...)} after advancing
   * the monotonic clock high-water mark and verifying {@code P12EventConfigStore.isEventActiveInTx}
   * on the same write-locked connection.
   */
  public static <T> T executeActiveSocialWrite(
      P12WaveStateDao stateDao, String eventKey, Clock clock, GuardedTxAction<T> action) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing state dao");
    Objects.requireNonNull(action, "action");
    Clock effectiveClock = clock == null ? Clock.systemUTC() : clock;
    return stateDao.runAtomic(
        true,
        connection -> {
          TxEventStamp stamp = captureAndRequireActiveInTx(connection, eventKey, effectiveClock);
          return action.run(connection, stamp);
        });
  }

  /**
   * Advances {@link P12EventConfigStore#monotonicNowMillis(long)}, derives the 06:00 CST business
   * day from that single monotonic timestamp, and verifies {@code isEventActiveInTx} atomically.
   */
  public static TxEventStamp captureAndRequireActiveInTx(
      Connection connection, String eventKey, Clock clock) throws SQLException {
    SocialBody.require(connection != null, "missing transaction connection");
    SocialBody.require(eventKey != null && !eventKey.isBlank(), "missing event key");
    long rawNow = Objects.requireNonNull(clock, "clock").millis();
    long monotonicNow = P12EventConfigStore.monotonicNowMillis(rawNow);
    if (!P12EventConfigStore.isEventActiveInTx(connection, eventKey, monotonicNow)) {
      throw new BusinessRejectionException("social activity event not active: " + eventKey);
    }
    LocalDate businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(monotonicNow));
    return new TxEventStamp(monotonicNow, businessDay, businessDay.toString());
  }

  /**
   * Parses and validates the {@code 0x1B0B} payload strictly: rejects null/empty payloads,
   * malformed lengths, {@code stayMinutes <= 0}, or values below {@code minStayMinutes}.
   */
  public static int parseRequiredStayMinutes(byte[] body, int minStayMinutes) {
    if (minStayMinutes <= 0 || minStayMinutes > MAX_STAY_MINUTES) {
      throw new BusinessRejectionException("invalid parking village stay threshold");
    }
    if (body == null || body.length != 4) {
      throw new BusinessRejectionException("parking village stay payload required");
    }
    int requested = readLittleEndianInt(body);
    if (requested <= 0 || requested < minStayMinutes || requested > MAX_STAY_MINUTES) {
      throw new BusinessRejectionException(
          "parking village stay minutes below threshold: " + requested);
    }
    return requested;
  }

  /**
   * Computes authoritative server-side stay duration in whole minutes from {@code stayStartMillis}
   * to {@code monotonicNowMillis}, optionally clipped to the current 06:00 CST business-day start.
   */
  public static int computeServerStayMinutes(
      long stayStartMillis, long monotonicNowMillis, boolean dayScoped) {
    if (stayStartMillis <= 0L || monotonicNowMillis <= stayStartMillis) {
      return 0;
    }
    long effectiveStart = stayStartMillis;
    if (dayScoped) {
      LocalDate day = DailyGrants.businessDay(Instant.ofEpochMilli(monotonicNowMillis));
      long dayStartMillis = DailyGrants.dayStartEpochSecond(day) * 1_000L;
      effectiveStart = Math.max(effectiveStart, dayStartMillis);
    }
    if (monotonicNowMillis <= effectiveStart) {
      return 0;
    }
    long elapsedMinutes = (monotonicNowMillis - effectiveStart) / MILLIS_PER_MINUTE;
    return (int) Math.min(MAX_STAY_MINUTES, elapsedMinutes);
  }

  /**
   * End-to-end guarded {@code 0x1B0B} parking village claim using a live {@link Session}.
   * Uses {@link Session#connectedAt()} as the authoritative server stay anchor.
   */
  public static void handleParkingVillageGuarded(
      P12WaveStateDao stateDao,
      Session session,
      int characterId,
      Packet packet,
      Map<String, Object> overrides,
      Clock clock,
      ParkingClaimPolicy policy,
      RewardBundleGrantor grantor) {
    SocialBody.require(session != null && session.connectedAt() != null, "missing active session");
    long stayStartMillis = session.connectedAt().toEpochMilli();
    boolean inTown = session.villageEntry();
    handleParkingVillageGuarded(
        stateDao,
        characterId,
        packet,
        stayStartMillis,
        inTown,
        overrides,
        clock,
        policy,
        grantor);
  }

  /**
   * End-to-end guarded {@code 0x1B0B} parking village claim. Ensures schema outside the claim
   * transaction, then performs monotonic clock sampling, in-tx window check, stay-time check,
   * monotonic business-day check, optional account dedup, and fail-closed reward delivery inside a
   * single {@code runAtomic(true)} transaction.
   */
  public static void handleParkingVillageGuarded(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      long serverStayStartMillis,
      boolean inTown,
      Map<String, Object> overrides,
      Clock clock,
      ParkingClaimPolicy policy,
      RewardBundleGrantor grantor) {
    SocialBody.require(stateDao != null && stateDao.database() != null, "missing state dao");
    SocialBody.require(characterId > 0 && packet != null, "invalid parking village actor");
    SocialBody.require(overrides != null, "missing overrides map");
    ParkingClaimPolicy effectivePolicy = policy == null ? DEFAULT_POLICY : policy;
    int clientStayMinutes =
        parseRequiredStayMinutes(packet.body(), effectivePolicy.minStayMinutes());
    ensureSchemaCommitted(stateDao);
    RewardBundleGrantor effectiveGrantor =
        grantor == null ? L086_SocialActivityEventGuard::grantRewardBundleStrictFallbackInTx : grantor;
    RewardSync sync =
        executeActiveSocialWrite(
            stateDao,
            P12SocialActivityEventService.EVENT_KEY_PARKING_VILLAGE,
            clock,
            (connection, stamp) ->
                claimParkingVillageGuardedInTx(
                    connection,
                    characterId,
                    clientStayMinutes,
                    serverStayStartMillis,
                    inTown,
                    stamp,
                    effectivePolicy,
                    effectiveGrantor));
    overrides.put("Result", 0);
    applyStockSync(overrides, sync);
  }

  /**
   * In-transaction core for {@code 0x1B0B} parking village claim. Caller must already hold the
   * write lock and have validated {@code stamp} via {@link #captureAndRequireActiveInTx}.
   */
  public static RewardSync claimParkingVillageGuardedInTx(
      Connection connection,
      int characterId,
      int clientStayMinutes,
      long serverStayStartMillis,
      boolean inTown,
      TxEventStamp stamp,
      ParkingClaimPolicy policy,
      RewardBundleGrantor grantor)
      throws SQLException {
    Objects.requireNonNull(stamp, "stamp");
    ParkingClaimPolicy effectivePolicy = policy == null ? DEFAULT_POLICY : policy;
    if (effectivePolicy.requireTownPresence() && !inTown) {
      throw new BusinessRejectionException("parking village claim requires town presence");
    }
    int serverStayMinutes =
        computeServerStayMinutes(serverStayStartMillis, stamp.monotonicNowMillis(), true);
    if (clientStayMinutes < effectivePolicy.minStayMinutes()
        || serverStayMinutes < effectivePolicy.minStayMinutes()) {
      throw new BusinessRejectionException(
          "server parking village stay duration insufficient: " + serverStayMinutes);
    }
    requireMonotonicClaimDayInTx(connection, characterId, stamp.businessDay());
    if (effectivePolicy.dedupByAccount()) {
      requireAccountNotClaimedTodayInTx(connection, characterId, stamp.businessDayKey());
    }
    int recordedStay = Math.min(clientStayMinutes, serverStayMinutes);
    insertParkingClaimOrRejectInTx(
        connection, characterId, stamp.businessDayKey(), recordedStay, stamp.monotonicNowMillis());
    RewardBundleGrantor effectiveGrantor =
        grantor == null ? L086_SocialActivityEventGuard::grantRewardBundleStrictFallbackInTx : grantor;
    return effectiveGrantor.grantStrictInTx(
        connection,
        characterId,
        PARKING_VILLAGE_GOLD_REWARD,
        REWARD_ITEM_PARKING_VILLAGE,
        PARKING_VILLAGE_ITEM_COUNT,
        FULL_BAG_MESSAGE);
  }

  /** Applies stock gold and item sync markers matching {@link P12SocialActivityEventService}. */
  public static void applyStockSync(Map<String, Object> overrides, RewardSync sync) {
    if (overrides == null || sync == null) {
      return;
    }
    if (sync.goldUpdated()) {
      overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!sync.items().isEmpty()) {
      overrides.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, sync.items());
    }
  }

  /**
   * Fail-closed reward bundle grantor mirroring {@code P12EventRewardBridge.grantRewardBundleStrictInTx}
   * for standalone/test invocation outside {@code org.jfzr.feature}.
   */
  public static RewardSync grantRewardBundleStrictFallbackInTx(
      Connection connection,
      int characterId,
      long goldDelta,
      String itemId,
      int itemCount,
      String fullMessage)
      throws SQLException {
    if (goldDelta < 0L || itemCount < 0) {
      throw new BusinessRejectionException("invalid negative event reward bundle");
    }
    boolean goldUpdated = grantGoldStrictInTx(connection, characterId, goldDelta);
    List<FeatureDb.InventoryChange> changes =
        grantItemStrictInTx(connection, characterId, itemId, itemCount, fullMessage);
    return new RewardSync(goldUpdated, changes);
  }

  private static void ensureSchemaCommitted(P12WaveStateDao stateDao) {
    stateDao.runAtomic(
        true,
        connection -> {
          P12SocialActivityEventService.ensureSchema(connection);
          return Boolean.TRUE;
        });
  }

  private static void requireMonotonicClaimDayInTx(
      Connection connection, int characterId, LocalDate businessDay) throws SQLException {
    String sql = "SELECT MAX(business_day) FROM " + TABLE_PARKING_CLAIM + " WHERE character_id = ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        String rawMax = rows.next() ? rows.getString(1) : null;
        if (rawMax == null || rawMax.isBlank()) {
          return;
        }
        LocalDate lastDay = parseBusinessDayStrict(rawMax);
        if (!businessDay.isAfter(lastDay)) {
          throw new BusinessRejectionException(
              "parking village reward already claimed for day or rollback detected: "
                  + businessDay);
        }
      }
    }
  }

  private static void requireAccountNotClaimedTodayInTx(
      Connection connection, int characterId, String businessDayKey) throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      throw new BusinessRejectionException("character table missing for account dedup");
    }
    String sql =
        "SELECT 1 FROM "
            + TABLE_PARKING_CLAIM
            + " c JOIN game_character g ON g.id = c.character_id "
            + "WHERE g.account_id = (SELECT account_id FROM game_character WHERE id = ? LIMIT 1) "
            + "AND c.business_day = ? LIMIT 1";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, businessDayKey);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          throw new BusinessRejectionException(
              "parking village reward already claimed by account today");
        }
      }
    }
  }

  private static void insertParkingClaimOrRejectInTx(
      Connection connection,
      int characterId,
      String businessDayKey,
      int stayMinutes,
      long monotonicNowMillis)
      throws SQLException {
    String insertSql =
        "INSERT OR IGNORE INTO "
            + TABLE_PARKING_CLAIM
            + " (character_id, business_day, stay_minutes, gold_granted, claimed_at) "
            + "VALUES (?, ?, ?, ?, ?)";
    try (PreparedStatement stmt = connection.prepareStatement(insertSql)) {
      stmt.setInt(1, characterId);
      stmt.setString(2, businessDayKey);
      stmt.setInt(3, stayMinutes);
      stmt.setLong(4, PARKING_VILLAGE_GOLD_REWARD);
      stmt.setLong(5, monotonicNowMillis);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("parking village reward already claimed today");
      }
    }
  }

  private static boolean grantGoldStrictInTx(
      Connection connection, int characterId, long goldDelta) throws SQLException {
    if (goldDelta == 0L) {
      return false;
    }
    if (!P12StockSaveBridge.isEnabled()
        || characterId <= 0
        || !TradeModels.tableExists(connection, "game_character")
        || !TradeModels.columnExists(connection, "game_character", "gold")) {
      throw new BusinessRejectionException("stock character unavailable: " + characterId);
    }
    if (goldDelta > Integer.MAX_VALUE) {
      throw new BusinessRejectionException("wallet ceiling exceeded for event reward");
    }
    long ceiling = Integer.MAX_VALUE - goldDelta;
    String sql =
        "UPDATE game_character SET gold = gold + ? "
            + "WHERE id = ? AND typeof(gold) = 'integer' AND gold BETWEEN 0 AND ?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, goldDelta);
      stmt.setInt(2, characterId);
      stmt.setLong(3, ceiling);
      if (stmt.executeUpdate() != 1) {
        throw new BusinessRejectionException("wallet ceiling exceeded or character missing");
      }
      return true;
    }
  }

  private static List<FeatureDb.InventoryChange> grantItemStrictInTx(
      Connection connection, int characterId, String itemId, int itemCount, String fullMessage)
      throws SQLException {
    if (itemCount == 0) {
      return List.of();
    }
    if (!P12StockSaveBridge.isEnabled() || itemId == null || itemId.isBlank()) {
      throw new BusinessRejectionException("stock reward inventory unavailable");
    }
    try {
      return new ArrayList<>(RewardInventory.give(connection, characterId, itemId, itemCount));
    } catch (RewardInventory.Full full) {
      throw new BusinessRejectionException(
          fullMessage == null || fullMessage.isBlank() ? FULL_BAG_MESSAGE : fullMessage);
    } catch (SQLException sqlFailure) {
      throw sqlFailure;
    } catch (Exception failure) {
      throw new BusinessRejectionException("event reward grant failed: " + failure.getMessage());
    }
  }

  private static LocalDate parseBusinessDayStrict(String raw) {
    try {
      return LocalDate.parse(raw.trim());
    } catch (DateTimeParseException corrupted) {
      throw new IllegalStateException("Corrupted parking village business_day: " + raw, corrupted);
    }
  }

  private static int readLittleEndianInt(byte[] body) {
    return (body[0] & 0xFF)
        | ((body[1] & 0xFF) << 8)
        | ((body[2] & 0xFF) << 16)
        | ((body[3] & 0xFF) << 24);
  }
}
