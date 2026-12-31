/* 【模块职责】承载 LuckyNumbersSystem 8 条协议的单一权威状态机、活动窗口与日限次、双轨扣费、4 槽锁词条、满包发邮与原生回包编码。
 * 【上游入口与下游输出】由 ContractAndLuckyService.handlePacket / handleLuckyOp / handleWave2Lucky 统一委派；读写 p12_lucky_*、e2_lucky_*、RewardInventory 与 MailService。
 * 【线程模型与不变量】所有写操作在单写事务(WriteTxn)内原子提交；未配置 fail-closed、满包无邮箱表或余额不足时整单回滚零扣费。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变动奖励池、锁词条或协议布局后运行 P12LuckyWave2E2ERegression、P12LuckyNumbersC11Regression、LoopG11LuckyClosureRegression 与 ContractAndLuckyGuardRegression。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.feature.ContractAndLuckyService.LuckyRankRow;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

final class ContractLuckyEngine {
  static final int LUCKY_RANK_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::LuckyNumbersRankInfo");
  static final int LUCKY_LANTERN_RANK_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::LuckyLanternRankInfo");
  static final int LUCKY_HISTORY_TYPE16 = OpcodeHash.hash16("Apple::LuckyNumbersHistoryInfo");
  static final int LUCKY_LANTERN_RESULT_TYPE16 = OpcodeHash.hash16("Apple::LuckyLanternDrawResult");

  private static final int AFFIX_SLOT_COUNT = ContractAndLuckyService.AFFIX_SLOT_COUNT;
  private static final int AFFIX_ALL_MASK = (1 << AFFIX_SLOT_COUNT) - 1;
  private static final int MAX_SCORE_HEADROOM = Integer.MAX_VALUE - 200;
  private static final int MAX_HISTORY_ENTRIES = 20;
  private static final String LUCKY_LEDGER_SINK = "sink:lucky";
  private static final String QUOTA_DRAW = "lucky_numbers:draw";
  private static final String QUOTA_LANTERN = "lucky_numbers:lantern";
  private static final String QUOTA_REROLL = "lucky_numbers:reroll";
  private static final AtomicLong LUCKY_LEDGER_SEQ = new AtomicLong();
  private static final SecureRandom LUCKY_RNG = new SecureRandom();

  private record LuckyConfig(
      int roundId,
      long minNumber,
      long maxNumber,
      long drawCostGold,
      long fixCostGold,
      int dailyLimit,
      boolean tokenOnly) {}

  private record LuckyActionCfg(
      boolean explicit,
      String tokenItemId,
      int tokenCost,
      String rewardItemId,
      int rewardQty,
      long rewardGold) {}

  private record RewardSpec(String itemId, int quantity, int tierCode, long rewardGold) {}

  private record PaymentResult(boolean goldCharged, List<InventorySlotSync> removedSlots) {}

  private record ItemMeta(long rowId, String grade, int tabValue) {}

  private record AffixState(
      int roundId,
      int[] slots,
      int lockMask,
      int rerollCount,
      int rewardRerollCount,
      boolean receiveBothJackpot,
      boolean receiveStageJackpot,
      boolean receiveLevelJackpot,
      int expiredRoundId,
      long updatedAt) {}

  private ContractLuckyEngine() {}

  static boolean isLuckyOpcode(int opcode) {
    return opcode == ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER
        || opcode == ContractAndLuckyService.OP_LUCKY_DRAW
        || opcode == ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN
        || opcode == ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED
        || opcode == ContractAndLuckyService.OP_LUCKY_RANK_INFO
        || opcode == ContractAndLuckyService.OP_LUCKY_FIX_AFFIX
        || opcode == ContractAndLuckyService.OP_LUCKY_LANTERN_RANK
        || opcode == ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX;
  }

  static ActionResult handleWave2Packet(Database db, long characterId, Packet packet, long nowEpoch)
      throws SQLException {
    if (characterId <= 0L) {
      return new ActionResult(false, "invalid_character", Map.of("Result", 1));
    }
    int opcode = packet.opcode();
    int charId = (int) characterId;
    long nowMillis = toEpochMillis(nowEpoch);
    if (opcode == ContractAndLuckyService.OP_LUCKY_RANK_INFO
        || opcode == ContractAndLuckyService.OP_LUCKY_LANTERN_RANK) {
      return handleRankQuery(db, charId, opcode == ContractAndLuckyService.OP_LUCKY_LANTERN_RANK, nowMillis);
    }
    if (opcode == ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED) {
      return handleEventExpired(db, charId, nowEpoch, nowMillis);
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ContractAndLuckySchema.ensure(conn);
      boolean hasWindow = hasEventConfigRowInTx(conn, ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS);
      if (hasWindow
          && !P12EventConfigStore.isEventActiveInTx(
              conn, ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS, nowMillis)) {
        return new ActionResult(false, "event_expired", Map.of("Result", 1, "EventActive", false));
      }
      LuckyConfig cfg = resolveLuckyConfig(conn, hasWindow);
      if (cfg == null) {
        return rejectedResult("unconfigured");
      }
      if (isEventExpiredInTx(conn, charId, cfg.roundId())) {
        return new ActionResult(false, "event_expired", Map.of("Result", 1, "EventActive", false));
      }
      ensureLuckyStateRow(conn, charId, nowEpoch);
      ActionResult result = dispatchWriteInTx(conn, charId, cfg, opcode, packet, nowEpoch, nowMillis);
      if (result.accepted()) {
        tx.commit();
      }
      return result;
    } catch (BusinessRejectionException rejected) {
      return rejectedResult(rejected.getMessage());
    }
  }

  private static ActionResult dispatchWriteInTx(
      Connection conn,
      int charId,
      LuckyConfig cfg,
      int opcode,
      Packet packet,
      long nowEpoch,
      long nowMillis)
      throws SQLException {
    if (opcode == ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER) {
      return new ActionResult(true, "ok", applyChangeNumberInTx(conn, charId, cfg, packet, nowEpoch));
    }
    if (opcode == ContractAndLuckyService.OP_LUCKY_DRAW
        || opcode == ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN) {
      return new ActionResult(true, "ok", applyDrawInTx(conn, charId, cfg, opcode, nowEpoch, nowMillis));
    }
    return applyAffixUpdateInTx(conn, charId, cfg, opcode, packet, nowEpoch, nowMillis);
  }

  static List<P12EconomyService.LuckyRankEntry> loadLeaderboard(Database db, boolean lantern, int limit)
      throws SQLException {
    if (db == null || limit <= 0) {
      return List.of();
    }
    try (Connection conn = db.open()) {
      LuckyConfig cfg = loadActiveLuckyConfig(conn);
      if (cfg == null) {
        return List.of();
      }
      return loadLeaderboardInTx(conn, cfg.roundId(), lantern, limit);
    }
  }

  private static ActionResult handleRankQuery(
      Database db, int characterId, boolean lantern, long nowMillis) throws SQLException {
    try (Connection conn = db.open()) {
      boolean hasWindow = hasEventConfigRowInTx(conn, ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS);
      boolean windowOpen = !hasWindow
          || P12EventConfigStore.isEventActiveInTx(
              conn, ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS, nowMillis);
      LuckyConfig cfg = windowOpen ? resolveLuckyConfig(conn, hasWindow) : null;
      boolean active = windowOpen && cfg != null && !isEventExpiredInTx(conn, characterId, cfg.roundId());
      List<P12EconomyService.LuckyRankEntry> ranks =
          active ? loadLeaderboardInTx(conn, cfg.roundId(), lantern, 20) : List.of();
      List<LuckyRankRow> rows = ContractAndLuckyService.queryLeaderboardInTx(conn, lantern, 20);
      Map<String, Object> fields = new LinkedHashMap<>();
      fields.put("Result", 0);
      fields.put("SyncUI", active);
      fields.put("_luckyRankCount", ranks.size());
      fields.put("_luckyRankEntries", ranks);
      fields.put("Rows", rows);
      fields.put("Count", rows.size());
      fields.put(
          lantern ? "LuckyLanternRanks" : "LuckyNumbersRanks",
          encodeLuckyRankPayload(ranks, lantern));
      return new ActionResult(true, active ? "rank" : "unconfigured", fields);
    }
  }

  private static ActionResult handleEventExpired(
      Database db, int characterId, long nowEpoch, long nowMillis) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      LuckyConfig cfg = loadActiveLuckyConfig(conn);
      if (cfg == null) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("EventActive", false);
        fields.put("ExpiredRoundId", 0);
        return new ActionResult(true, "expired", fields);
      }
      ContractAndLuckySchema.ensure(conn);
      ensureLuckyStateRow(conn, characterId, nowEpoch);
      boolean hasWindow = hasEventConfigRowInTx(conn, ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS);
      boolean windowOpen = !hasWindow
          || P12EventConfigStore.isEventActiveInTx(
              conn, ContractAndLuckyService.EVENT_KEY_LUCKY_NUMBERS, nowMillis);
      cfg = windowOpen ? resolveLuckyConfig(conn, hasWindow) : cfg;
      int expiredRound = cfg != null ? cfg.roundId() : -1;
      int currentActive = readInt(conn, "SELECT event_active FROM e2_lucky_state WHERE character_id=?", characterId);
      int prevExpiredRound = readInt(
          conn, "SELECT expired_round_id FROM e2_lucky_affix_state WHERE character_id=?", characterId);
      if (currentActive == 0 && prevExpiredRound == expiredRound) {
        return new ActionResult(
            true,
            "already_expired",
            Map.of("Result", 0, "EventActive", false, "ExpiredRoundId", expiredRound));
      }
      ContractAndLuckyService.exec(
          conn,
          "UPDATE e2_lucky_state SET event_active=0, updated_at=? WHERE character_id=?",
          nowEpoch,
          characterId);
      ContractAndLuckyService.exec(
          conn,
          "INSERT INTO e2_lucky_affix_state(character_id, round_id, expired_round_id, updated_at)"
              + " VALUES(?, ?, ?, ?) ON CONFLICT(character_id) DO UPDATE SET"
              + " expired_round_id=excluded.expired_round_id, updated_at=excluded.updated_at",
          characterId,
          Math.max(0, expiredRound),
          expiredRound,
          nowEpoch);
      tx.commit();
      Map<String, Object> fields = new LinkedHashMap<>();
      fields.put("Result", 0);
      fields.put("EventActive", false);
      fields.put("ExpiredRoundId", expiredRound);
      return new ActionResult(true, "expired", fields);
    }
  }

  private static Map<String, Object> applyChangeNumberInTx(
      Connection conn, int characterId, LuckyConfig cfg, Packet packet, long nowEpoch)
      throws SQLException {
    if (packet.bodyLength() < 4) {
      throw new BusinessRejectionException("Missing lucky number");
    }
    long number = new PacketReader(packet.body()).u32();
    if (number < cfg.minNumber() || number > cfg.maxNumber()) {
      throw new BusinessRejectionException("Lucky number out of range");
    }
    insertLuckyRowInTx(conn, characterId, cfg.roundId(), Long.toString(number));
    int mirrorNumber = (int) Math.max(1L, Math.min(99L, number));
    ContractAndLuckyService.exec(
        conn,
        "UPDATE e2_lucky_state SET lucky_number=?, event_active=1, updated_at=? WHERE character_id=?",
        mirrorNumber,
        nowEpoch,
        characterId);
    List<P12EconomyService.LuckyRankEntry> ranks = loadLeaderboardInTx(conn, cfg.roundId(), false, 20);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Result", 0);
    out.put("Number", number);
    out.put("LuckyNumbersRanks", encodeLuckyRankPayload(ranks, false));
    return out;
  }

  private static Map<String, Object> applyDrawInTx(
      Connection conn, int characterId, LuckyConfig cfg, int opcode, long nowEpoch, long nowMillis)
      throws SQLException {
    boolean lantern = opcode == ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN;
    int currentScore = readInt(
        conn,
        lantern
            ? "SELECT lantern_score FROM e2_lucky_state WHERE character_id=?"
            : "SELECT score FROM e2_lucky_state WHERE character_id=?",
        characterId);
    if (currentScore > MAX_SCORE_HEADROOM) {
      throw new BusinessRejectionException("score_overflow");
    }
    String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
    String quotaKey = lantern ? QUOTA_LANTERN : QUOTA_DRAW;
    int dailyLimit = resolveDailyLimit(cfg, lantern);
    if (!P12EventRewardSupport.consumeDailyQuota(
        conn, characterId, quotaKey, businessDay, 1, dailyLimit, nowMillis)) {
      throw new BusinessRejectionException("draw_limit_reached");
    }
    String actionKey = lantern ? "LANTERN" : "DRAW";
    LuckyActionCfg actionCfg = loadActionConfigInTx(conn, actionKey);
    PaymentResult payment = chargeActionInTx(conn, characterId, cfg, opcode, actionKey, actionCfg);

    long span = Math.max(1L, cfg.maxNumber() - cfg.minNumber() + 1L);
    long drawn = cfg.minNumber() + Math.floorMod(LUCKY_RNG.nextLong(), span);
    insertLuckyRowInTx(conn, characterId, cfg.roundId(), (lantern ? "LANTERN:" : "DRAW:") + drawn);
    int myLuckyNumber = readInt(conn, "SELECT lucky_number FROM e2_lucky_state WHERE character_id=?", characterId);
    int tier = computeDrawTier(cfg, lantern, drawn, myLuckyNumber);
    int gain = (int) Math.min(MAX_SCORE_HEADROOM - currentScore + 200L, Math.max(1L, drawn));
    String stateSql = lantern
        ? "UPDATE e2_lucky_state SET lantern_draws=lantern_draws+1, lantern_score=lantern_score+?,"
            + " event_active=1, updated_at=? WHERE character_id=?"
        : "UPDATE e2_lucky_state SET draw_count=draw_count+1, score=score+?,"
            + " event_active=1, updated_at=? WHERE character_id=?";
    ContractAndLuckyService.exec(conn, stateSql, gain, nowEpoch, characterId);

    int[] lanternCounts = lantern
        ? incrementLanternCountsInTx(conn, characterId, tier - 1, nowEpoch)
        : new int[4];
    RewardSpec reward = resolveDrawRewardSpec(conn, cfg, opcode, drawn, myLuckyNumber, tier, actionCfg);
    ContractAndLuckyService.exec(
        conn,
        "INSERT INTO e2_lucky_history(character_id, kind, drawn_number, success_tier,"
            + " reward_item_id, reward_qty, reward_gold, created_at) VALUES(?,?,?,?,?,?,?,?)",
        characterId,
        actionKey,
        drawn,
        tier,
        reward.itemId(),
        reward.quantity(),
        reward.rewardGold(),
        nowEpoch);

    List<FeatureDb.InventoryChange> granted =
        grantLuckyRewardInTx(conn, characterId, cfg.roundId(), opcode, drawn, reward, nowEpoch);
    boolean rewardGoldGranted =
        reward.rewardGold() > 0L
            && P12EventRewardSupport.grantGoldStrict(conn, characterId, reward.rewardGold());
    if (rewardGoldGranted) {
      long goldAfter = readLong(conn, "SELECT gold FROM game_character WHERE id=?", characterId);
      recordLuckyGoldGrantInTx(conn, characterId, opcode, cfg.roundId(), drawn, reward.rewardGold(), goldAfter);
    }

    return buildDrawReplyInTx(
        conn, characterId, cfg, lantern, drawn, gain, lanternCounts, reward,
        payment, granted, rewardGoldGranted);
  }

  private static Map<String, Object> buildDrawReplyInTx(
      Connection conn,
      int characterId,
      LuckyConfig cfg,
      boolean lantern,
      long drawn,
      int gain,
      int[] lanternCounts,
      RewardSpec reward,
      PaymentResult payment,
      List<FeatureDb.InventoryChange> granted,
      boolean rewardGoldGranted)
      throws SQLException {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Result", 0);
    out.put("Number", drawn);
    out.put("DrawnNumber", (int) drawn);
    out.put("Gain", gain);
    out.put("RewardItemId", reward.itemId());
    out.put("RewardQuantity", reward.quantity());
    if (payment.goldCharged() || rewardGoldGranted) {
      P12EventRewardBridge.markGoldSync(out);
    }
    P12EventRewardBridge.markInventorySync(out, payment.removedSlots());
    if (!granted.isEmpty()) {
      out.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, granted);
    }
    List<P12EconomyService.LuckyRankEntry> ranks = loadLeaderboardInTx(conn, cfg.roundId(), lantern, 20);
    if (!lantern) {
      int drawCount = readInt(conn, "SELECT draw_count FROM e2_lucky_state WHERE character_id=?", characterId);
      int score = readInt(conn, "SELECT score FROM e2_lucky_state WHERE character_id=?", characterId);
      out.put("Score", score);
      out.put("LuckyCount", (long) drawCount);
      out.put("Numbers", encodeU32Array(List.of(drawn)));
      out.put("LuckyNumbersHistroys", encodeHistoryPayloadInTx(conn, characterId, "DRAW", LUCKY_HISTORY_TYPE16));
      out.put("LuckyNumbersRanks", encodeLuckyRankPayload(ranks, false));
    } else {
      int lanternCount = readInt(conn, "SELECT lantern_draws FROM e2_lucky_state WHERE character_id=?", characterId);
      int score = readInt(conn, "SELECT lantern_score FROM e2_lucky_state WHERE character_id=?", characterId);
      out.put("Score", score);
      out.put("LuckyCount", (long) lanternCount);
      out.put("SuccessCounts", encodeU32Array(lanternCounts));
      out.put("DrawResults", encodeHistoryPayloadInTx(conn, characterId, "LANTERN", LUCKY_LANTERN_RESULT_TYPE16));
      out.put("Ranks", encodeLuckyRankPayload(ranks, true));
    }
    return out;
  }

  private static ActionResult applyAffixUpdateInTx(
      Connection conn,
      int characterId,
      LuckyConfig cfg,
      int opcode,
      Packet packet,
      long nowEpoch,
      long nowMillis)
      throws SQLException {
    boolean isFix = opcode == ContractAndLuckyService.OP_LUCKY_FIX_AFFIX;
    AffixState prev = loadAffixStateInTx(conn, characterId, cfg.roundId());
    int[] slots = prev.slots().clone();
    int lockMask = prev.lockMask();
    int rerolls = prev.rerollCount();
    int rewardRerolls = prev.rewardRerollCount();
    boolean recvBoth = prev.receiveBothJackpot();
    boolean recvStage = prev.receiveStageJackpot();
    boolean recvLevel = prev.receiveLevelJackpot();
    int rerollType = 1;
    PaymentResult payment = new PaymentResult(false, List.of());
    List<FeatureDb.InventoryChange> granted = List.of();
    RewardSpec reward = null;

    if (isFix) {
      int nextMask = parseFixMask(packet);
      if (nextMask != 0 && nextMask == lockMask) {
        return new ActionResult(
            false,
            "affix_already_fixed",
            Map.of("Result", 1, "IsFixed", true, "AffixSeed", slots[0]));
      }
      if (nextMask != 0) {
        LuckyActionCfg actionCfg = loadActionConfigInTx(conn, "FIX_AFFIX");
        payment = chargeActionInTx(conn, characterId, cfg, opcode, "FIX_AFFIX", actionCfg);
        P12EntitlementTransactions.incrementProgressionInTx(conn, characterId, "lucky_affix_lock_count", 1);
      }
      lockMask = nextMask;
    } else {
      if ((lockMask & AFFIX_ALL_MASK) == AFFIX_ALL_MASK) {
        return new ActionResult(false, "all_slots_locked", Map.of("Result", 1));
      }
      String businessDay = DailyGrants.businessDay(Instant.ofEpochMilli(nowMillis)).toString();
      int dailyLimit = resolveDailyLimit(cfg, false);
      if (!P12EventRewardSupport.consumeDailyQuota(
          conn, characterId, QUOTA_REROLL, businessDay, 1, dailyLimit, nowMillis)) {
        throw new BusinessRejectionException("draw_limit_reached");
      }
      if (packet.bodyLength() >= 4) {
        rerollType = Math.max(1, (int) new PacketReader(packet.body()).u32());
      }
      LuckyActionCfg actionCfg = loadActionConfigInTx(conn, "REROLL_AFFIX");
      payment = chargeActionInTx(conn, characterId, cfg, opcode, "REROLL_AFFIX", actionCfg);
      P12EntitlementTransactions.incrementProgressionInTx(conn, characterId, "lucky_reroll_count", 1);
      rerolls = prev.rerollCount() + 1;
      slots = rerollUnlockedSlots(characterId, slots, lockMask, rerolls, rerollType);
      boolean[] hits = evaluateAffixJackpots(slots);
      recvStage = recvStage || hits[0];
      recvLevel = recvLevel || hits[1];
      recvBoth = recvBoth || hits[2];
      rewardRerolls = prev.rewardRerollCount() + 1;
      reward = resolveRerollRewardSpec(conn, cfg, hits[2], slots[0], actionCfg);
      if (reward != null && !reward.itemId().isBlank() && reward.quantity() > 0) {
        granted = grantLuckyRewardInTx(conn, characterId, cfg.roundId(), opcode, rerolls, reward, nowEpoch);
      }
    }

    saveAffixStateInTx(
        conn, characterId, cfg.roundId(), slots, lockMask, rerolls, rewardRerolls,
        recvBoth, recvStage, recvLevel, nowEpoch, nowMillis);
    Map<String, Object> out = buildAffixReply(
        !isFix, rerollType, slots, lockMask, rerolls, rewardRerolls,
        recvBoth, recvStage, recvLevel, nowMillis, payment, reward, granted);
    return new ActionResult(true, "ok", out);
  }

  private static int parseFixMask(Packet packet) {
    if (packet.bodyLength() == 0) {
      return 1;
    }
    if (packet.bodyLength() < 4) {
      throw new BusinessRejectionException("invalid_affix_mask");
    }
    long raw = new PacketReader(packet.body()).u32();
    if (raw > AFFIX_ALL_MASK) {
      throw new BusinessRejectionException("invalid_affix_mask");
    }
    return (int) raw;
  }

  private static boolean[] evaluateAffixJackpots(int[] slots) {
    int highTier = 0;
    boolean hasPair = false;
    for (int i = 0; i < slots.length; i++) {
      if ((slots[i] - 1001) % 10 >= 8) {
        highTier++;
      }
      for (int j = i + 1; j < slots.length; j++) {
        if (slots[i] == slots[j]) {
          hasPair = true;
        }
      }
    }
    boolean stageHit = highTier >= 3;
    boolean levelHit = hasPair && highTier >= 2;
    return new boolean[] {stageHit, levelHit, stageHit && levelHit};
  }

  private static void saveAffixStateInTx(
      Connection conn,
      int characterId,
      int roundId,
      int[] slots,
      int lockMask,
      int rerolls,
      int rewardRerolls,
      boolean recvBoth,
      boolean recvStage,
      boolean recvLevel,
      long nowEpoch,
      long nowMillis)
      throws SQLException {
    boolean isFixed = lockMask != 0;
    int jackpotFlags = (recvBoth ? 1 : 0) | (recvStage ? 2 : 0) | (recvLevel ? 4 : 0);
    String slotsCsv = joinInts(slots);
    ContractAndLuckyService.exec(
        conn,
        "INSERT INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at)"
            + " VALUES(?, 'affix_board_fixed', ?, ?, ?) ON CONFLICT(character_id, state_key) DO UPDATE SET"
            + " state_value=excluded.state_value, level_value=excluded.level_value, updated_at=excluded.updated_at",
        characterId,
        Boolean.toString(isFixed),
        isFixed ? 1 : 0,
        nowMillis);
    ContractAndLuckyService.exec(
        conn,
        "UPDATE e2_lucky_state SET affix_fixed=?, affix_lock_mask=?, affix_slots=?, affix_seed=?,"
            + " reroll_count=?, reward_reroll_count=?, jackpot_flags=?, event_active=1, updated_at=?"
            + " WHERE character_id=?",
        isFixed ? 1 : 0,
        lockMask,
        slotsCsv,
        slots[0],
        rerolls,
        rewardRerolls,
        jackpotFlags,
        nowEpoch,
        characterId);
    ContractAndLuckyService.exec(
        conn,
        "INSERT INTO e2_lucky_affix_state(character_id, round_id, is_fixed, affix_seed, affix_slots,"
            + " affix_lock_mask, reroll_count, reward_reroll_count, receive_both_jackpot,"
            + " receive_stage_jackpot, receive_level_jackpot, expired_round_id, updated_at)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,0,?)"
            + " ON CONFLICT(character_id) DO UPDATE SET round_id=excluded.round_id, is_fixed=excluded.is_fixed,"
            + " affix_seed=excluded.affix_seed, affix_slots=excluded.affix_slots,"
            + " affix_lock_mask=excluded.affix_lock_mask, reroll_count=excluded.reroll_count,"
            + " reward_reroll_count=excluded.reward_reroll_count,"
            + " receive_both_jackpot=excluded.receive_both_jackpot,"
            + " receive_stage_jackpot=excluded.receive_stage_jackpot,"
            + " receive_level_jackpot=excluded.receive_level_jackpot, updated_at=excluded.updated_at",
        characterId,
        roundId,
        isFixed ? 1 : 0,
        slots[0],
        slotsCsv,
        lockMask,
        rerolls,
        rewardRerolls,
        recvBoth ? 1 : 0,
        recvStage ? 1 : 0,
        recvLevel ? 1 : 0,
        nowEpoch);
  }

  private static Map<String, Object> buildAffixReply(
      boolean reroll,
      int rerollType,
      int[] slots,
      int lockMask,
      int rerolls,
      int rewardRerolls,
      boolean recvBoth,
      boolean recvStage,
      boolean recvLevel,
      long nowMillis,
      PaymentResult payment,
      RewardSpec reward,
      List<FeatureDb.InventoryChange> granted) {
    boolean isFixed = lockMask != 0;
    Map<String, Object> boardInfo = new LinkedHashMap<>();
    boardInfo.put("IsFixed", isFixed);
    boardInfo.put("RerollCount", rerolls);
    boardInfo.put("RewardRerollCount", rewardRerolls);
    boardInfo.put("LockMask", lockMask);

    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Result", 0);
    out.put("BoardInfo", boardInfo);
    out.put("IsFixed", isFixed);
    out.put("IsReceiveBothJackpot", recvBoth);
    out.put("IsReceiveStageJackpot", recvStage);
    out.put("IsReceiveLevelJackpot", recvLevel);
    out.put("RerollCount", (long) rerolls);
    out.put("RewardRerollCount", (long) rewardRerolls);
    out.put("UpdateTime", nowMillis * 1000L);
    out.put("Type", (long) rerollType);
    out.put("AffixLockMask", lockMask);
    out.put("AffixSeed", slots[0]);
    out.put("AffixSlots", List.of(slots[0], slots[1], slots[2], slots[3]));
    if (payment.goldCharged()) {
      P12EventRewardBridge.markGoldSync(out);
    }
    P12EventRewardBridge.markInventorySync(out, payment.removedSlots());
    if (reroll) {
      out.put("BoardData", encodeAffixBoardMap(slots, lockMask));
      Map<Long, Long> rewardMap = reward != null && reward.quantity() > 0
          ? Map.of((long) Math.max(1, reward.tierCode()), (long) reward.quantity())
          : Map.of(1L, (long) Math.max(1, rerolls));
      out.put("RewardData", encodeU32Map(rewardMap));
      if (reward != null) {
        out.put("RewardItemId", reward.itemId());
        out.put("RewardQuantity", reward.quantity());
      }
      if (!granted.isEmpty()) {
        out.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, granted);
      }
    }
    return out;
  }

  private static PaymentResult chargeActionInTx(
      Connection conn,
      int characterId,
      LuckyConfig cfg,
      int opcode,
      String actionKey,
      LuckyActionCfg actionCfg)
      throws SQLException {
    boolean isFix = opcode == ContractAndLuckyService.OP_LUCKY_FIX_AFFIX;
    if (actionCfg.explicit() || cfg.tokenOnly() || (cfg.drawCostGold() <= 0L && (!isFix || cfg.fixCostGold() <= 0L))) {
      return consumeTokenOrRejectInTx(conn, characterId, actionCfg);
    }
    if (isFix && cfg.fixCostGold() == 0L && hasEnoughTokensInTx(conn, characterId, actionCfg)) {
      return consumeTokenOrRejectInTx(conn, characterId, actionCfg);
    }
    if (!TradeModels.tableExists(conn, "game_character")) {
      throw new BusinessRejectionException("Character table unavailable");
    }
    long goldCost = isFix
        ? (cfg.fixCostGold() > 0L ? cfg.fixCostGold() : cfg.drawCostGold())
        : cfg.drawCostGold();
    String offerKey = switch (actionKey) {
      case "FIX_AFFIX" -> "lucky_fix_affix";
      case "REROLL_AFFIX" -> "lucky_reroll";
      default -> "lucky_draw";
    };
    var fee = new P12EntitlementTransactions.EntitlementOffer(offerKey, goldCost, false);
    long goldAfter = P12EntitlementTransactions.deductCurrency(conn, 0L, characterId, fee);
    int seq = P12EntitlementTransactions.incrementProgressionInTx(conn, characterId, "lucky_draw_count", 1);
    String ledgerAction = switch (actionKey) {
      case "FIX_AFFIX" -> "fix";
      case "REROLL_AFFIX" -> "reroll";
      default -> "draw";
    };
    recordLuckyGoldConsumeInTx(conn, characterId, opcode, cfg.roundId(), ledgerAction, seq, goldCost, goldAfter);
    return new PaymentResult(true, List.of());
  }

  private static boolean hasEnoughTokensInTx(Connection conn, int characterId, LuckyActionCfg cfg)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      return false;
    }
    try {
      return RewardInventory.count(conn, characterId, cfg.tokenItemId()) >= cfg.tokenCost();
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("Lucky token check failed: " + cfg.tokenItemId(), failure);
    }
  }

  private static PaymentResult consumeTokenOrRejectInTx(
      Connection conn, int characterId, LuckyActionCfg cfg) throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      throw new BusinessRejectionException("insufficient_token");
    }
    try {
      if (RewardInventory.count(conn, characterId, cfg.tokenItemId()) < cfg.tokenCost()) {
        throw new BusinessRejectionException("insufficient_token");
      }
      List<RewardInventory.Removed> removed =
          RewardInventory.remove(conn, characterId, cfg.tokenItemId(), cfg.tokenCost());
      return new PaymentResult(false, P12EventRewardBridge.toRemovedSlots(removed));
    } catch (BusinessRejectionException rejected) {
      throw rejected;
    } catch (IllegalArgumentException missing) {
      throw new BusinessRejectionException("insufficient_token");
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("Lucky token consumption failed: " + cfg.tokenItemId(), failure);
    }
  }

  private static RewardSpec resolveDrawRewardSpec(
      Connection conn,
      LuckyConfig cfg,
      int opcode,
      long drawn,
      int myLuckyNumber,
      int tier,
      LuckyActionCfg actionCfg)
      throws SQLException {
    if (actionCfg.explicit() || cfg.tokenOnly()) {
      return new RewardSpec(actionCfg.rewardItemId(), actionCfg.rewardQty(), tier, actionCfg.rewardGold() * tier);
    }
    RewardSpec configured = loadConfiguredPoolReward(conn, cfg.roundId(), opcode, drawn);
    if (configured != null) {
      return configured;
    }
    boolean lantern = opcode == ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN;
    if (tier >= 3) {
      return lantern
          ? new RewardSpec("Lucky_Lantern_Jackpot_Box", 1, 3, 0L)
          : new RewardSpec("Lucky_Draw_Jackpot_Box", 1, 3, 0L);
    }
    if (tier == 2) {
      return lantern
          ? new RewardSpec("Lucky_Lantern_Charm", 2, 2, 0L)
          : new RewardSpec("Lucky_Draw_Rare_Stone", 2, 2, 0L);
    }
    return lantern
        ? new RewardSpec("Lucky_Lantern_Token", 1, 1, 0L)
        : new RewardSpec("Lucky_Draw_Coin", 1, 1, 0L);
  }

  private static RewardSpec resolveRerollRewardSpec(
      Connection conn, LuckyConfig cfg, boolean bothJackpot, int seed, LuckyActionCfg actionCfg)
      throws SQLException {
    if (actionCfg.explicit() || cfg.tokenOnly()) {
      if (actionCfg.rewardItemId() == null || actionCfg.rewardItemId().isBlank() || actionCfg.rewardQty() <= 0) {
        return null;
      }
      return new RewardSpec(actionCfg.rewardItemId(), actionCfg.rewardQty(), bothJackpot ? 3 : 1, actionCfg.rewardGold());
    }
    RewardSpec configured = loadConfiguredPoolReward(
        conn, cfg.roundId(), ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, seed);
    if (configured != null) {
      return configured;
    }
    return bothJackpot
        ? new RewardSpec("Lucky_Affix_Jackpot_Box", 1, 3, 0L)
        : new RewardSpec("Lucky_Affix_Reroll_Bonus", 1, 1, 0L);
  }

  private static RewardSpec loadConfiguredPoolReward(
      Connection conn, int roundId, int opcode, long selector) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_lucky_reward_pool")) {
      return null;
    }
    List<RewardSpec> pool = new ArrayList<>();
    String sql = "SELECT item_id, quantity, tier_code FROM p12_lucky_reward_pool"
        + " WHERE (round_id = ? OR round_id = 0) AND (opcode = ? OR opcode = 0) AND active = 1"
        + " ORDER BY id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      ps.setInt(2, opcode);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String itemId = rs.getString(1);
          int qty = Math.max(1, rs.getInt(2));
          int tier = Math.max(1, rs.getInt(3));
          if (itemId != null && !itemId.isBlank()) {
            pool.add(new RewardSpec(itemId, qty, tier, 0L));
          }
        }
      }
    }
    return pool.isEmpty() ? null : pool.get((int) Math.floorMod(selector, pool.size()));
  }

  private static List<FeatureDb.InventoryChange> grantLuckyRewardInTx(
      Connection conn,
      int characterId,
      int roundId,
      int opcode,
      long drawnNumber,
      RewardSpec reward,
      long nowEpoch)
      throws SQLException {
    if (reward == null || reward.itemId() == null || reward.itemId().isBlank() || reward.quantity() <= 0) {
      return List.of();
    }
    ItemMeta meta = TradeModels.tableExists(conn, "character_inventory")
        ? loadItemMetaInTx(conn, reward.itemId())
        : null;
    if (meta == null) {
      recordRewardLedgerInTx(conn, characterId, roundId, opcode, drawnNumber, reward, "LEDGER_ONLY", nowEpoch);
      return List.of();
    }
    if (hasItemDefinitionInTx(conn, reward.itemId())) {
      try {
        List<FeatureDb.InventoryChange> granted =
            RewardInventory.give(conn, characterId, reward.itemId(), reward.quantity());
        recordLuckyRewardGrantInTx(conn, characterId, roundId, opcode, drawnNumber, granted, true);
        recordRewardLedgerInTx(
            conn, characterId, roundId, opcode, drawnNumber, reward, "REWARD_INVENTORY", nowEpoch);
        return granted;
      } catch (RewardInventory.Full full) {
        return handleInventoryFullFallbackInTx(conn, characterId, roundId, opcode, drawnNumber, reward, meta, nowEpoch);
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (Exception failure) {
        throw new SQLException("RewardInventory grant failed for " + reward.itemId(), failure);
      }
    }
    StockInventoryTransactions.GrantedItem grantedItem =
        StockInventoryTransactions.grantInventoryItemWithSlotInTx(
            conn, characterId, reward.itemId(), meta.rowId(), "RARE", reward.quantity());
    FeatureDb.InvRow invRow = new FeatureDb.InvRow(
        grantedItem.uid(), grantedItem.slot(), grantedItem.tab(), meta.rowId(),
        reward.itemId(), reward.quantity(), false, null);
    List<FeatureDb.InventoryChange> granted =
        List.of(new FeatureDb.InventoryChange(invRow, reward.quantity()));
    recordLuckyRewardGrantInTx(conn, characterId, roundId, opcode, drawnNumber, granted, false);
    recordRewardLedgerInTx(
        conn, characterId, roundId, opcode, drawnNumber, reward, "STOCK_INVENTORY", nowEpoch);
    return granted;
  }

  private static boolean hasItemDefinitionInTx(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.tableExists(conn, "inventory_tab_map")) {
      return false;
    }
    String sql = "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab"
        + " AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void recordLuckyRewardGrantInTx(
      Connection conn,
      int characterId,
      int roundId,
      int opcode,
      long drawnNumber,
      List<FeatureDb.InventoryChange> granted,
      boolean rowIdBased)
      throws SQLException {
    if (granted.isEmpty()
        || !UnifiedGameLedgerRepository.enabled()
        || !StockIdentity.hasIdentityColumns(conn)) {
      return;
    }
    String requestKey = "lucky:reward:" + characterId + ":" + roundId + ":" + drawnNumber
        + ":" + LUCKY_LEDGER_SEQ.incrementAndGet();
    var ledger = new UnifiedGameLedgerRepository(conn, opcode, requestKey);
    for (FeatureDb.InventoryChange change : granted) {
      FeatureDb.InvRow row = change.item();
      long uid = rowIdBased ? StockIdentity.owned(conn, characterId, row.id()) : row.id();
      StockIdentity.assertStack(conn, characterId, uid, row.itemId(), row.count());
      ledger.grant(
          characterId,
          LUCKY_LEDGER_SINK,
          UnifiedGameLedgerRepository.item(row.itemId()),
          uid,
          change.added(),
          row.count());
    }
  }

  private static List<FeatureDb.InventoryChange> handleInventoryFullFallbackInTx(
      Connection conn, int characterId, int roundId, int opcode, long drawnNumber,
      RewardSpec reward,
      ItemMeta meta,
      long nowEpoch)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "track2_mail")
        || !TradeModels.tableExists(conn, "p4_mail_delivery")) {
      throw new BusinessRejectionException("inventory_full");
    }
    long seq = LUCKY_LEDGER_SEQ.incrementAndGet();
    long itemUid = TradeModels.allocateSplitUid(conn);
    String sourceKey = "lucky:" + opcode + ":" + characterId + ":" + roundId + ":" + seq;
    EscrowedItemSpec spec = new EscrowedItemSpec(
        itemUid, itemUid, reward.itemId(), meta.rowId(), meta.grade(), 0.0,
        reward.quantity(), 0, "", meta.tabValue(), -1);
    MailService.deliverEscrowedItem(
        conn, characterId, sourceKey, "幸运活动奖励",
        "背包已满，幸运活动奖励已通过系统邮件发送。", 0, 0L, 0L, "幸运活动系统", "SYSTEM", spec);
    recordLuckyMailRewardGrantInTx(
        conn, characterId, roundId, opcode, drawnNumber, seq, reward, itemUid);
    recordRewardLedgerInTx(conn, characterId, roundId, opcode, drawnNumber, reward, "MAIL_FALLBACK", nowEpoch);
    return List.of();
  }

  private static void recordLuckyMailRewardGrantInTx(
      Connection conn,
      int characterId,
      int roundId,
      int opcode,
      long drawnNumber,
      long seq,
      RewardSpec reward,
      long itemUid)
      throws SQLException {
    if (reward.quantity() <= 0 || !UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    String requestKey = "lucky:reward:mail:" + characterId + ":" + roundId + ":" + drawnNumber + ":" + seq;
    var ledger = new UnifiedGameLedgerRepository(conn, opcode, requestKey);
    ledger.grant(
        characterId,
        LUCKY_LEDGER_SINK,
        UnifiedGameLedgerRepository.item(reward.itemId()),
        itemUid,
        reward.quantity(),
        reward.quantity());
  }

  private static void recordRewardLedgerInTx(
      Connection conn,
      int characterId,
      int roundId,
      int opcode,
      long drawnNumber,
      RewardSpec reward,
      String grantMode,
      long nowEpoch)
      throws SQLException {
    ContractAndLuckyService.exec(
        conn,
        "INSERT INTO e2_lucky_reward_ledger(character_id, round_id, opcode, drawn_number,"
            + " item_id, quantity, grant_mode, created_at) VALUES(?,?,?,?,?,?,?,?)",
        characterId,
        roundId,
        opcode,
        drawnNumber,
        reward.itemId(),
        reward.quantity(),
        grantMode,
        nowEpoch);
  }

  private static ItemMeta loadItemMetaInTx(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo")
        || !TradeModels.tableExists(conn, "inventory_tab_map")) {
      return null;
    }
    String sql = "SELECT i.row_id, COALESCE(i.Grade, 'RARE'), m.tab_value"
        + " FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab"
        + " AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new ItemMeta(rs.getLong(1), rs.getString(2), rs.getInt(3)) : null;
      }
    }
  }

  private static List<P12EconomyService.LuckyRankEntry> loadLeaderboardInTx(
      Connection conn, int roundId, boolean lantern, int limit) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_lucky_numbers")) {
      return List.of();
    }
    String prefix = lantern ? "LANTERN:%" : "DRAW:%";
    boolean hasChar = TradeModels.tableExists(conn, "game_character");
    String nameCol = hasChar ? "COALESCE(c.name, '')" : "''";
    String join = hasChar ? " LEFT JOIN game_character c ON c.id = l.character_id" : "";
    String sql = "SELECT l.character_id, " + nameCol + ", COUNT(*),"
        + " MAX(CAST(SUBSTR(l.numbers_csv, INSTR(l.numbers_csv, ':') + 1) AS INTEGER)) AS best_num,"
        + " MIN(l.updated_at) AS first_ts FROM p12_lucky_numbers l" + join
        + " WHERE l.round_id = ? AND l.numbers_csv LIKE ?"
        + " GROUP BY l.character_id ORDER BY best_num DESC, COUNT(*) DESC, first_ts ASC, l.character_id ASC LIMIT ?";
    List<P12EconomyService.LuckyRankEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      ps.setString(2, prefix);
      ps.setInt(3, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new P12EconomyService.LuckyRankEntry(
              out.size() + 1, rs.getInt(1), rs.getString(2), rs.getInt(3), rs.getLong(4)));
        }
      }
    }
    return List.copyOf(out);
  }

  private static LuckyConfig resolveLuckyConfig(Connection conn, boolean hasActiveEventWindow)
      throws SQLException {
    LuckyConfig configured = loadActiveLuckyConfig(conn);
    if (configured != null) {
      return configured;
    }
    if (hasActiveEventWindow) {
      return new LuckyConfig(1, 1L, 99L, 0L, 0L, ContractAndLuckyService.MAX_LUCKY_DRAWS, true);
    }
    return null;
  }

  private static LuckyConfig loadActiveLuckyConfig(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_lucky_config")) {
      return null;
    }
    boolean hasFixCost = TradeModels.columnExists(conn, "p12_lucky_config", "fix_cost_gold");
    boolean hasDailyLimit = TradeModels.columnExists(conn, "p12_lucky_config", "daily_limit");
    String sql = "SELECT round_id, min_number, max_number, draw_cost_gold"
        + (hasFixCost ? ", COALESCE(fix_cost_gold, 0)" : ", 0")
        + (hasDailyLimit ? ", COALESCE(daily_limit, 100)" : ", 100")
        + " FROM p12_lucky_config WHERE active = 1 ORDER BY round_id DESC LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql); ResultSet rows = stmt.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      long min = rows.getLong(2);
      long max = rows.getLong(3);
      long cost = rows.getLong(4);
      long fixCost = Math.max(0L, rows.getLong(5));
      int dailyLimit = Math.max(1, rows.getInt(6));
      return min >= max || cost <= 0L
          ? null
          : new LuckyConfig(rows.getInt(1), min, max, cost, fixCost, dailyLimit, false);
    }
  }

  private static LuckyActionCfg loadActionConfigInTx(Connection conn, String key) throws SQLException {
    if (TradeModels.tableExists(conn, "e2_lucky_config")) {
      String sql = "SELECT token_item_id, token_cost, reward_item_id, reward_qty, reward_gold"
          + " FROM e2_lucky_config WHERE config_key = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setString(1, key);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            return new LuckyActionCfg(
                true,
                rs.getString(1),
                Math.max(1, rs.getInt(2)),
                rs.getString(3),
                Math.max(0, rs.getInt(4)),
                Math.max(0L, rs.getLong(5)));
          }
        }
      }
    }
    return switch (key) {
      case "LANTERN" -> new LuckyActionCfg(
          false, ContractAndLuckyService.DEFAULT_LANTERN_TOKEN_ID, 1,
          ContractAndLuckyService.DEFAULT_LANTERN_REWARD_ITEM_ID, 1, 1500L);
      case "FIX_AFFIX" -> new LuckyActionCfg(
          false, ContractAndLuckyService.DEFAULT_FIX_AFFIX_TOKEN_ID, 1, "", 0, 0L);
      case "REROLL_AFFIX" -> new LuckyActionCfg(
          false, ContractAndLuckyService.DEFAULT_REROLL_AFFIX_TOKEN_ID, 1, "", 0, 0L);
      default -> new LuckyActionCfg(
          false, ContractAndLuckyService.DEFAULT_DRAW_TOKEN_ID, 1,
          ContractAndLuckyService.DEFAULT_DRAW_REWARD_ITEM_ID, 1, 1000L);
    };
  }

  private static boolean hasEventConfigRowInTx(Connection conn, String eventKey) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_event_config")) {
      return false;
    }
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT 1 FROM p12_event_config WHERE event_key = ? LIMIT 1")) {
      ps.setString(1, eventKey);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isEventExpiredInTx(Connection conn, int characterId, int roundId)
      throws SQLException {
    if (TradeModels.tableExists(conn, "e2_lucky_affix_state")) {
      String sql = "SELECT expired_round_id FROM e2_lucky_affix_state WHERE character_id = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next()) {
            int expiredRound = rs.getInt(1);
            return expiredRound > 0 && expiredRound == roundId;
          }
        }
      }
    }
    if (TradeModels.tableExists(conn, "e2_lucky_state")) {
      String sql = "SELECT event_active FROM e2_lucky_state WHERE character_id = ? LIMIT 1";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          if (rs.next() && rs.getInt(1) == 0) {
            return true;
          }
        }
      }
    }
    return false;
  }

  private static AffixState loadAffixStateInTx(Connection conn, int characterId, int roundId)
      throws SQLException {
    String sql = "SELECT round_id, affix_slots, affix_lock_mask, reroll_count, reward_reroll_count,"
        + " receive_both_jackpot, receive_stage_jackpot, receive_level_jackpot, expired_round_id, updated_at"
        + " FROM e2_lucky_affix_state WHERE character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getInt(1) == roundId) {
          int[] slots = parseSlotCsv(rs.getString(2), characterId, roundId);
          return new AffixState(
              roundId,
              slots,
              rs.getInt(3) & AFFIX_ALL_MASK,
              rs.getInt(4),
              rs.getInt(5),
              rs.getInt(6) != 0,
              rs.getInt(7) != 0,
              rs.getInt(8) != 0,
              rs.getInt(9),
              rs.getLong(10));
        }
      }
    }
    return new AffixState(
        roundId, defaultAffixSlots(characterId, roundId), 0, 0, 0, false, false, false, 0, 0L);
  }

  private static int[] rerollUnlockedSlots(
      int characterId, int[] current, int lockMask, int rerollCount, int arg) {
    int[] next = current.clone();
    for (int i = 0; i < AFFIX_SLOT_COUNT; i++) {
      if ((lockMask & (1 << i)) != 0) {
        continue;
      }
      int roll = deterministicRoll(characterId, rerollCount * 37 + i * 13 + arg, ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX);
      int candidate = 1001 + (roll % 90);
      next[i] = candidate == current[i] ? (candidate >= 1090 ? 1001 : candidate + 1) : candidate;
    }
    return next;
  }

  private static int[] defaultAffixSlots(int characterId, int roundId) {
    int[] slots = new int[AFFIX_SLOT_COUNT];
    for (int i = 0; i < AFFIX_SLOT_COUNT; i++) {
      slots[i] = 1001 + (deterministicRoll(characterId, roundId * 17 + i + 1, ContractAndLuckyService.OP_LUCKY_FIX_AFFIX) % 90);
    }
    return slots;
  }

  private static int[] parseSlotCsv(String csv, int characterId, int roundId) {
    if (csv == null || csv.isBlank()) {
      return defaultAffixSlots(characterId, roundId);
    }
    String[] parts = csv.split(",");
    if (parts.length != AFFIX_SLOT_COUNT) {
      return defaultAffixSlots(characterId, roundId);
    }
    int[] slots = new int[AFFIX_SLOT_COUNT];
    for (int i = 0; i < AFFIX_SLOT_COUNT; i++) {
      slots[i] = Integer.parseInt(parts[i].trim());
    }
    return slots;
  }

  private static int[] incrementLanternCountsInTx(
      Connection conn, int characterId, int idx, long nowEpoch) throws SQLException {
    int[] counts = new int[4];
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT lantern_success_counts FROM e2_lucky_state WHERE character_id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()) {
          String[] parts = rs.getString(1).split(",");
          for (int i = 0; i < Math.min(4, parts.length); i++) {
            counts[i] = Integer.parseInt(parts[i].trim());
          }
        }
      }
    }
    counts[Math.max(0, Math.min(3, idx))]++;
    ContractAndLuckyService.exec(
        conn,
        "UPDATE e2_lucky_state SET lantern_success_counts=?, updated_at=? WHERE character_id=?",
        joinInts(counts),
        nowEpoch,
        characterId);
    return counts;
  }

  private static int computeDrawTier(LuckyConfig cfg, boolean lantern, long drawn, int myLuckyNumber) {
    long span = Math.max(1L, cfg.maxNumber() - cfg.minNumber() + 1L);
    if (lantern) {
      int bucket = (int) (((drawn - cfg.minNumber()) * 4L) / span);
      return Math.max(1, Math.min(4, bucket + 1));
    }
    long highThreshold = cfg.minNumber() + (span * 9L) / 10L;
    long midThreshold = cfg.minNumber() + (span * 6L) / 10L;
    if (drawn == myLuckyNumber || drawn >= highThreshold) {
      return 3;
    }
    return drawn >= midThreshold ? 2 : 1;
  }

  private static int resolveDailyLimit(LuckyConfig cfg, boolean lantern) {
    if (cfg.dailyLimit() > 0) {
      return cfg.dailyLimit();
    }
    return lantern ? ContractAndLuckyService.MAX_LANTERN_DRAWS : ContractAndLuckyService.MAX_LUCKY_DRAWS;
  }

  private static void ensureLuckyStateRow(Connection conn, int characterId, long nowEpoch)
      throws SQLException {
    ContractAndLuckyService.exec(
        conn,
        "INSERT OR IGNORE INTO e2_lucky_state(character_id, updated_at) VALUES(?, ?)",
        characterId,
        nowEpoch);
  }

  private static void insertLuckyRowInTx(
      Connection conn, int characterId, int roundId, String numbersCsv) throws SQLException {
    try (PreparedStatement stmt = conn.prepareStatement(
        "INSERT INTO p12_lucky_numbers(character_id, round_id, numbers_csv, status, updated_at)"
            + " VALUES(?, ?, ?, 'PICKED', ?)")) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, roundId);
      stmt.setString(3, numbersCsv);
      stmt.setLong(4, System.currentTimeMillis());
      stmt.executeUpdate();
    }
  }

  private static void recordLuckyGoldConsumeInTx(
      Connection conn,
      int characterId,
      int opcode,
      int roundId,
      String action,
      int seqCount,
      long amount,
      long goldAfter)
      throws SQLException {
    if (amount <= 0L || !UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    String requestKey = "lucky:" + action + ":" + characterId + ":" + roundId + ":"
        + seqCount + ":" + LUCKY_LEDGER_SEQ.incrementAndGet();
    var ledger = new UnifiedGameLedgerRepository(conn, opcode, requestKey);
    ledger.consume(characterId, LUCKY_LEDGER_SINK, "GOLD", 0L, amount, goldAfter);
  }

  private static void recordLuckyGoldGrantInTx(
      Connection conn,
      int characterId,
      int opcode,
      int roundId,
      long drawnNumber,
      long amount,
      long goldAfter)
      throws SQLException {
    if (amount <= 0L || !UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    String requestKey = "lucky:reward:gold:" + characterId + ":" + roundId + ":"
        + drawnNumber + ":" + LUCKY_LEDGER_SEQ.incrementAndGet();
    var ledger = new UnifiedGameLedgerRepository(conn, opcode, requestKey);
    ledger.grant(characterId, LUCKY_LEDGER_SINK, "GOLD", 0L, amount, goldAfter);
  }

  private static ContainerPayload encodeLuckyRankPayload(
      List<P12EconomyService.LuckyRankEntry> ranks, boolean lantern) {
    if (ranks.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    int elemType16 = lantern ? LUCKY_LANTERN_RANK_ENTRY_TYPE16 : LUCKY_RANK_ENTRY_TYPE16;
    List<byte[]> items = new ArrayList<>(ranks.size());
    for (P12EconomyService.LuckyRankEntry entry : ranks) {
      String name = entry.characterName() == null ? "" : entry.characterName();
      byte[] encoded = new PacketWriter()
          .u32(entry.rank())
          .u64(entry.characterId())
          .bytes(RoleListBuilder.wstr(name))
          .u32(entry.drawCount())
          .u32(entry.bestNumber())
          .toByteArray();
      items.add(encoded);
    }
    return ContainerPayload.arrayOf(items, elemType16);
  }

  private static ContainerPayload encodeHistoryPayloadInTx(
      Connection conn, int characterId, String kind, int elemType16) throws SQLException {
    List<byte[]> items = new ArrayList<>();
    String sql = "SELECT history_id, drawn_number, success_tier, created_at FROM e2_lucky_history"
        + " WHERE character_id = ? AND kind = ? ORDER BY history_id DESC LIMIT ?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setString(2, kind);
      ps.setInt(3, MAX_HISTORY_ENTRIES);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          items.add(new PacketWriter()
              .u64(rs.getLong(1))
              .u32(rs.getInt(2))
              .u32(rs.getInt(3))
              .u64(rs.getLong(4))
              .toByteArray());
        }
      }
    }
    return ContainerPayload.arrayOf(items, elemType16);
  }

  private static ContainerPayload encodeAffixBoardMap(int[] slots, int lockMask) {
    List<Map.Entry<byte[], byte[]>> entries = new ArrayList<>(AFFIX_SLOT_COUNT);
    for (int i = 0; i < AFFIX_SLOT_COUNT; i++) {
      byte[] k = new PacketWriter().u32(i).toByteArray();
      byte[] v = new PacketWriter().u32(slots[i]).u8((lockMask & (1 << i)) != 0 ? 1 : 0).toByteArray();
      entries.add(Map.entry(k, v));
    }
    return ContainerPayload.mapOf(entries);
  }

  private static ContainerPayload encodeU32Array(List<Long> values) {
    if (values.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    List<byte[]> items = new ArrayList<>(values.size());
    for (Long value : values) {
      items.add(new PacketWriter().u32(value).toByteArray());
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  private static ContainerPayload encodeU32Array(int[] values) {
    List<byte[]> items = new ArrayList<>(values.length);
    for (int value : values) {
      items.add(new PacketWriter().u32(value).toByteArray());
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  private static ContainerPayload encodeU32Map(Map<Long, Long> entries) {
    if (entries.isEmpty()) {
      return ContainerPayload.mapOf(List.of());
    }
    List<Map.Entry<byte[], byte[]>> encoded = new ArrayList<>(entries.size());
    for (Map.Entry<Long, Long> entry : entries.entrySet()) {
      encoded.add(Map.entry(
          new PacketWriter().u32(entry.getKey()).toByteArray(),
          new PacketWriter().u32(entry.getValue()).toByteArray()));
    }
    return ContainerPayload.mapOf(encoded);
  }

  private static String joinInts(int[] values) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < values.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(values[i]);
    }
    return sb.toString();
  }

  private static long toEpochMillis(long epoch) {
    return epoch > 100_000_000_000L ? epoch : epoch * 1000L;
  }

  private static int deterministicRoll(int characterId, int seed, int op) {
    try {
      byte[] in = (characterId + ":" + seed + ":" + op).getBytes(StandardCharsets.UTF_8);
      byte[] d = MessageDigest.getInstance("SHA-256").digest(in);
      return ((d[0] & 0x7F) << 24) | ((d[1] & 0xFF) << 16) | ((d[2] & 0xFF) << 8) | (d[3] & 0xFF);
    } catch (NoSuchAlgorithmException unreachable) {
      throw new IllegalStateException("SHA-256 unavailable", unreachable);
    }
  }

  private static int readInt(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static long readLong(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static ActionResult rejectedResult(String reason) {
    return new ActionResult(false, reason == null ? "rejected" : reason, Map.of("Result", 1));
  }
}
