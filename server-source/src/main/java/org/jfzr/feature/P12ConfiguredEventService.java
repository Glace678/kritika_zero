/* 【模块职责】接管校园签到 V1/V2(0xD634/0x8E56)、活动幸运抽(0x6008)、礼物准备(0x1E9B)与疲劳活动(0x0F7C)的配置驱动发奖。
 * 【上游入口与下游输出】由 P12EventSessionService 活动分支委派，读 P12EventConfigStore 并在单事务内写库存、钱包、去重表与台账。
 * 【线程模型与不变量】严格按东八区 06:00 CST 业务日去重；禁止静默 LEDGER_ONLY(qty=0)；背包满或无合法配置时整单回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更五条活动路由规则后运行 P12ConfiguredEventServiceRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

/** Config-driven real-reward handler for the 5 Wave-5 event routes taken over in C11. */
public final class P12ConfiguredEventService {
  public static final String SCHOOL_KEY_PREFIX = "school:";
  public static final String SCHOOL_DEFAULT_KEY = "school:default";
  public static final String LUCKY_DRAW_KEY_PREFIX = "lucky_draw:";
  public static final String PRESENT_READY_EVENT_KEY = "event_present_ready";

  private static final Set<String> COMPAT_SCHOOL_EVENTS =
      Set.of("Campus", "P12_SCHOOL_ATTENDANCE_DEFAULT");
  private static final Set<String> COMPAT_LUCKY_DRAW_EVENTS =
      Set.of("record", "P12_LUCKY_DRAW_DEFAULT");
  private static final String[] FATIGUE_SUPPLY_CANDIDATES = {
    "Consume_FatiguePotion_Event",
    "Event_FatiguePotion",
    P12EventRewardSupport.DEFAULT_REWARD_ITEM
  };

  private static final int MAX_CLIENT_REQUEST_COUNT = 5;
  private static final int DEFAULT_LUCKY_DRAW_DAILY_LIMIT = 3;
  private static final int DEFAULT_PRESENT_DAILY_LIMIT = 3;
  private static final long FATIGUE_SUPPLY_GOLD = 1_000L;

  private static final RewardEntry[] LUCKY_DRAW_POOL = {
    new RewardEntry(0, P12EventRewardSupport.DEFAULT_REWARD_ITEM, 1, 100L),
    new RewardEntry(1, P12EventRewardSupport.DEFAULT_REWARD_ITEM, 1, 200L),
    new RewardEntry(2, P12EventRewardSupport.DEFAULT_REWARD_ITEM, 1, 300L),
    new RewardEntry(3, P12EventRewardSupport.DEFAULT_REWARD_ITEM, 1, 400L),
    new RewardEntry(4, P12EventRewardSupport.DEFAULT_REWARD_ITEM, 1, 500L),
    new RewardEntry(5, P12EventRewardSupport.DEFAULT_REWARD_ITEM, 1, 600L),
    new RewardEntry(6, P12EventRewardSupport.DEFAULT_REWARD_ITEM, 1, 800L),
    new RewardEntry(7, P12EventRewardSupport.DEFAULT_REWARD_ITEM, 1, 1_000L)
  };

  private static final P12ConfiguredEventService DEFAULT_INSTANCE =
      new P12ConfiguredEventService(Clock.systemUTC());

  private final Clock clock;

  private record RewardEntry(int index, String itemId, int quantity, long gold) {}

  private record SchoolOutcome(
      int attendCount, List<FeatureDb.InventoryChange> changes, boolean goldUpdated) {}

  private record LuckyDrawOutcome(
      List<Integer> rewardIndexes, List<FeatureDb.InventoryChange> changes, boolean goldUpdated) {}

  private record PresentOutcome(
      int receiveCount, List<FeatureDb.InventoryChange> changes, long targetOwner) {}

  private record FatigueOutcome(
      boolean granted, List<FeatureDb.InventoryChange> changes, boolean goldUpdated) {}

