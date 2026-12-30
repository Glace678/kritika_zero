/* 【模块职责】承载 LuckyNumbersSystem 8 条 Wave 2 协议的单一权威状态机、双录账本、真实道具发奖与原生回包编码。
 * 【上游入口与下游输出】由 ContractAndLuckyService 委派；读写 p12_lucky_config/p12_lucky_numbers/e2_lucky_* 与 RewardInventory。
 * 【线程模型与不变量】所有写操作在单写事务(WriteTxn)内原子提交；背包满或配置缺失时整单回滚零扣费。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变动奖励池或协议布局后运行 P12AllWavesRegression、LoopG11LuckyClosureRegression 与 P12LuckyWave2E2ERegression。
 */

package org.jfzr.feature;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

final class ContractLuckyEngine {
  static final int LUCKY_RANK_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::LuckyNumbersRankInfo");
  static final int LUCKY_LANTERN_RANK_ENTRY_TYPE16 = OpcodeHash.hash16("Apple::LuckyLanternRankInfo");

  private static final String LUCKY_LEDGER_SINK = "sink:lucky";
  private static final AtomicLong LUCKY_LEDGER_SEQ = new AtomicLong();
  private static final SecureRandom LUCKY_RNG = new SecureRandom();
  private static final int MAX_HISTORY_ENTRIES = 20;

  private record LuckyConfig(int roundId, long minNumber, long maxNumber, long drawCostGold, long fixCostGold) {}

  private record RewardSpec(String itemId, int quantity, int tierCode, long fallbackRowId) {}

