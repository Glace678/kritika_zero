/* 【模块职责】提供契约、幸运数字、必杀技、侍从及未覆盖 UI2 面板的 SQLite 持久化服务。
 * 【上游入口与下游输出】供路由层调用 handlePacket 或直接调用各子域方法，输出结构化回执与查询快照。
 * 【线程模型与不变量】所有写操作走 WriteTxn(BEGIN IMMEDIATE)；榜单实时聚合自 SQLite，杜绝硬编码假值。
 * 【安全修改指南（供人类与轻量 AI 阅读）】勿采信客户端越界量表或重复举报；新增动作须维护幂等与上限校验。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EconomyWriteReplayGuard.VerifiedEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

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

  public record ActionResult(boolean accepted, String reason, Map<String, Object> fields) {}
  public record ContractRow(String contractId, String kind, String status, long expiresAt) {}
  public record LuckyRankRow(int rank, long characterId, int score, int drawCount, int lastNumber) {}
  public record CardPanelState(int totalTypes, int totalCards, int pendingRedraws,
      List<Phase9CollectionActivities.CardRecord> cards) {}
  public record UserReportRow(long reportId, long reporterId, String targetName, int category, String status) {}
  public record CashInputRow(long inputId, long characterId, String productKey, String inputCode,
      int quantity, String status) {}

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
    return handleWave2Lucky(db, characterId, packet, null, overrides);
  }

  static boolean handleWave2Lucky(
      Database db,
      int characterId,
      Packet packet,
      VerifiedEnvelope envelope,
      Map<String, Object> overrides) {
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
              db, characterId, packet, System.currentTimeMillis() / 1000L, envelope);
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
  }

  public static ActionResult handlePacket(Database db, long characterId, Packet packet, long nowEpoch)
      throws SQLException {
    return handlePacket(db, characterId, packet, nowEpoch, null);
  }

  static ActionResult handlePacket(
      Database db, long characterId, Packet packet, long nowEpoch, VerifiedEnvelope envelope)
      throws SQLException {
    if (characterId <= 0L || packet == null || !supports(packet.opcode())) {
      return new ActionResult(false, "unsupported", Map.of());
    }
    int op = packet.opcode();
    if (ContractLuckyEngine.isLuckyOpcode(op)) {
      return ContractLuckyEngine.handleWave2Packet(db, characterId, packet, nowEpoch, envelope);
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

  public static ActionResult handleLuckyOp(
      Database db, long characterId, int opcode, int arg, long nowEpoch) throws SQLException {
    if (characterId <= 0L) {
      return new ActionResult(false, "invalid_character", Map.of("Result", 1));
    }
    if (!ContractLuckyEngine.isLuckyOpcode(opcode)) {
      return new ActionResult(false, "unsupported", Map.of("Result", 1));
    }
    byte[] body;
    if (opcode == OP_LUCKY_CHANGE_NUMBER
        || opcode == OP_LUCKY_FIX_AFFIX
        || opcode == OP_LUCKY_REROLL_AFFIX) {
      body = new PacketWriter().u32(arg).toByteArray();
    } else {
      body = new byte[0];
    }
    return ContractLuckyEngine.handleWave2Packet(db, characterId, new Packet(opcode, body), nowEpoch);
  }

  public static List<LuckyRankRow> luckyLeaderboard(Database db, boolean lantern, int limit)
      throws SQLException {
    try (Connection conn = db.open()) {
      return queryLeaderboardInTx(conn, lantern, limit);
    }
  }

  static List<LuckyRankRow> queryLeaderboardInTx(Connection conn, boolean lantern, int limit)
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

  private static String readBoundedText(PacketReader r) {
    int remaining = r.remaining();
    if (remaining <= 0 || remaining > 128) {
      return "";
    }
    byte[] buf = r.bytes(remaining);
    return new String(buf, StandardCharsets.UTF_8).replace("\0", "").trim();
  }
}
