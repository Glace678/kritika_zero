/* 【模块职责】提供契约、幸运数字、必杀技、侍从及未覆盖 UI2 面板的 SQLite 持久化服务。
 * 【上游入口与下游输出】供路由层调用 handlePacket 或直接调用各子域方法，输出结构化回执与查询快照。
 * 【线程模型与不变量】所有写操作走 WriteTxn(BEGIN IMMEDIATE)；榜单实时聚合自 SQLite，杜绝硬编码假值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】勿采信客户端越界量表或重复举报；新增动作须维护幂等与上限校验。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;

public final class ContractAndLuckyService {
  public static final int OP_CONTRACT_EXPIRED = 0x29DA;
  public static final int OP_CONTRACT_REMOVE = 0xDC79;
  public static final int OP_ITEM_PERIOD_EXPIRED = 0xBA83;
  public static final int OP_ITEM_PERIOD_REMOVE = 0x6CB3;

  public static final int OP_LUCKY_CHANGE_NUMBER = 0x1D57;
  public static final int OP_LUCKY_DRAW = 0x244C;
  public static final int OP_LUCKY_DRAW_LANTERN = 0x42CB;
  public static final int OP_LUCKY_EVENT_EXPIRED = 0x57F3;
  public static final int OP_LUCKY_RANK_INFO = 0x59DC;
  public static final int OP_LUCKY_FIX_AFFIX = 0xC15E;
  public static final int OP_LUCKY_LANTERN_RANK = 0xCA27;
  public static final int OP_LUCKY_REROLL_AFFIX = 0xCD42;

  public static final String EVENT_KEY_LUCKY_NUMBERS = "lucky_numbers";
  public static final String DEFAULT_DRAW_TOKEN_ID = "Event_LuckyNumbers_Token";
  public static final String DEFAULT_LANTERN_TOKEN_ID = "Event_LuckyLantern_Token";
  public static final String DEFAULT_FIX_AFFIX_TOKEN_ID = "Event_LuckyAffix_LockToken";
  public static final String DEFAULT_REROLL_AFFIX_TOKEN_ID = "Event_LuckyAffix_RerollToken";
  public static final String DEFAULT_DRAW_REWARD_ITEM_ID = "Event_LuckyNumbers_Reward_Box";
  public static final String DEFAULT_LANTERN_REWARD_ITEM_ID = "Event_LuckyLantern_Reward_Box";
  public static final int AFFIX_SLOT_COUNT = 4;
  private static final int AFFIX_ALL_MASK = (1 << AFFIX_SLOT_COUNT) - 1;
  private static final int LUCKY_RANK_TYPE16 = OpcodeHash.hash16("Apple::LuckyNumbersRankInfo");
  private static final int LUCKY_LANTERN_RANK_TYPE16 = OpcodeHash.hash16("Apple::LuckyLanternRankInfo");
  private static final int LUCKY_HISTORY_TYPE16 = OpcodeHash.hash16("Apple::LuckyNumbersHistoryInfo");
  private static final int LUCKY_LANTERN_RESULT_TYPE16 = OpcodeHash.hash16("Apple::LuckyLanternDrawResult");
  private static final Map<Database, Boolean> SCHEMA_READY =
      Collections.synchronizedMap(new WeakHashMap<>());

  public static final int OP_DEADLY_FULL_GAUGE = 0x7F54;
  public static final int OP_DEADLY_MODE_CHANGE = 0x4DF6;
  public static final int OP_SERVANT_RIDE = 0xA027;
  public static final int OP_SERVANT_RIDE_VEHICLE = 0x1089;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_CONTRACT_EXPIRED, OP_CONTRACT_REMOVE, OP_ITEM_PERIOD_EXPIRED, OP_ITEM_PERIOD_REMOVE,
      OP_LUCKY_CHANGE_NUMBER, OP_LUCKY_DRAW, OP_LUCKY_DRAW_LANTERN, OP_LUCKY_EVENT_EXPIRED,
      OP_LUCKY_RANK_INFO, OP_LUCKY_FIX_AFFIX, OP_LUCKY_LANTERN_RANK, OP_LUCKY_REROLL_AFFIX,
      OP_DEADLY_FULL_GAUGE, OP_DEADLY_MODE_CHANGE, OP_SERVANT_RIDE, OP_SERVANT_RIDE_VEHICLE);

  public static final int MAX_LUCKY_DRAWS = 100;
  public static final int MAX_LANTERN_DRAWS = 100;
  private static final int MAX_SCORE_HEADROOM = Integer.MAX_VALUE - 200;

  public record ActionResult(boolean accepted, String reason, Map<String, Object> fields) {}
  public record ContractRow(String contractId, String kind, String status, long expiresAt) {}
  public record LuckyRankRow(int rank, long characterId, int score, int drawCount, int lastNumber) {}
  public record CardPanelState(int totalTypes, int totalCards, int pendingRedraws,
      List<Phase9CollectionActivities.CardRecord> cards) {}
  public record UserReportRow(long reportId, long reporterId, String targetName, int category, String status) {}
  public record CashInputRow(long inputId, long characterId, String productKey, String inputCode,
      int quantity, String status) {}
  private record LuckyRow(int eventActive, int drawCount, int lanternDraws,
      int score, int lanternScore, int affixFixed, int affixSeed) {}

  private ContractAndLuckyService() {}

  public static boolean supports(int opcode) { return SUPPORTED_OPCODES.contains(opcode); }

  public static boolean isLuckyOpcode(int opcode) {
    return ContractLuckyEngine.isLuckyOpcode(opcode);
  }

  public static List<P12EconomyService.LuckyRankEntry> loadLuckyLeaderboard(
      Database db, boolean lantern, int limit) throws SQLException {
    return ContractLuckyEngine.loadLeaderboard(db, lantern, limit);
  }

  static boolean handleWave2Lucky(
      Database db, int characterId, Packet packet, Map<String, Object> overrides) {
    if (packet == null || !isLuckyOpcode(packet.opcode())) {
      return false;
    }
    if (db == null || characterId <= 0) {
      overrides.put("Result", 1);
      return true;
    }
    try {
      ActionResult res =
          ContractLuckyEngine.handleWave2Packet(
              db, characterId, packet, System.currentTimeMillis() / 1000L);
      overrides.put("Result", res.accepted() ? 0 : 1);
      overrides.putAll(res.fields());
      return true;
    } catch (SQLException failure) {
      throw new IllegalStateException(
          "ContractAndLuckyService failed for lucky opcode=0x"
              + Integer.toHexString(packet.opcode()),
          failure);
    }
  }

  public static void ensureSchema(Database db) throws SQLException {
    if (Boolean.TRUE.equals(SCHEMA_READY.get(db))) {
      return;
    }
    synchronized (SCHEMA_READY) {
      if (Boolean.TRUE.equals(SCHEMA_READY.get(db))) {
        return;
      }
      try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
        ensureSchema(conn);
        tx.commit();
      }
      SCHEMA_READY.put(db, Boolean.TRUE);
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    ContractAndLuckySchema.ensure(conn);
    ensureLuckyExtensions(conn);
  }

  private static void ensureLuckyExtensions(Connection conn) throws SQLException {
    addColumnIfMissing(conn, "e2_lucky_state", "affix_lock_mask", "INTEGER NOT NULL DEFAULT 0");
    addColumnIfMissing(conn, "e2_lucky_state", "affix_slots", "TEXT NOT NULL DEFAULT ''");
    addColumnIfMissing(conn, "e2_lucky_state", "reroll_count", "INTEGER NOT NULL DEFAULT 0");
    addColumnIfMissing(conn, "e2_lucky_state", "reward_reroll_count", "INTEGER NOT NULL DEFAULT 0");
    addColumnIfMissing(conn, "e2_lucky_state", "jackpot_flags", "INTEGER NOT NULL DEFAULT 0");
    addColumnIfMissing(conn, "e2_lucky_state", "lantern_success_counts", "TEXT NOT NULL DEFAULT '0,0,0,0'");
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS e2_lucky_history ("
          + "history_id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
          + " kind TEXT NOT NULL, drawn_number INTEGER NOT NULL, success_tier INTEGER NOT NULL DEFAULT 0,"
          + " reward_item_id TEXT NOT NULL DEFAULT '', reward_qty INTEGER NOT NULL DEFAULT 0,"
          + " reward_gold INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS e2_lucky_config ("
          + "config_key TEXT PRIMARY KEY, token_item_id TEXT NOT NULL, token_cost INTEGER NOT NULL DEFAULT 1,"
          + " reward_item_id TEXT NOT NULL DEFAULT '', reward_qty INTEGER NOT NULL DEFAULT 1,"
          + " reward_gold INTEGER NOT NULL DEFAULT 0)");
    }
  }

  private static void addColumnIfMissing(Connection conn, String table, String column, String def)
      throws SQLException {
    if (!TradeModels.columnExists(conn, table, column)) {
      try (Statement st = conn.createStatement()) {
        st.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + def);
      }
    }
  }

  public static ActionResult handlePacket(Database db, long characterId, Packet packet, long nowEpoch)
      throws SQLException {
    if (characterId <= 0L || packet == null || !supports(packet.opcode())) {
      return new ActionResult(false, "unsupported", Map.of());
    }
    int op = packet.opcode();
    if (ContractLuckyEngine.isLuckyOpcode(op)) {
      return ContractLuckyEngine.handleWave2Packet(db, characterId, packet, nowEpoch);
    }
    PacketReader r = new PacketReader(packet.body() == null ? new byte[0] : packet.body());
    if (op == OP_CONTRACT_EXPIRED || op == OP_CONTRACT_REMOVE
        || op == OP_ITEM_PERIOD_EXPIRED || op == OP_ITEM_PERIOD_REMOVE) {
      if (r.remaining() == 0) {
        return new ActionResult(false, "invalid_contract", Map.of());
      }
      String id = readBoundedText(r);
      if (id.isEmpty()) {
        return new ActionResult(false, "invalid_contract", Map.of());
      }
      return handleContractOp(db, characterId, op, id, nowEpoch);
    }
    if (op == OP_DEADLY_FULL_GAUGE || op == OP_DEADLY_MODE_CHANGE) {
      int v1 = r.remaining() >= 4 ? (int) r.u32() : 0;
      int v2 = r.remaining() >= 4 ? (int) r.u32() : 100;
      return handleDeadlyOp(db, characterId, op, v1, v2, nowEpoch);
    }
    if (op == OP_SERVANT_RIDE || op == OP_SERVANT_RIDE_VEHICLE) {
      int vehicleHash = r.remaining() >= 4 ? (int) r.u32() : 0;
      boolean mount = r.remaining() >= 1 ? r.u8() != 0 : vehicleHash != 0;
      return handleServantOp(db, characterId, op, vehicleHash, mount, nowEpoch);
    }
    return new ActionResult(false, "unsupported", Map.of());
  }

  public static boolean createContract(Database db, long characterId, String contractId,
      String kind, long expiresAt, long nowEpoch) throws SQLException {
    return ContractStore.create(db, characterId, contractId, kind, expiresAt, nowEpoch);
  }

  public static ActionResult handleContractOp(Database db, long characterId, int opcode,
      String contractId, long nowEpoch) throws SQLException {
    return ContractStore.transition(db, characterId, opcode, contractId, nowEpoch);
  }

  public static List<ContractRow> listContracts(Database db, long characterId, long nowEpoch) throws SQLException {
    return ContractStore.list(db, characterId, nowEpoch);
  }

  private record LuckyActionCfg(
      String tokenItemId, int tokenCost, String rewardItemId, int rewardQty, long rewardGold) {}

  private record AffixState(
      int[] slots, int lockMask, int rerollCount, int rewardRerollCount, int jackpotFlags) {}

  public static ActionResult handleLuckyOp(
      Database db, long characterId, int opcode, int arg, long nowEpoch) throws SQLException {
    if (characterId <= 0L) {
      return new ActionResult(false, "invalid_character", Map.of("Result", 1));
    }
    long nowMillis = toEpochMillis(nowEpoch);
    if (opcode == OP_LUCKY_RANK_INFO || opcode == OP_LUCKY_LANTERN_RANK) {
      return queryLuckyRank(db, opcode == OP_LUCKY_LANTERN_RANK, nowMillis);
    }
    ensureSchema(db);
    if (opcode != OP_LUCKY_EVENT_EXPIRED
        && !P12EventConfigStore.isEventActive(new P12WaveStateDao(db), EVENT_KEY_LUCKY_NUMBERS, nowMillis)) {
      return new ActionResult(false, "event_expired", Map.of("Result", 1, "EventActive", false));
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      exec(conn, "INSERT OR IGNORE INTO e2_lucky_state(character_id,updated_at) VALUES(?,?)",
          characterId, nowEpoch);
      LuckyRow row = loadLuckyRow(conn, characterId);
      if (opcode == OP_LUCKY_EVENT_EXPIRED) {
        if (row.eventActive() != 1) {
          return new ActionResult(true, "already_expired", Map.of("Result", 0, "EventActive", false));
        }
        exec(conn, "UPDATE e2_lucky_state SET event_active=0,updated_at=? WHERE character_id=? AND event_active=1",
            nowEpoch, characterId);
        tx.commit();
        return new ActionResult(true, "expired", Map.of("Result", 0, "EventActive", false));
      }
      if (row.eventActive() != 1) {
        return new ActionResult(false, "event_expired", Map.of("Result", 1, "EventActive", false));
      }
      ActionResult result = applyLuckyTx(conn, characterId, opcode, arg, row, nowEpoch);
      if (result.accepted()) {
        tx.commit();
      }
      return result;
    }
  }

  private static ActionResult queryLuckyRank(Database db, boolean lantern, long nowMillis)
      throws SQLException {
    boolean active = P12EventConfigStore.isEventActive(
        new P12WaveStateDao(db), EVENT_KEY_LUCKY_NUMBERS, nowMillis);
    List<LuckyRankRow> board = luckyLeaderboard(db, lantern, 20);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Result", 0);
    out.put("SyncUI", active);
    out.put(lantern ? "LuckyLanternRanks" : "LuckyNumbersRanks", encodeRankPayload(db, board, lantern));
    out.put("Rows", board);
    out.put("Count", board.size());
    return new ActionResult(true, "rank", out);
  }

  private static ActionResult applyLuckyTx(
      Connection conn, long characterId, int op, int arg, LuckyRow row, long nowEpoch) throws SQLException {
    if (op == OP_LUCKY_CHANGE_NUMBER) {
      int num = Math.max(1, Math.min(99, arg));
      int updated = exec(conn, "UPDATE e2_lucky_state SET lucky_number=?,updated_at=? WHERE character_id=? AND event_active=1",
          num, nowEpoch, characterId);
      if (updated != 1) {
        return new ActionResult(false, "event_expired", Map.of("Result", 1, "EventActive", false));
      }
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("Result", 0);
      out.put("Number", num);
      out.put("LuckyNumbersRanks", encodeRankPayloadInTx(conn, false, 20));
      return new ActionResult(true, "ok", out);
    }
    if (op == OP_LUCKY_DRAW || op == OP_LUCKY_DRAW_LANTERN) {
      return applyLuckyDrawTx(conn, characterId, op, row, nowEpoch);
    }
    return applyAffixTx(conn, characterId, op, arg, nowEpoch);
  }

  private static ActionResult applyLuckyDrawTx(
      Connection conn, long characterId, int op, LuckyRow row, long nowEpoch) throws SQLException {
    boolean lantern = op == OP_LUCKY_DRAW_LANTERN;
    int draws = lantern ? row.lanternDraws() : row.drawCount();
    int maxDraws = lantern ? MAX_LANTERN_DRAWS : MAX_LUCKY_DRAWS;
    if (draws >= maxDraws) {
      return new ActionResult(
          false, "draw_limit_reached", Map.of("Result", 1, "DrawCount", draws, "MaxDraws", maxDraws));
    }
    int score = lantern ? row.lanternScore() : row.score();
    if (score > MAX_SCORE_HEADROOM) {
      return new ActionResult(false, "score_overflow", Map.of("Result", 1));
    }
    LuckyActionCfg cfg = loadLuckyConfig(conn, lantern ? "LANTERN" : "DRAW");
    if (!consumeTokenInTx(conn, characterId, cfg)) {
      return new ActionResult(false, "insufficient_token", Map.of("Result", 1));
    }
    int seed = row.drawCount() + row.lanternDraws();
    int roll = deterministicRoll(characterId, seed, op);
    int drawn = (roll % 99) + 1;
    int myNum = readInt(conn, "SELECT lucky_number FROM e2_lucky_state WHERE character_id=?", characterId);
    int tier;
    if (lantern) {
      tier = (roll % 4) + 1;
    } else {
      tier = drawn == myNum ? 2 : 1;
    }
    int gain = 10 + (roll % 90) + (drawn == myNum ? 100 : 0);
    String sql = lantern
        ? "UPDATE e2_lucky_state SET lantern_draws=lantern_draws+1,lantern_score=lantern_score+?,updated_at=?"
            + " WHERE character_id=? AND event_active=1 AND lantern_draws<? AND lantern_score<=?"
        : "UPDATE e2_lucky_state SET draw_count=draw_count+1,score=score+?,updated_at=?"
            + " WHERE character_id=? AND event_active=1 AND draw_count<? AND score<=?";
    if (exec(conn, sql, gain, nowEpoch, characterId, maxDraws, MAX_SCORE_HEADROOM) != 1) {
      return new ActionResult(
          false, "draw_limit_reached", Map.of("Result", 1, "DrawCount", draws, "MaxDraws", maxDraws));
    }
    int[] lanternCounts = lantern ? incrementLanternCounts(conn, characterId, tier - 1, nowEpoch) : new int[4];
    long goldReward = cfg.rewardGold() * tier;
    exec(conn, "INSERT INTO e2_lucky_history(character_id,kind,drawn_number,success_tier,"
        + "reward_item_id,reward_qty,reward_gold,created_at) VALUES(?,?,?,?,?,?,?,?)",
        characterId, lantern ? "LANTERN" : "DRAW", drawn, tier, cfg.rewardItemId(),
        cfg.rewardQty(), goldReward, nowEpoch);
    Map<String, Object> out = new LinkedHashMap<>();
    if (!grantRewardInTx(conn, characterId, cfg.rewardItemId(), cfg.rewardQty(), goldReward, out)) {
      return new ActionResult(false, "inventory_full", Map.of("Result", 1));
    }
    populateDrawReply(conn, characterId, lantern, drawn, gain, lanternCounts, out);
    return new ActionResult(true, "ok", out);
  }

  private static void populateDrawReply(Connection conn, long characterId, boolean lantern,
      int drawn, int gain, int[] lanternCounts, Map<String, Object> out) throws SQLException {
    out.put("Result", 0);
    out.put("Gain", gain);
    out.put("DrawnNumber", drawn);
    if (lantern) {
      int draws = readInt(conn, "SELECT lantern_draws FROM e2_lucky_state WHERE character_id=?", characterId);
      int score = readInt(conn, "SELECT lantern_score FROM e2_lucky_state WHERE character_id=?", characterId);
      out.put("Score", score);
      out.put("LuckyCount", draws);
      out.put("SuccessCounts", encodeU32Array(lanternCounts));
      out.put("DrawResults", encodeHistoryPayload(conn, characterId, "LANTERN", LUCKY_LANTERN_RESULT_TYPE16));
      out.put("Ranks", encodeRankPayloadInTx(conn, true, 20));
      return;
    }
    int score = readInt(conn, "SELECT score FROM e2_lucky_state WHERE character_id=?", characterId);
    out.put("Score", score);
    out.put("Numbers", encodeU32Array(new int[] {drawn}));
    out.put("LuckyNumbersHistroys", encodeHistoryPayload(conn, characterId, "DRAW", LUCKY_HISTORY_TYPE16));
    out.put("LuckyNumbersRanks", encodeRankPayloadInTx(conn, false, 20));
  }

  private static ActionResult applyAffixTx(
      Connection conn, long characterId, int op, int arg, long nowEpoch) throws SQLException {
    AffixState state = loadAffixState(conn, characterId);
    if (op == OP_LUCKY_FIX_AFFIX) {
      int nextMask = arg == 0 ? 0 : resolveLockMask(arg);
      if (nextMask != 0 && nextMask == state.lockMask()) {
        return new ActionResult(
            false,
            "affix_already_fixed",
            Map.of("Result", 1, "IsFixed", true, "AffixSeed", state.slots()[0]));
      }
      if (nextMask != 0 && !consumeTokenInTx(conn, characterId, loadLuckyConfig(conn, "FIX_AFFIX"))) {
        return new ActionResult(false, "insufficient_token", Map.of("Result", 1));
      }
      saveAffixState(conn, characterId, state.slots(), nextMask, state.rerollCount(),
          state.rewardRerollCount(), state.jackpotFlags(), nowEpoch);
      return buildAffixReply(false, arg, state.slots(), nextMask, state.rerollCount(),
          state.rewardRerollCount(), state.jackpotFlags(), nowEpoch);
    }
    if ((state.lockMask() & AFFIX_ALL_MASK) == AFFIX_ALL_MASK) {
      return new ActionResult(false, "all_slots_locked", Map.of("Result", 1));
    }
    if (!consumeTokenInTx(conn, characterId, loadLuckyConfig(conn, "REROLL_AFFIX"))) {
      return new ActionResult(false, "insufficient_token", Map.of("Result", 1));
    }
    int nextReroll = state.rerollCount() + 1;
    int nextRewardReroll = state.rewardRerollCount() + (nextReroll % 3 == 0 ? 1 : 0);
    int nextJackpot = state.jackpotFlags() | (nextReroll >= 3 ? 2 : 0);
    int[] nextSlots = rerollUnlockedSlots(characterId, state.slots(), state.lockMask(), nextReroll, arg);
    saveAffixState(conn, characterId, nextSlots, state.lockMask(), nextReroll,
        nextRewardReroll, nextJackpot, nowEpoch);
    return buildAffixReply(true, arg, nextSlots, state.lockMask(), nextReroll,
        nextRewardReroll, nextJackpot, nowEpoch);
  }

  private static ActionResult buildAffixReply(boolean reroll, int arg, int[] slots, int lockMask,
      int rerollCount, int rewardRerollCount, int jackpotFlags, long nowEpoch) {
    long updateTime = toEpochMillis(nowEpoch) * 1000L;
    boolean isFixed = lockMask != 0;
    Map<String, Object> boardInfo = new LinkedHashMap<>();
    boardInfo.put("IsFixed", isFixed);
    boardInfo.put("RerollCount", rerollCount);
    boardInfo.put("RewardRerollCount", rewardRerollCount);
    boardInfo.put("LockMask", lockMask);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("Result", 0);
    out.put("BoardInfo", boardInfo);
    out.put("IsFixed", isFixed);
    out.put("IsReceiveBothJackpot", (jackpotFlags & 1) != 0);
    out.put("IsReceiveStageJackpot", (jackpotFlags & 2) != 0);
    out.put("IsReceiveLevelJackpot", (jackpotFlags & 4) != 0);
    out.put("RerollCount", rerollCount);
    out.put("RewardRerollCount", rewardRerollCount);
    out.put("UpdateTime", updateTime);
    out.put("AffixLockMask", lockMask);
    out.put("AffixSeed", slots[0]);
    out.put("AffixSlots", List.of(slots[0], slots[1], slots[2], slots[3]));
    if (reroll) {
      out.put("Type", arg > 0 ? arg : 1);
      out.put("BoardData", encodeAffixBoardMap(slots, lockMask));
      out.put("RewardData", encodeAffixRewardMap(rerollCount, rewardRerollCount, jackpotFlags));
    }
    return new ActionResult(true, "ok", out);
  }

  private static LuckyActionCfg loadLuckyConfig(Connection conn, String key) throws SQLException {
    String sql = "SELECT token_item_id,token_cost,reward_item_id,reward_qty,reward_gold"
        + " FROM e2_lucky_config WHERE config_key=? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, key);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          return new LuckyActionCfg(rs.getString(1), Math.max(1, rs.getInt(2)),
              rs.getString(3), Math.max(0, rs.getInt(4)), Math.max(0L, rs.getLong(5)));
        }
      }
    }
    return switch (key) {
      case "LANTERN" -> new LuckyActionCfg(DEFAULT_LANTERN_TOKEN_ID, 1, DEFAULT_LANTERN_REWARD_ITEM_ID, 1, 1500L);
      case "FIX_AFFIX" -> new LuckyActionCfg(DEFAULT_FIX_AFFIX_TOKEN_ID, 1, "", 0, 0L);
      case "REROLL_AFFIX" -> new LuckyActionCfg(DEFAULT_REROLL_AFFIX_TOKEN_ID, 1, "", 0, 0L);
      default -> new LuckyActionCfg(DEFAULT_DRAW_TOKEN_ID, 1, DEFAULT_DRAW_REWARD_ITEM_ID, 1, 1000L);
    };
  }

  private static boolean consumeTokenInTx(Connection conn, long characterId, LuckyActionCfg cfg)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "character_inventory")) {
      return false;
    }
    try {
      if (RewardInventory.count(conn, characterId, cfg.tokenItemId()) < cfg.tokenCost()) {
        return false;
      }
      RewardInventory.remove(conn, characterId, cfg.tokenItemId(), cfg.tokenCost());
      return true;
    } catch (IllegalArgumentException missing) {
      return false;
    } catch (SQLException failure) {
      throw failure;
    } catch (Exception failure) {
      throw new SQLException("Lucky token consumption failed: " + cfg.tokenItemId(), failure);
    }
  }

  private static boolean grantRewardInTx(Connection conn, long characterId, String itemId, int qty,
      long gold, Map<String, Object> out) throws SQLException {
    if (itemId != null && !itemId.isBlank() && qty > 0 && hasItemInfo(conn, itemId)) {
      try {
        List<FeatureDb.InventoryChange> changes = RewardInventory.give(conn, characterId, itemId, qty);
        out.put(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY, changes);
        out.put(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY, Boolean.TRUE);
      } catch (RewardInventory.Full full) {
        return false;
      } catch (SQLException failure) {
        throw failure;
      } catch (Exception failure) {
        throw new SQLException("Lucky reward grant failed: " + itemId, failure);
      }
    }
    if (gold > 0L && TradeModels.columnExists(conn, "game_character", "gold")) {
      exec(conn, "UPDATE game_character SET gold = gold + ? WHERE id = ?", gold, characterId);
      out.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
    }
    return true;
  }

  private static boolean hasItemInfo(Connection conn, String itemId) throws SQLException {
    if (!TradeModels.tableExists(conn, "ItemInfo") || !TradeModels.tableExists(conn, "inventory_tab_map")) {
      return false;
    }
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM ItemInfo WHERE Id=? LIMIT 1")) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static AffixState loadAffixState(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT affix_slots,affix_lock_mask,reroll_count,reward_reroll_count,jackpot_flags"
        + " FROM e2_lucky_state WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new AffixState(defaultAffixSlots(characterId), 0, 0, 0, 0);
        }
        int[] slots = parseSlotCsv(rs.getString(1), characterId);
        return new AffixState(slots, rs.getInt(2) & AFFIX_ALL_MASK, rs.getInt(3), rs.getInt(4), rs.getInt(5));
      }
    }
  }

  private static void saveAffixState(Connection conn, long characterId, int[] slots, int lockMask,
      int rerollCount, int rewardRerollCount, int jackpotFlags, long nowEpoch) throws SQLException {
    int fixed = lockMask != 0 ? 1 : 0;
    exec(conn, "UPDATE e2_lucky_state SET affix_fixed=?,affix_lock_mask=?,affix_slots=?,"
        + "affix_seed=?,reroll_count=?,reward_reroll_count=?,jackpot_flags=?,updated_at=?"
        + " WHERE character_id=?",
        fixed, lockMask, joinInts(slots), slots[0], rerollCount, rewardRerollCount,
        jackpotFlags, nowEpoch, characterId);
  }

  private static int[] rerollUnlockedSlots(
      long characterId, int[] current, int lockMask, int rerollCount, int arg) {
    int[] next = current.clone();
    for (int i = 0; i < AFFIX_SLOT_COUNT; i++) {
      if ((lockMask & (1 << i)) != 0) {
        continue;
      }
      int candidate = 1001 + (deterministicRoll(characterId, rerollCount * 37 + i * 13 + arg, OP_LUCKY_REROLL_AFFIX) % 90);
      next[i] = candidate == current[i] ? candidate + 1 : candidate;
    }
    return next;
  }

  private static int resolveLockMask(int arg) {
    int mask = arg & AFFIX_ALL_MASK;
    return mask == 0 ? 1 : mask;
  }

  private static int[] defaultAffixSlots(long characterId) {
    int[] slots = new int[AFFIX_SLOT_COUNT];
    for (int i = 0; i < AFFIX_SLOT_COUNT; i++) {
      slots[i] = 1001 + (deterministicRoll(characterId, i + 1, OP_LUCKY_FIX_AFFIX) % 90);
    }
    return slots;
  }

  private static int[] parseSlotCsv(String csv, long characterId) {
    if (csv == null || csv.isBlank()) {
      return defaultAffixSlots(characterId);
    }
    String[] parts = csv.split(",");
    if (parts.length != AFFIX_SLOT_COUNT) {
      return defaultAffixSlots(characterId);
    }
    int[] slots = new int[AFFIX_SLOT_COUNT];
    for (int i = 0; i < AFFIX_SLOT_COUNT; i++) {
      slots[i] = Integer.parseInt(parts[i].trim());
    }
    return slots;
  }

  private static int[] incrementLanternCounts(Connection conn, long characterId, int idx, long nowEpoch)
      throws SQLException {
    int[] counts = new int[4];
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT lantern_success_counts FROM e2_lucky_state WHERE character_id=?")) {
      ps.setLong(1, characterId);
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
    exec(conn, "UPDATE e2_lucky_state SET lantern_success_counts=?,updated_at=? WHERE character_id=?",
        joinInts(counts), nowEpoch, characterId);
    return counts;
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

  private static ContainerPayload encodeU32Array(int[] values) {
    List<byte[]> items = new ArrayList<>(values.length);
    for (int v : values) {
      items.add(new PacketWriter().u32(v).toByteArray());
    }
    return ContainerPayload.arrayOf(items, 0);
  }

  private static ContainerPayload encodeHistoryPayload(
      Connection conn, long characterId, String kind, int elemType16) throws SQLException {
    List<byte[]> items = new ArrayList<>();
    String sql = "SELECT history_id,drawn_number,success_tier,created_at FROM e2_lucky_history"
        + " WHERE character_id=? AND kind=? ORDER BY history_id DESC LIMIT 20";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, kind);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          items.add(new PacketWriter().u64(rs.getLong(1)).u32(rs.getInt(2))
              .u32(rs.getInt(3)).u64(rs.getLong(4)).toByteArray());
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

  private static ContainerPayload encodeAffixRewardMap(int rerollCount, int rewardRerollCount, int jackpotFlags) {
    List<Map.Entry<byte[], byte[]>> entries = List.of(
        Map.entry(new PacketWriter().u32(1).toByteArray(), new PacketWriter().u32(rerollCount).toByteArray()),
        Map.entry(new PacketWriter().u32(2).toByteArray(), new PacketWriter().u32(rewardRerollCount).toByteArray()),
        Map.entry(new PacketWriter().u32(3).toByteArray(), new PacketWriter().u32(jackpotFlags).toByteArray()));
    return ContainerPayload.mapOf(entries);
  }

  private static ContainerPayload encodeRankPayload(Database db, List<LuckyRankRow> board, boolean lantern)
      throws SQLException {
    if (board.isEmpty()) {
      return ContainerPayload.arrayOf(List.of(), 0);
    }
    try (Connection conn = db.open()) {
      return encodeRankEntries(conn, board, lantern);
    }
  }

  private static ContainerPayload encodeRankPayloadInTx(Connection conn, boolean lantern, int limit)
      throws SQLException {
    List<LuckyRankRow> board = queryLeaderboard(conn, lantern, limit);
    return board.isEmpty() ? ContainerPayload.arrayOf(List.of(), 0) : encodeRankEntries(conn, board, lantern);
  }

  private static ContainerPayload encodeRankEntries(Connection conn, List<LuckyRankRow> board, boolean lantern)
      throws SQLException {
    boolean hasChar = TradeModels.tableExists(conn, "game_character");
    int type16 = lantern ? LUCKY_LANTERN_RANK_TYPE16 : LUCKY_RANK_TYPE16;
    List<byte[]> items = new ArrayList<>(board.size());
    for (LuckyRankRow row : board) {
      String name = hasChar ? readCharacterName(conn, row.characterId()) : "";
      items.add(new PacketWriter().u32(row.rank()).u64(row.characterId())
          .bytes(RoleListBuilder.wstr(name)).u32(row.drawCount()).u32(row.score()).toByteArray());
    }
    return ContainerPayload.arrayOf(items, type16);
  }

  private static String readCharacterName(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT name FROM game_character WHERE id=? LIMIT 1")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getString(1) != null ? rs.getString(1) : "";
      }
    }
  }

  private static LuckyRow loadLuckyRow(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT event_active,draw_count,lantern_draws,score,lantern_score,affix_fixed,affix_seed"
        + " FROM e2_lucky_state WHERE character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Lucky state missing after insert");
        }
        return new LuckyRow(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6), rs.getInt(7));
      }
    }
  }

  public static List<LuckyRankRow> luckyLeaderboard(Database db, boolean lantern, int limit)
      throws SQLException {
    try (Connection conn = db.open()) {
      return queryLeaderboard(conn, lantern, limit);
    }
  }

  private static List<LuckyRankRow> queryLeaderboard(Connection conn, boolean lantern, int limit)
      throws SQLException {
    if (limit <= 0 || !TradeModels.tableExists(conn, "e2_lucky_state")) {
      return List.of();
    }
    String scoreCol = lantern ? "lantern_score" : "score";
    String drawCol = lantern ? "lantern_draws" : "draw_count";
    String sql = "SELECT character_id," + scoreCol + "," + drawCol + ",lucky_number FROM e2_lucky_state"
        + " WHERE " + drawCol + ">0 ORDER BY " + scoreCol + " DESC, updated_at ASC, character_id ASC LIMIT ?";
    try (var query = conn.prepareStatement(sql)) {
      query.setInt(1, limit);
      return rankedRows(query);
    }
  }

  private static List<LuckyRankRow> rankedRows(PreparedStatement query) throws SQLException {
    var leaderboard = new ArrayList<LuckyRankRow>();
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        leaderboard.add(new LuckyRankRow(leaderboard.size() + 1, rows.getLong(1),
            rows.getInt(2), rows.getInt(3), rows.getInt(4)));
      }
    }
    return List.copyOf(leaderboard);
  }

  public static ActionResult handleDeadlyOp(
      Database db, long characterId, int opcode, int value, int maxPoint, long nowEpoch)
      throws SQLException {
    int safeMax = Math.max(1, Math.min(1000, maxPoint));
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      exec(conn, "INSERT OR IGNORE INTO e2_deadly_skill_state(character_id,max_point,updated_at) VALUES(?,?,?)",
          characterId, safeMax, nowEpoch);
      if (opcode == OP_DEADLY_FULL_GAUGE) {
        int clamped = Math.max(0, Math.min(safeMax, value));
        exec(conn, "UPDATE e2_deadly_skill_state SET gauge_point=?,max_point=?,updated_at=? WHERE character_id=?",
            clamped, safeMax, nowEpoch, characterId);
        tx.commit();
        return new ActionResult(true, "gauge", Map.of("GaugePoint", clamped, "MaxPoint", safeMax));
      }
      int active = value != 0 ? 1 : 0;
      exec(conn, "UPDATE e2_deadly_skill_state SET mode_active=?,updated_at=? WHERE character_id=?",
          active, nowEpoch, characterId);
      tx.commit();
      return new ActionResult(true, "mode", Map.of("Activated", active == 1));
    }
  }

  public static ActionResult handleServantOp(
      Database db, long characterId, int opcode, int vehicleHash, boolean mount, long nowEpoch)
      throws SQLException {
    if (characterId <= 0L) {
      return new ActionResult(false, "invalid_character", Map.of());
    }
    if (opcode == OP_SERVANT_RIDE) {
      return new ActionResult(false, "use_authoritative_servant_service", Map.of());
    }
    if (mount && vehicleHash <= 0) {
      return new ActionResult(false, "invalid_vehicle", Map.of());
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      if (!requireCharacterIfTablePresent(conn, characterId)) {
        return new ActionResult(false, "unknown_character", Map.of());
      }
      if (mount && opcode == OP_SERVANT_RIDE
          && TradeModels.tableExists(conn, "character_inventory")
          && !hasServantOwnership(conn, characterId, vehicleHash)) {
        return new ActionResult(false, "servant_not_owned", Map.of());
      }
      ensureSchema(conn);
      int mounted = mount ? 1 : 0;
      int storedHash = mount ? vehicleHash : 0;
      exec(conn, "INSERT INTO e2_servant_state(character_id,mounted,vehicle_hash,updated_at) VALUES(?,?,?,?)"
          + " ON CONFLICT(character_id) DO UPDATE SET mounted=excluded.mounted,"
          + "vehicle_hash=excluded.vehicle_hash,updated_at=excluded.updated_at",
          characterId, mounted, storedHash, nowEpoch);
      tx.commit();
      return new ActionResult(true, opcode == OP_SERVANT_RIDE_VEHICLE ? "vehicle" : "ride",
          Map.of("Mounted", mounted == 1, "VehicleHash", storedHash));
    }
  }

  private static boolean requireCharacterIfTablePresent(Connection conn, long characterId) throws SQLException {
    return !TradeModels.tableExists(conn, "game_character")
        || queryExists(conn, "SELECT 1 FROM game_character WHERE id=? LIMIT 1", characterId);
  }

  private static boolean hasServantOwnership(Connection conn, long characterId, int vehicleHash)
      throws SQLException {
    boolean ownedPet = TradeModels.tableExists(conn, "p19_pet_instance")
        && queryExists(conn, "SELECT 1 FROM p19_pet_instance WHERE character_id=? AND pet_serial=? LIMIT 1",
            characterId, vehicleHash);
    boolean ownedInv = queryExists(conn,
        "SELECT 1 FROM character_inventory WHERE character_id=? AND (item_serial=? OR item_row_id=?) LIMIT 1",
        characterId, vehicleHash, vehicleHash);
    boolean ownedCol = TradeModels.tableExists(conn, "p4_account_collection")
        && TradeModels.tableExists(conn, "game_character")
        && queryExists(conn,
            "SELECT 1 FROM p4_account_collection c JOIN game_character g ON g.account_id=c.account_id"
                + " WHERE g.id=? AND c.category IN ('SERVANT','PET','VEHICLE') AND c.collection_id=? LIMIT 1",
            characterId, String.valueOf(vehicleHash));
    return ownedPet || ownedInv || ownedCol;
  }

  public static CardPanelState queryCardPanels(Database db, long accountId) throws SQLException {
    List<Phase9CollectionActivities.CardRecord> cards = Phase9CollectionActivities.listCards(db, accountId);
    int totalCards = 0;
    for (var card : cards) {
      totalCards += card.count();
    }
    int pending;
    try (Connection conn = db.open()) {
      pending = TradeModels.tableExists(conn, "account_login_redraw_card")
          ? readInt(conn, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=? AND expiration_time IS NULL", accountId)
          : 0;
    }
    return new CardPanelState(cards.size(), totalCards, pending, cards);
  }

  public static ActionResult submitUserReport(Database db, long reporterId, String targetName,
      int category, String reason, long nowEpoch) throws SQLException {
    return PlayerSubmissionStore.report(db, reporterId, targetName, category, reason, nowEpoch);
  }

  public static ActionResult submitCashItemInput(Database db, long characterId, String productKey,
      String inputCode, int quantity, long nowEpoch) throws SQLException {
    return PlayerSubmissionStore.cashInput(db, characterId, productKey, inputCode, quantity, nowEpoch);
  }

  public static List<UserReportRow> listReports(Database db, long reporterId) throws SQLException {
    return PlayerSubmissionStore.reports(db, reporterId);
  }

  public static List<CashInputRow> listCashItemInputs(Database db, long characterId) throws SQLException {
    return PlayerSubmissionStore.cashInputs(db, characterId);
  }

  static int exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = bind(conn, sql, args)) {
      return ps.executeUpdate();
    }
  }

  private static boolean queryExists(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = bind(conn, sql, args); ResultSet rows = ps.executeQuery()) {
      return rows.next();
    }
  }

  private static int readInt(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = bind(conn, sql, args); ResultSet rows = ps.executeQuery()) {
      return rows.next() ? rows.getInt(1) : 0;
    }
  }

  private static PreparedStatement bind(Connection conn, String sql, Object... args) throws SQLException {
    PreparedStatement ps = conn.prepareStatement(sql);
    for (int index = 0; index < args.length; index++) {
      ps.setObject(index + 1, args[index]);
    }
    return ps;
  }

  private static int deterministicRoll(long characterId, int seed, int op) {
    try {
      byte[] in = (characterId + ":" + seed + ":" + op).getBytes(StandardCharsets.UTF_8);
      byte[] d = MessageDigest.getInstance("SHA-256").digest(in);
      return ((d[0] & 0x7F) << 24) | ((d[1] & 0xFF) << 16) | ((d[2] & 0xFF) << 8) | (d[3] & 0xFF);
    } catch (NoSuchAlgorithmException unreachable) {
      throw new IllegalStateException("SHA-256 unavailable", unreachable);
    }
  }

  private static String readBoundedText(PacketReader r) {
    int remaining = r.remaining();
    if (remaining <= 0 || remaining > 128) {
      return "";
    }
    byte[] buf = r.bytes(remaining);
    return new String(buf, StandardCharsets.UTF_8).replace("\0", "").trim();
  }
}