  private record AffixState(
      int roundId,
      boolean fixed,
      int seed,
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
    int opcode = packet.opcode();
    int charId = (int) characterId;
    if (opcode == ContractAndLuckyService.OP_LUCKY_RANK_INFO
        || opcode == ContractAndLuckyService.OP_LUCKY_LANTERN_RANK) {
      return handleRankQuery(db, charId, opcode == ContractAndLuckyService.OP_LUCKY_LANTERN_RANK);
    }
    if (opcode == ContractAndLuckyService.OP_LUCKY_EVENT_EXPIRED) {
      return handleEventExpired(db, charId, nowEpoch);
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ContractAndLuckySchema.ensure(conn);
      LuckyConfig cfg = loadActiveLuckyConfig(conn);
      if (cfg == null) {
        return rejectedResult("unconfigured");
      }
      if (isEventExpiredInTx(conn, charId, cfg.roundId())) {
        return rejectedResult("event_expired");
      }
      ensureLuckyStateRow(conn, charId, nowEpoch);
      Map<String, Object> fields;
      if (opcode == ContractAndLuckyService.OP_LUCKY_CHANGE_NUMBER) {
        fields = applyChangeNumberInTx(conn, charId, cfg, packet, nowEpoch);
      } else if (opcode == ContractAndLuckyService.OP_LUCKY_DRAW
          || opcode == ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN) {
        fields = applyDrawInTx(conn, charId, cfg, opcode, nowEpoch);
      } else {
        fields = applyAffixUpdateInTx(conn, charId, cfg, opcode, packet, nowEpoch);
      }
      tx.commit();
      return new ActionResult(true, "ok", fields);
    } catch (BusinessRejectionException rejected) {
      return rejectedResult(rejected.getMessage());
    }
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

  private static ActionResult handleRankQuery(Database db, int characterId, boolean lantern)
      throws SQLException {
    try (Connection conn = db.open()) {
      LuckyConfig cfg = loadActiveLuckyConfig(conn);
      boolean active = cfg != null && !isEventExpiredInTx(conn, characterId, cfg.roundId());
      List<P12EconomyService.LuckyRankEntry> ranks =
          active ? loadLeaderboardInTx(conn, cfg.roundId(), lantern, 20) : List.of();
      Map<String, Object> fields = new LinkedHashMap<>();
      fields.put("SyncUI", active);
      fields.put("_luckyRankCount", ranks.size());
      fields.put("_luckyRankEntries", ranks);
      fields.put(
          lantern ? "LuckyLanternRanks" : "LuckyNumbersRanks",
          encodeLuckyRankPayload(ranks, lantern));
      return new ActionResult(active, active ? "rank" : "unconfigured", fields);
    }
  }

  private static ActionResult handleEventExpired(Database db, int characterId, long nowEpoch)
      throws SQLException {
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
      int expiredRound = cfg.roundId();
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
    out.put("Number", number);
    out.put("LuckyNumbersRanks", encodeLuckyRankPayload(ranks, false));
    return out;
  }

  private static Map<String, Object> applyDrawInTx(
      Connection conn, int characterId, LuckyConfig cfg, int opcode, long nowEpoch)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "game_character")) {
      throw new BusinessRejectionException("Character table unavailable");
    }
    boolean lantern = opcode == ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN;
    var fee = new P12EntitlementTransactions.EntitlementOffer("lucky_draw", cfg.drawCostGold(), false);
    long goldAfter = P12EntitlementTransactions.deductCurrency(conn, 0L, characterId, fee);
    long span = cfg.maxNumber() - cfg.minNumber() + 1L;
    long drawn = cfg.minNumber() + Math.floorMod(LUCKY_RNG.nextLong(), span);
    String prefix = lantern ? "LANTERN:" : "DRAW:";
    insertLuckyRowInTx(conn, characterId, cfg.roundId(), prefix + drawn);
    int draws = P12EntitlementTransactions.incrementProgressionInTx(conn, characterId, "lucky_draw_count", 1);
    recordLuckyGoldConsumeInTx(
        conn, characterId, opcode, cfg.roundId(), "draw", draws, cfg.drawCostGold(), goldAfter);

    String stateSql = lantern
        ? "UPDATE e2_lucky_state SET lantern_draws=lantern_draws+1, lantern_score=lantern_score+?, event_active=1, updated_at=? WHERE character_id=?"
        : "UPDATE e2_lucky_state SET draw_count=draw_count+1, score=score+?, event_active=1, updated_at=? WHERE character_id=?";
    ContractAndLuckyService.exec(conn, stateSql, (int) Math.min(Integer.MAX_VALUE, drawn), nowEpoch, characterId);

    int myLuckyNumber = readInt(conn, "SELECT lucky_number FROM e2_lucky_state WHERE character_id=?", characterId);
    RewardSpec reward = resolveDrawReward(conn, cfg, opcode, drawn, myLuckyNumber);
    List<FeatureDb.InventoryChange> granted =
        grantLuckyRewardInTx(conn, characterId, cfg.roundId(), opcode, drawn, reward, nowEpoch);

    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Number", drawn);
    out.put("LuckyCount", (long) draws);
    out.put("RewardItemId", reward.itemId());
    out.put("RewardQuantity", reward.quantity());
    out.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    if (!granted.isEmpty()) {
      out.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, granted);
    }

    List<P12EconomyService.LuckyRankEntry> ranks = loadLeaderboardInTx(conn, cfg.roundId(), lantern, 20);
    if (!lantern) {
      List<Long> history = loadDrawHistoryInTx(conn, characterId, cfg.roundId(), "DRAW:%", MAX_HISTORY_ENTRIES);
      out.put("Numbers", encodeU32Array(List.of(drawn)));
      out.put("LuckyNumbersHistroys", encodeU32Array(history.isEmpty() ? List.of(drawn) : history));
      out.put("LuckyNumbersRanks", encodeLuckyRankPayload(ranks, false));
    } else {
      int lanternCount = readInt(conn, "SELECT lantern_draws FROM e2_lucky_state WHERE character_id=?", characterId);
      out.put("SuccessCounts", encodeU32Array(List.of((long) Math.max(1, lanternCount))));
      out.put("DrawResults", encodeU32Array(List.of(drawn)));
      out.put("Ranks", encodeLuckyRankPayload(ranks, true));
    }
    return out;
  }

  private static Map<String, Object> applyAffixUpdateInTx(
      Connection conn, int characterId, LuckyConfig cfg, int opcode, Packet packet, long nowEpoch)
      throws SQLException {
    if (!hasLuckyBoardRow(conn, characterId, cfg.roundId(), null)) {
      throw new BusinessRejectionException("No active lucky board");
    }
    boolean fixed = opcode == ContractAndLuckyService.OP_LUCKY_FIX_AFFIX;
    AffixState prev = loadAffixStateInTx(conn, characterId, cfg.roundId());
    boolean goldCharged = false;
    int rerolls = prev.rerollCount();
    int rewardRerolls = prev.rewardRerollCount();
    boolean recvBoth = prev.receiveBothJackpot();
    boolean recvStage = prev.receiveStageJackpot();
    boolean recvLevel = prev.receiveLevelJackpot();
    int nextSeed = prev.seed();
    List<FeatureDb.InventoryChange> granted = List.of();
    RewardSpec reward = null;

    if (!fixed) {
      var fee = new P12EntitlementTransactions.EntitlementOffer("lucky_reroll", cfg.drawCostGold(), false);
      long goldAfter = P12EntitlementTransactions.deductCurrency(conn, 0L, characterId, fee);
      goldCharged = true;
      rerolls = P12EntitlementTransactions.incrementProgressionInTx(conn, characterId, "lucky_reroll_count", 1);
      recordLuckyGoldConsumeInTx(
          conn, characterId, opcode, cfg.roundId(), "reroll", rerolls, cfg.drawCostGold(), goldAfter);
      nextSeed = Math.abs(LUCKY_RNG.nextInt()) + 1;
      boolean stageHit = (nextSeed % 2) == 0 || rerolls >= 1;
      boolean levelHit = (nextSeed % 3) == 0 || (rerolls % 2) == 0;
      boolean bothHit = stageHit && levelHit;
      recvStage = recvStage || stageHit;
      recvLevel = recvLevel || levelHit;
      recvBoth = recvBoth || bothHit;
      rewardRerolls = prev.rewardRerollCount() + 1;
      reward = resolveRerollReward(conn, cfg, bothHit, nextSeed);
      granted = grantLuckyRewardInTx(conn, characterId, cfg.roundId(), opcode, rerolls, reward, nowEpoch);
    } else {
      if (isAffixBoardFixedInTx(conn, characterId)) {
        throw new BusinessRejectionException("Affix board already fixed");
      }
      boolean lanternLock = cfg.fixCostGold() > 0L
          || packet.bodyLength() >= 4
          || hasLuckyBoardRow(conn, characterId, cfg.roundId(), "LANTERN:%");
      if (lanternLock) {
        long lockCost = cfg.fixCostGold() > 0L ? cfg.fixCostGold() : cfg.drawCostGold();
        var fee = new P12EntitlementTransactions.EntitlementOffer("lucky_fix_affix", lockCost, false);
        long goldAfter = P12EntitlementTransactions.deductCurrency(conn, 0L, characterId, fee);
        goldCharged = true;
        int locks = P12EntitlementTransactions.incrementProgressionInTx(
            conn, characterId, "lucky_affix_lock_count", 1);
        recordLuckyGoldConsumeInTx(
            conn, characterId, opcode, cfg.roundId(), "fix", locks, lockCost, goldAfter);
      }
      if (packet.bodyLength() >= 4) {
        nextSeed = (int) new PacketReader(packet.body()).u32();
      }
    }

    long nowMillis = System.currentTimeMillis();
    ContractAndLuckyService.exec(
        conn,
        "INSERT INTO p12_progression_state(character_id, state_key, state_value, level_value, updated_at)"
            + " VALUES(?, 'affix_board_fixed', ?, ?, ?) ON CONFLICT(character_id, state_key) DO UPDATE SET"
            + " state_value=excluded.state_value, level_value=excluded.level_value, updated_at=excluded.updated_at",
        characterId,
        Boolean.toString(fixed),
        fixed ? 1 : 0,
        nowMillis);
    ContractAndLuckyService.exec(
        conn,
        "UPDATE e2_lucky_state SET affix_fixed=?, affix_seed=?, event_active=1, updated_at=? WHERE character_id=?",
        fixed ? 1 : 0,
        nextSeed,
        nowEpoch,
        characterId);
    ContractAndLuckyService.exec(
        conn,
        "INSERT INTO e2_lucky_affix_state(character_id, round_id, is_fixed, affix_seed, reroll_count,"
            + " reward_reroll_count, receive_both_jackpot, receive_stage_jackpot, receive_level_jackpot,"
            + " expired_round_id, updated_at) VALUES(?,?,?,?,?,?,?,?,?,0,?)"
            + " ON CONFLICT(character_id) DO UPDATE SET round_id=excluded.round_id, is_fixed=excluded.is_fixed,"
            + " affix_seed=excluded.affix_seed, reroll_count=excluded.reroll_count,"
            + " reward_reroll_count=excluded.reward_reroll_count,"
            + " receive_both_jackpot=excluded.receive_both_jackpot,"
            + " receive_stage_jackpot=excluded.receive_stage_jackpot,"
            + " receive_level_jackpot=excluded.receive_level_jackpot, updated_at=excluded.updated_at",
        characterId,
        cfg.roundId(),
        fixed ? 1 : 0,
        nextSeed,
        rerolls,
        rewardRerolls,
        recvBoth ? 1 : 0,
        recvStage ? 1 : 0,
        recvLevel ? 1 : 0,
        nowEpoch);

    Map<String, Object> out = new LinkedHashMap<>();
    out.put("IsFixed", fixed);
    out.put("IsReceiveBothJackpot", recvBoth);
    out.put("IsReceiveStageJackpot", recvStage);
    out.put("IsReceiveLevelJackpot", recvLevel);
    out.put("RerollCount", (long) rerolls);
    out.put("RewardRerollCount", (long) rewardRerolls);
    out.put("UpdateTime", nowEpoch);
    out.put("Type", 1L);
    if (goldCharged) {
      out.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    if (!fixed) {
      out.put("BoardData", encodeU32Map(Map.of(1L, (long) (1000 + (nextSeed % 100)), 2L, (long) (2000 + (rerolls % 100)))));
      out.put("RewardData", encodeU32Map(Map.of((long) reward.tierCode(), (long) reward.quantity())));
      out.put("RewardItemId", reward.itemId());
      out.put("RewardQuantity", reward.quantity());
      if (!granted.isEmpty()) {
        out.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, granted);
      }
    }
    return out;
  }

  private static RewardSpec resolveDrawReward(
      Connection conn, LuckyConfig cfg, int opcode, long drawn, int myLuckyNumber) throws SQLException {
    RewardSpec configured = loadConfiguredPoolReward(conn, cfg.roundId(), opcode, drawn);
    if (configured != null) {
      return configured;
    }
    boolean lantern = opcode == ContractAndLuckyService.OP_LUCKY_DRAW_LANTERN;
    long span = Math.max(1L, cfg.maxNumber() - cfg.minNumber() + 1L);
    long highThreshold = cfg.minNumber() + (span * 9L) / 10L;
    long midThreshold = cfg.minNumber() + (span * 6L) / 10L;
    if (drawn == myLuckyNumber || drawn >= highThreshold) {
      return lantern
          ? new RewardSpec("Lucky_Lantern_Jackpot_Box", 1, 3, 9103L)
          : new RewardSpec("Lucky_Draw_Jackpot_Box", 1, 3, 9003L);
    }
    if (drawn >= midThreshold) {
      return lantern
          ? new RewardSpec("Lucky_Lantern_Charm", 2, 2, 9102L)
          : new RewardSpec("Lucky_Draw_Rare_Stone", 2, 2, 9002L);
    }
    return lantern
        ? new RewardSpec("Lucky_Lantern_Token", 1, 1, 9101L)
        : new RewardSpec("Lucky_Draw_Coin", 1, 1, 9001L);
  }

  private static RewardSpec resolveRerollReward(
      Connection conn, LuckyConfig cfg, boolean bothJackpot, int seed) throws SQLException {
    RewardSpec configured = loadConfiguredPoolReward(
        conn, cfg.roundId(), ContractAndLuckyService.OP_LUCKY_REROLL_AFFIX, seed);
    if (configured != null) {
      return configured;
    }
    if (bothJackpot) {
      return new RewardSpec("Lucky_Affix_Jackpot_Box", 1, 3, 9203L);
    }
    return new RewardSpec("Lucky_Affix_Reroll_Bonus", 1, 1, 9201L);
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
        int idx = 0;
        while (rs.next()) {
          String itemId = rs.getString(1);
          int qty = Math.max(1, rs.getInt(2));
          int tier = Math.max(1, rs.getInt(3));
          if (itemId != null && !itemId.isBlank()) {
            pool.add(new RewardSpec(itemId, qty, tier, 9500L + idx++));
          }
        }
      }
    }
    if (pool.isEmpty()) {
      return null;
    }
    return pool.get((int) Math.floorMod(selector, pool.size()));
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
    if (!TradeModels.tableExists(conn, "character_inventory")) {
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
        throw new BusinessRejectionException("Lucky reward inventory full");
      } catch (SQLException sqlFailure) {
        throw sqlFailure;
      } catch (Exception failure) {
        throw new SQLException("RewardInventory grant failed for " + reward.itemId(), failure);
      }
    }
    StockInventoryTransactions.GrantedItem grantedItem =
        StockInventoryTransactions.grantInventoryItemWithSlotInTx(
            conn, characterId, reward.itemId(), reward.fallbackRowId(), "RARE", reward.quantity());
    FeatureDb.InvRow invRow = new FeatureDb.InvRow(
        grantedItem.uid(), grantedItem.slot(), grantedItem.tab(), reward.fallbackRowId(),
        reward.itemId(), reward.quantity(), false, null);
    List<FeatureDb.InventoryChange> granted =
        List.of(new FeatureDb.InventoryChange(invRow, reward.quantity()));
    recordLuckyRewardGrantInTx(conn, characterId, roundId, opcode, drawnNumber, granted, false);
    recordRewardLedgerInTx(
        conn, characterId, roundId, opcode, drawnNumber, reward, "STOCK_INVENTORY", nowEpoch);
    return granted;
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

  private static List<Long> loadDrawHistoryInTx(
      Connection conn, int characterId, int roundId, String prefixLike, int limit) throws SQLException {
    String sql = "SELECT CAST(SUBSTR(numbers_csv, INSTR(numbers_csv, ':') + 1) AS INTEGER)"
        + " FROM p12_lucky_numbers WHERE character_id = ? AND round_id = ? AND numbers_csv LIKE ?"
        + " ORDER BY ticket_id DESC LIMIT ?";
    List<Long> history = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      ps.setInt(2, roundId);
      ps.setString(3, prefixLike);
      ps.setInt(4, limit);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          history.add(rs.getLong(1));
        }
      }
    }
    return history;
  }

  private static LuckyConfig loadActiveLuckyConfig(Connection conn) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_lucky_config")) {
      return null;
    }
    boolean hasFixCost = hasColumn(conn, "p12_lucky_config", "fix_cost_gold");
    String sql = "SELECT round_id, min_number, max_number, draw_cost_gold"
        + (hasFixCost ? ", COALESCE(fix_cost_gold, 0)" : ", 0")
        + " FROM p12_lucky_config WHERE active = 1 ORDER BY round_id DESC LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql); ResultSet rows = stmt.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      long min = rows.getLong(2);
      long max = rows.getLong(3);
      long cost = rows.getLong(4);
      long fixCost = Math.max(0L, rows.getLong(5));
      return min >= max || cost <= 0L ? null : new LuckyConfig(rows.getInt(1), min, max, cost, fixCost);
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
    String sql = "SELECT round_id, is_fixed, affix_seed, reroll_count, reward_reroll_count,"
        + " receive_both_jackpot, receive_stage_jackpot, receive_level_jackpot, expired_round_id, updated_at"
        + " FROM e2_lucky_affix_state WHERE character_id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new AffixState(
              rs.getInt(1),
              rs.getInt(2) != 0,
              rs.getInt(3),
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
    return new AffixState(roundId, false, 0, 0, 0, false, false, false, 0, 0L);
  }

  private static boolean isAffixBoardFixedInTx(Connection conn, int characterId) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_progression_state")) {
      return false;
    }
    String sql = "SELECT level_value, state_value FROM p12_progression_state"
        + " WHERE character_id = ? AND state_key = 'affix_board_fixed' LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        return rows.getInt(1) != 0 || "true".equalsIgnoreCase(rows.getString(2));
      }
    }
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

  private static boolean hasLuckyBoardRow(
      Connection conn, int characterId, int roundId, String prefixLike) throws SQLException {
    String sql = prefixLike == null
        ? "SELECT 1 FROM p12_lucky_numbers WHERE character_id = ? AND round_id = ? LIMIT 1"
        : "SELECT 1 FROM p12_lucky_numbers WHERE character_id = ? AND round_id = ? AND numbers_csv LIKE ? LIMIT 1";
    try (PreparedStatement stmt = conn.prepareStatement(sql)) {
      stmt.setInt(1, characterId);
      stmt.setInt(2, roundId);
      if (prefixLike != null) {
        stmt.setString(3, prefixLike);
      }
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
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

  private static boolean hasColumn(Connection conn, String table, String column) throws SQLException {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
      while (rs.next()) {
        if (column.equalsIgnoreCase(rs.getString("name"))) {
          return true;
        }
      }
    }
    return false;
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

  private static ActionResult rejectedResult(String reason) {
    return new ActionResult(false, reason == null ? "rejected" : reason, Map.of());
  }
}
