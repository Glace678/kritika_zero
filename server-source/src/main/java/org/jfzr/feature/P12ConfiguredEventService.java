/* 【模块职责】接管校园签到 V1/V2(0xD634/0x8E56)、活动幸运抽(0x6008)、礼物准备(0x1E9B)配置驱动发奖及疲劳活动(0x0F7C)只读查询。
 * 【上游入口与下游输出】由 P12EventSessionService 活动分支委派，以 P12EventConfigStore 为唯一窗口真源并在单事务内复检后发奖。
 * 【线程模型与不变量】所有配置活动均 fail-closed 且事务内复检；0x0F7C 纯只读无写副作用；背包满或无合法配置时整单回滚。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更五条活动路由规则后运行 P12ConfiguredEventServiceRegression 与 P12AllWavesRegression。
 */

package org.jfzr.feature;

import static org.jfzr.social.community.SocialBody.require;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.P12EventConfigStore.LuckyDrawConfig;
import org.jfzr.feature.P12EventConfigStore.LuckyDrawPoolEntry;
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

  private static final int MAX_CLIENT_REQUEST_COUNT = 5;
  private static final int DEFAULT_LUCKY_DRAW_DAILY_LIMIT = 3;
  private static final int DEFAULT_PRESENT_DAILY_LIMIT = 3;

  private static final P12ConfiguredEventService DEFAULT_INSTANCE =
      new P12ConfiguredEventService(Clock.systemUTC());

  private final Clock clock;

  private record CostDeduction(
      List<P12StockSaveBridge.InventorySlotSync> removedSlots, boolean goldDeducted) {}

  private record SchoolOutcome(
      int attendCount, List<FeatureDb.InventoryChange> changes, boolean goldUpdated) {}

  private record LuckyDrawOutcome(
      List<Integer> rewardIndexes,
      List<FeatureDb.InventoryChange> changes,
      List<P12StockSaveBridge.InventorySlotSync> removedSlots,
      boolean goldUpdated) {}

  private record PresentOutcome(
      int receiveCount, List<FeatureDb.InventoryChange> changes, long targetOwner) {}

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
    long nowMillis = clock.millis();
    require(
        P12EventConfigStore.isEventActive(stateDao, configKey, nowMillis),
        "unregistered or inactive school attendance event");
    P12EventRewardSupport.ensureSchema(stateDao);
    String businessDay = DailyGrants.businessDay(clock.instant()).toString();
    SchoolOutcome outcome =
        stateDao.runAtomic(
            true,
            connection ->
                executeSchoolAttendanceInTx(
                    connection,
                    characterId,
                    session,
                    packet.opcode(),
                    eventId,
                    configKey,
                    businessDay,
                    nowMillis));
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
    long nowMillis = clock.millis();
    require(
        P12EventConfigStore.isEventActive(stateDao, configKey, nowMillis),
        "unregistered or inactive lucky draw event");
    require(
        P12EventConfigStore.hasValidLuckyDrawConfig(stateDao, configKey),
        "lucky draw cost or pool configuration missing");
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
    P12EventRewardBridge.markInventorySync(overrides, outcome.removedSlots());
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
        P12EventConfigStore.isEventActive(stateDao, PRESENT_READY_EVENT_KEY, nowMillis),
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
      P12WaveStateDao stateDao, int characterId, Packet packet, Map<String, Object> overrides) {
    new SocialBody(packet).done();
    long nowMillis = clock.millis();
    boolean active =
        P12EventConfigStore.isEventActive(
            stateDao, P12EventConfigStore.EVENT_KEY_FATIGUE, nowMillis);
    overrides.put("IsActive", active);
  }

  private SchoolOutcome executeSchoolAttendanceInTx(
      Connection connection,
      int characterId,
      Session session,
      int opcode,
      String eventId,
      String configKey,
      String businessDay,
      long nowMillis)
      throws SQLException {
    require(
        P12EventConfigStore.isEventActiveInTx(connection, configKey, nowMillis),
        "unregistered or inactive school attendance event");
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
        P12EventRewardSupport.grantGoldStrict(connection, characterId, goldReward);
    if (!changes.isEmpty() || goldUpdated) {
      P12EventRewardSupport.insertRewardLedger(
          connection,
          characterId,
          opcode,
          configKey,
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
        P12EventConfigStore.isEventActiveInTx(connection, eventKey, nowMillis),
        "unregistered or inactive lucky draw event");
    LuckyDrawConfig config = P12EventConfigStore.loadLuckyDrawConfigInTx(connection, eventKey);
    require(config != null, "lucky draw cost or pool configuration missing");
    require(
        P12EventRewardSupport.hasFullInventorySchema(connection)
            && P12EventRewardSupport.hasStockCharacter(connection, characterId),
        "lucky draw reward inventory unavailable");
    validateLuckyDrawCatalogInTx(connection, config);
    int usedToday =
        P12EventRewardSupport.loadDailyPlayCount(connection, characterId, eventKey, businessDay);
    int remaining = Math.max(0, DEFAULT_LUCKY_DRAW_DAILY_LIMIT - usedToday);
    require(remaining > 0, "daily event limit reached");
    require(requestedCount <= remaining, "daily event limit exceeded");
    CostDeduction costDeduction =
        deductLuckyDrawCostInTx(connection, characterId, config, requestedCount);
    require(
        P12EventRewardSupport.consumeDailyQuota(
            connection,
            characterId,
            eventKey,
            businessDay,
            requestedCount,
            DEFAULT_LUCKY_DRAW_DAILY_LIMIT,
            nowMillis),
        "daily event limit reached");
    P12EventRewardSupport.incrementProgress(
        connection, characterId, eventKey, requestedCount, nowMillis);
    return grantLuckyDrawEntries(
        connection, characterId, eventKey, config, requestedCount, costDeduction, nowMillis);
  }

  private void validateLuckyDrawCatalogInTx(Connection connection, LuckyDrawConfig config)
      throws SQLException {
    if (!config.costItemId().isEmpty()) {
      P12EventRewardBridge.requireUsableItemInTx(connection, config.costItemId());
    }
    for (LuckyDrawPoolEntry entry : config.pool()) {
      P12EventRewardBridge.requireUsableItemInTx(connection, entry.itemId());
    }
  }

  private CostDeduction deductLuckyDrawCostInTx(
      Connection connection, int characterId, LuckyDrawConfig config, int drawCount)
      throws SQLException {
    int totalItemQty;
    long totalGoldCost;
    try {
      totalItemQty = Math.multiplyExact(config.costItemQty(), drawCount);
      totalGoldCost = Math.multiplyExact(config.costGold(), (long) drawCount);
    } catch (ArithmeticException overflow) {
      throw new BusinessRejectionException("lucky draw cost overflow");
    }
    List<P12StockSaveBridge.InventorySlotSync> removedSlots = List.of();
    if (!config.costItemId().isEmpty() && totalItemQty > 0) {
      removedSlots =
          P12EventRewardSupport.consumeItemStrict(
              connection, characterId, config.costItemId(), totalItemQty);
    }
    boolean goldDeducted = false;
    if (totalGoldCost > 0L) {
      goldDeducted = P12EventRewardSupport.deductGoldStrict(connection, characterId, totalGoldCost);
    }
    require(!removedSlots.isEmpty() || goldDeducted, "lucky draw requires positive cost deduction");
    return new CostDeduction(removedSlots, goldDeducted);
  }

  private LuckyDrawOutcome grantLuckyDrawEntries(
      Connection connection,
      int characterId,
      String eventKey,
      LuckyDrawConfig config,
      int drawCount,
      CostDeduction costDeduction,
      long nowMillis)
      throws SQLException {
    long totalWeight = config.totalWeight();
    require(totalWeight > 0L, "lucky draw pool weight invalid");
    List<Integer> rewardIndexes = new ArrayList<>(drawCount);
    List<FeatureDb.InventoryChange> allChanges = new ArrayList<>();
    Map<String, int[]> ledgerByItem = new LinkedHashMap<>();
    long totalGold = 0L;
    for (int i = 0; i < drawCount; i++) {
      LuckyDrawPoolEntry entry = config.pickWeighted(ThreadLocalRandom.current().nextLong(totalWeight));
      rewardIndexes.add(entry.slotIndex());
      allChanges.addAll(
          P12EventRewardSupport.grantItemStrict(
              connection, characterId, entry.itemId(), entry.quantity()));
      int[] counts = ledgerByItem.computeIfAbsent(entry.itemId(), unused -> new int[2]);
      counts[0] += 1;
      counts[1] += entry.quantity();
      totalGold = Math.addExact(totalGold, entry.gold());
    }
    boolean rewardGoldUpdated =
        P12EventRewardBridge.grantGoldStrictInTx(connection, characterId, totalGold);
    writeLuckyDrawLedgerRows(connection, characterId, eventKey, ledgerByItem, nowMillis);
    boolean goldUpdated = costDeduction.goldDeducted() || rewardGoldUpdated;
    return new LuckyDrawOutcome(
        List.copyOf(rewardIndexes),
        List.copyOf(allChanges),
        costDeduction.removedSlots(),
        goldUpdated);
  }

  private void writeLuckyDrawLedgerRows(
      Connection connection,
      int characterId,
      String eventKey,
      Map<String, int[]> ledgerByItem,
      long nowMillis)
      throws SQLException {
    for (Map.Entry<String, int[]> itemRow : ledgerByItem.entrySet()) {
      int[] counts = itemRow.getValue();
      P12EventRewardSupport.insertRewardLedger(
          connection,
          characterId,
          P12EventSessionService.OP_EVENT_LUCKY_DRAW,
          eventKey,
          0L,
          counts[0],
          itemRow.getKey(),
          counts[1],
          P12EventRewardSupport.STATUS_GRANTED,
          nowMillis);
    }
  }

  private PresentOutcome executePresentReadyInTx(
      Connection connection,
      int characterId,
      long recipientOid,
      int requestedCount,
      String businessDay,
      long nowMillis)
      throws SQLException {
    require(
        P12EventConfigStore.isEventActiveInTx(connection, PRESENT_READY_EVENT_KEY, nowMillis),
        "present ready event inactive");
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
    String itemId = P12EventRewardSupport.DEFAULT_REWARD_ITEM;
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
}