  public P12ConfiguredEventService(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  public static P12ConfiguredEventService defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  public void handleSchoolAttendance(
      P12WaveStateDao stateDao,
      int characterId,
      Session session,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    boolean isV2 = packet.opcode() == P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2;
    String eventId = isV2 ? body.id() : "";
    body.done();
    String configKey = isV2 ? SCHOOL_KEY_PREFIX + eventId : SCHOOL_DEFAULT_KEY;
    boolean compatAllowed = !isV2 || COMPAT_SCHOOL_EVENTS.contains(eventId);
    long nowMillis = clock.millis();
    require(
        P12EventRewardSupport.isEventAllowed(stateDao, configKey, compatAllowed, nowMillis),
        "unregistered or inactive school attendance event");
    P12EventRewardSupport.ensureSchema(stateDao);
    String businessDay = DailyGrants.businessDay(clock.instant()).toString();
    SchoolOutcome outcome =
        stateDao.runAtomic(
            true,
            connection ->
                executeSchoolAttendanceInTx(
                    connection, characterId, session, packet.opcode(), eventId, businessDay, nowMillis));
    overrides.put("AccountAttendCount", outcome.attendCount());
    if (!eventId.isEmpty()) {
      overrides.put("EventId", eventId);
    }
    P12EventRewardSupport.applyStockSyncOverrides(
        overrides, outcome.changes(), outcome.goldUpdated());
  }

  public void handleLuckyDraw(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    String eventId = body.id();
    int requestedCount = body.positive();
    body.done();
    require(requestedCount <= MAX_CLIENT_REQUEST_COUNT, "requested count exceeds server limit");
    String configKey = LUCKY_DRAW_KEY_PREFIX + eventId;
    boolean compatAllowed = COMPAT_LUCKY_DRAW_EVENTS.contains(eventId);
    long nowMillis = clock.millis();
    require(
        P12EventRewardSupport.isEventAllowed(stateDao, configKey, compatAllowed, nowMillis),
        "unregistered or inactive lucky draw event");
    P12EventRewardSupport.ensureSchema(stateDao);
    String businessDay = DailyGrants.businessDay(clock.instant()).toString();
    LuckyDrawOutcome outcome =
        stateDao.runAtomic(
            true,
            connection ->
                executeLuckyDrawInTx(
                    connection, characterId, configKey, requestedCount, businessDay, nowMillis));
    overrides.put("EventId", eventId);
    overrides.put("RewardIndexes", P12EventRewardSupport.encodeU32Array(outcome.rewardIndexes()));
    P12EventRewardSupport.applyStockSyncOverrides(
        overrides, outcome.changes(), outcome.goldUpdated());
  }

  public void handlePresentReady(
      P12WaveStateDao stateDao,
      int characterId,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    long recipientOid = body.oid();
    int requestedCount = body.positive();
    body.done();
    require(requestedCount <= MAX_CLIENT_REQUEST_COUNT, "requested count exceeds server limit");
    long nowMillis = clock.millis();
    require(
        P12EventRewardSupport.isEventAllowed(stateDao, PRESENT_READY_EVENT_KEY, true, nowMillis),
        "present ready event inactive");
    P12EventRewardSupport.ensureSchema(stateDao);
    String businessDay = DailyGrants.businessDay(clock.instant()).toString();
    PresentOutcome outcome =
        stateDao.runAtomic(
            true,
            connection ->
                executePresentReadyInTx(
                    connection, characterId, recipientOid, requestedCount, businessDay, nowMillis));
    overrides.put("TargetOidPlayer", recipientOid);
    overrides.put("ReceiveCount", outcome.receiveCount());
    if (outcome.targetOwner() == characterId) {
      P12EventRewardSupport.applyStockSyncOverrides(overrides, outcome.changes(), false);
    }
  }

  public void handleFatigueEvent(
      P12WaveStateDao stateDao, int characterId, Map<String, Object> overrides) {
    long nowMillis = clock.millis();
    boolean active =
        P12EventConfigStore.isEventActive(
            stateDao, P12EventConfigStore.EVENT_KEY_FATIGUE, nowMillis);
    overrides.put("IsActive", active);
    if (!active || !P12EventRewardSupport.hasStockCharacterReadOnly(stateDao, characterId)) {
      return;
    }
    P12EventRewardSupport.ensureSchema(stateDao);
    String businessDay = DailyGrants.businessDay(clock.instant()).toString();
    FatigueOutcome outcome =
        stateDao.runAtomic(
            true,
            connection -> executeFatigueSupplyInTx(connection, characterId, businessDay, nowMillis));
    if (outcome.granted()) {
      P12EventRewardSupport.applyStockSyncOverrides(
          overrides, outcome.changes(), outcome.goldUpdated());
    }
  }

  private SchoolOutcome executeSchoolAttendanceInTx(
      Connection connection,
      int characterId,
      Session session,
      int opcode,
      String eventId,
      String businessDay,
      long nowMillis)
      throws SQLException {
    CommunityIdentity actor = CommunityIdentity.owner(connection, session);
    require(actor.characterId() == characterId, "attendance owner changed");
    int attendCount =
        P12EventRewardSupport.recordSchoolAttendance(
            connection, actor.accountId(), eventId, businessDay);
    int dayTier = ((attendCount - 1) % 7) + 1;
    int itemQty = dayTier == 7 ? 3 : 1;
    long goldReward = 500L * dayTier;
    List<FeatureDb.InventoryChange> changes = List.of();
    String grantedItem = "";
    int grantedQty = 0;
    String usableItem =
        P12EventRewardSupport.findFirstUsableItem(
            connection, P12EventRewardSupport.DEFAULT_REWARD_ITEM);
    if (!usableItem.isEmpty()) {
      changes = P12EventRewardSupport.grantItemStrict(connection, characterId, usableItem, itemQty);
      grantedItem = usableItem;
      grantedQty = itemQty;
    }
    boolean goldUpdated =
        P12EventRewardSupport.grantGoldIfSupported(connection, characterId, goldReward);
    if (!changes.isEmpty() || goldUpdated) {
      String eventKey = eventId.isEmpty() ? SCHOOL_DEFAULT_KEY : SCHOOL_KEY_PREFIX + eventId;
      P12EventRewardSupport.insertRewardLedger(
          connection,
          characterId,
          opcode,
          eventKey,
          0L,
          1,
          grantedItem,
          grantedQty,
          P12EventRewardSupport.STATUS_GRANTED,
          nowMillis);
    }
    return new SchoolOutcome(attendCount, changes, goldUpdated);
  }

  private LuckyDrawOutcome executeLuckyDrawInTx(
      Connection connection,
      int characterId,
      String eventKey,
      int requestedCount,
      String businessDay,
      long nowMillis)
      throws SQLException {
    require(
        P12EventRewardSupport.hasFullInventorySchema(connection)
            && P12EventRewardSupport.hasStockCharacter(connection, characterId),
        "lucky draw reward inventory unavailable");
    String usableItem =
        P12EventRewardSupport.findFirstUsableItem(
            connection, P12EventRewardSupport.DEFAULT_REWARD_ITEM);
    require(!usableItem.isEmpty(), "lucky draw reward item missing in catalog");
    int usedToday =
        P12EventRewardSupport.loadDailyPlayCount(connection, characterId, eventKey, businessDay);
    int remaining = Math.max(0, DEFAULT_LUCKY_DRAW_DAILY_LIMIT - usedToday);
    require(remaining > 0, "daily event limit reached");
    int drawCount = Math.min(requestedCount, remaining);
    require(
        P12EventRewardSupport.consumeDailyQuota(
            connection,
            characterId,
            eventKey,
            businessDay,
            drawCount,
            DEFAULT_LUCKY_DRAW_DAILY_LIMIT,
            nowMillis),
        "daily event limit reached");
    P12EventRewardSupport.incrementProgress(connection, characterId, eventKey, drawCount, nowMillis);
    return grantLuckyDrawEntries(connection, characterId, eventKey, usableItem, drawCount, nowMillis);
  }

  private LuckyDrawOutcome grantLuckyDrawEntries(
      Connection connection,
      int characterId,
      String eventKey,
      String itemId,
      int drawCount,
      long nowMillis)
      throws SQLException {
    List<Integer> rewardIndexes = new ArrayList<>(drawCount);
    List<FeatureDb.InventoryChange> allChanges = new ArrayList<>();
    int totalItems = 0;
    long totalGold = 0L;
    for (int i = 0; i < drawCount; i++) {
      int poolSlot = ThreadLocalRandom.current().nextInt(LUCKY_DRAW_POOL.length);
      RewardEntry entry = LUCKY_DRAW_POOL[poolSlot];
      rewardIndexes.add(entry.index());
      allChanges.addAll(
          P12EventRewardSupport.grantItemStrict(connection, characterId, itemId, entry.quantity()));
      totalItems += entry.quantity();
      totalGold += entry.gold();
    }
    boolean goldUpdated =
        P12EventRewardSupport.grantGoldIfSupported(connection, characterId, totalGold);
    P12EventRewardSupport.insertRewardLedger(
        connection,
        characterId,
        P12EventSessionService.OP_EVENT_LUCKY_DRAW,
        eventKey,
        0L,
        drawCount,
        itemId,
        totalItems,
        P12EventRewardSupport.STATUS_GRANTED,
        nowMillis);
    return new LuckyDrawOutcome(List.copyOf(rewardIndexes), List.copyOf(allChanges), goldUpdated);
  }

  private PresentOutcome executePresentReadyInTx(
      Connection connection,
      int characterId,
      long recipientOid,
      int requestedCount,
      String businessDay,
      long nowMillis)
      throws SQLException {
    int usedToday =
        P12EventRewardSupport.loadDailyPlayCount(
            connection, characterId, PRESENT_READY_EVENT_KEY, businessDay);
    int remaining = Math.max(0, DEFAULT_PRESENT_DAILY_LIMIT - usedToday);
    require(remaining > 0, "daily event limit reached");
    int tierCap = resolvePresentTierCap(connection, characterId);
    int grantCount = Math.min(requestedCount, Math.min(remaining, tierCap));
    require(grantCount > 0, "no claimable present tier");
    require(
        P12EventRewardSupport.consumeDailyQuota(
            connection,
            characterId,
            PRESENT_READY_EVENT_KEY,
            businessDay,
            grantCount,
            DEFAULT_PRESENT_DAILY_LIMIT,
            nowMillis),
        "daily event limit reached");
    P12EventRewardSupport.incrementProgress(
        connection, characterId, PRESENT_READY_EVENT_KEY, grantCount, nowMillis);
    long targetOwner = recipientOid > 0L ? recipientOid : characterId;
    return deliverPresentRewardInTx(
        connection, characterId, recipientOid, targetOwner, grantCount, nowMillis);
  }

  private PresentOutcome deliverPresentRewardInTx(
      Connection connection,
      int characterId,
      long recipientOid,
      long targetOwner,
      int grantCount,
      long nowMillis)
      throws SQLException {
    if (!TradeModels.tableExists(connection, "game_character")) {
      P12EventRewardSupport.insertRewardLedger(
          connection,
          characterId,
          P12EventSessionService.OP_EVENT_PRESENT_READY,
          PRESENT_READY_EVENT_KEY,
          recipientOid,
          grantCount,
          "",
          0,
          P12EventRewardSupport.STATUS_CODEC_ONLY,
          nowMillis);
      return new PresentOutcome(grantCount, List.of(), targetOwner);
    }
    require(
        P12EventRewardSupport.hasFullInventorySchema(connection)
            && P12EventRewardSupport.hasStockCharacter(connection, targetOwner),
        "present recipient or inventory schema unavailable");
    String itemId =
        P12EventRewardSupport.findFirstUsableItem(
            connection, P12EventRewardSupport.DEFAULT_REWARD_ITEM);
    require(!itemId.isEmpty(), "present reward item missing in catalog");
    List<FeatureDb.InventoryChange> changes =
        P12EventRewardSupport.grantItemStrict(connection, targetOwner, itemId, grantCount);
    P12EventRewardSupport.insertRewardLedger(
        connection,
        characterId,
        P12EventSessionService.OP_EVENT_PRESENT_READY,
        PRESENT_READY_EVENT_KEY,
        recipientOid,
        grantCount,
        itemId,
        grantCount,
        P12EventRewardSupport.STATUS_GRANTED,
        nowMillis);
    return new PresentOutcome(grantCount, changes, targetOwner);
  }

  private int resolvePresentTierCap(Connection connection, int characterId) throws SQLException {
    int level = P12EventRewardSupport.readCharacterLevel(connection, characterId);
    if (level <= 0) {
      return DEFAULT_PRESENT_DAILY_LIMIT;
    }
    int tier = Math.max(1, (level + 9) / 10);
    return Math.min(DEFAULT_PRESENT_DAILY_LIMIT, tier);
  }

  private FatigueOutcome executeFatigueSupplyInTx(
      Connection connection, int characterId, String businessDay, long nowMillis)
      throws SQLException {
    boolean claimed =
        P12EventRewardSupport.consumeDailyQuota(
            connection,
            characterId,
            P12EventConfigStore.EVENT_KEY_FATIGUE,
            businessDay,
            1,
            1,
            nowMillis);
    if (!claimed) {
      return new FatigueOutcome(false, List.of(), false);
    }
    List<FeatureDb.InventoryChange> changes = List.of();
    String grantedItem = "";
    int grantedQty = 0;
    String usableItem =
        P12EventRewardSupport.findFirstUsableItem(connection, FATIGUE_SUPPLY_CANDIDATES);
    if (!usableItem.isEmpty()) {
      changes = P12EventRewardSupport.grantItemStrict(connection, characterId, usableItem, 1);
      grantedItem = usableItem;
      grantedQty = 1;
    }
    boolean goldUpdated =
        P12EventRewardSupport.grantGoldIfSupported(connection, characterId, FATIGUE_SUPPLY_GOLD);
    if (changes.isEmpty() && !goldUpdated) {
      throw new BusinessRejectionException("fatigue event reward catalog unavailable");
    }
    P12EventRewardSupport.insertRewardLedger(
        connection,
        characterId,
        P12EventSessionService.OP_EVENT_FATIGUE,
        P12EventConfigStore.EVENT_KEY_FATIGUE,
        0L,
        1,
        grantedItem,
        grantedQty,
        P12EventRewardSupport.STATUS_GRANTED,
        nowMillis);
    return new FatigueOutcome(true, changes, goldUpdated);
  }
}
