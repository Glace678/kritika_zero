/* 【模块职责】提供契约、幸运数字、必杀技、侍从、特殊攻击及未覆盖 UI2 面板的 SQLite 持久化服务。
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;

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

  public static final int OP_DEADLY_FULL_GAUGE = 0x7F54;
  public static final int OP_DEADLY_MODE_CHANGE = 0x4DF6;
  public static final int OP_SERVANT_RIDE = 0xA027;
  public static final int OP_SERVANT_RIDE_VEHICLE = 0x1089;
  public static final int OP_SPECIAL_ACTIVATE = 0x6AB1;
  public static final int OP_SPECIAL_INACTIVATE = 0x421F;
  public static final int OP_SPECIAL_START = 0x1B23;

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      OP_CONTRACT_EXPIRED, OP_CONTRACT_REMOVE, OP_ITEM_PERIOD_EXPIRED, OP_ITEM_PERIOD_REMOVE,
      OP_LUCKY_CHANGE_NUMBER, OP_LUCKY_DRAW, OP_LUCKY_DRAW_LANTERN, OP_LUCKY_EVENT_EXPIRED,
      OP_LUCKY_RANK_INFO, OP_LUCKY_FIX_AFFIX, OP_LUCKY_LANTERN_RANK, OP_LUCKY_REROLL_AFFIX,
      OP_DEADLY_FULL_GAUGE, OP_DEADLY_MODE_CHANGE, OP_SERVANT_RIDE, OP_SERVANT_RIDE_VEHICLE,
      OP_SPECIAL_ACTIVATE, OP_SPECIAL_INACTIVATE, OP_SPECIAL_START);

  public static final int MAX_LUCKY_DRAWS = 100;
  public static final int MAX_LANTERN_DRAWS = 100;
  private static final int MAX_SCORE_HEADROOM = Integer.MAX_VALUE - 100;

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
  private record SpecialRow(int active, int targetSerial, int triggerCount, long updatedAt) {}

  private ContractAndLuckyService() {}

  public static boolean supports(int opcode) { return SUPPORTED_OPCODES.contains(opcode); }
  public static void ensureSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      tx.commit();
    }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    ContractAndLuckySchema.ensure(conn);
  }

  public static ActionResult handlePacket(Database db, long characterId, Packet packet, long nowEpoch)
      throws SQLException {
    if (characterId <= 0L || packet == null || !supports(packet.opcode())) {
      return new ActionResult(false, "unsupported", Map.of());
    }
    PacketReader r = new PacketReader(packet.body() == null ? new byte[0] : packet.body());
    int op = packet.opcode();
    if (op == OP_CONTRACT_EXPIRED || op == OP_CONTRACT_REMOVE
        || op == OP_ITEM_PERIOD_EXPIRED || op == OP_ITEM_PERIOD_REMOVE) {
      String id = r.remaining() > 0 ? readBoundedText(r) : "default";
      return handleContractOp(db, characterId, op, id, nowEpoch);
    }
    if (op == OP_LUCKY_CHANGE_NUMBER || op == OP_LUCKY_DRAW || op == OP_LUCKY_DRAW_LANTERN
        || op == OP_LUCKY_EVENT_EXPIRED || op == OP_LUCKY_RANK_INFO || op == OP_LUCKY_FIX_AFFIX
        || op == OP_LUCKY_LANTERN_RANK || op == OP_LUCKY_REROLL_AFFIX) {
      int arg = r.remaining() >= 4 ? (int) r.u32() : 0;
      return handleLuckyOp(db, characterId, op, arg, nowEpoch);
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
    int targetSerial = r.remaining() >= 4 ? (int) r.u32() : 0;
    return handleSpecialAttackOp(db, characterId, op, targetSerial, nowEpoch);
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
      return new ActionResult(false, "invalid_character", Map.of());
    }
    if (opcode == OP_LUCKY_RANK_INFO || opcode == OP_LUCKY_LANTERN_RANK) {
      List<LuckyRankRow> board = luckyLeaderboard(db, opcode == OP_LUCKY_LANTERN_RANK, 20);
      return new ActionResult(true, "rank", Map.of("Rows", board, "Count", board.size()));
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      exec(conn, "INSERT OR IGNORE INTO e2_lucky_state(character_id,updated_at) VALUES(?,?)",
          characterId, nowEpoch);
      ActionResult result = applyLuckyTx(conn, characterId, opcode, arg, nowEpoch);
      if (result.accepted()) {
        tx.commit();
      }
      return result;
    }
  }

  private static ActionResult applyLuckyTx(
      Connection conn, long characterId, int op, int arg, long nowEpoch) throws SQLException {
    LuckyRow row = loadLuckyRow(conn, characterId);
    if (op == OP_LUCKY_EVENT_EXPIRED) {
      if (row.eventActive() != 1) {
        return new ActionResult(true, "already_expired", Map.of("EventActive", false));
      }
      exec(conn, "UPDATE e2_lucky_state SET event_active=0,updated_at=? WHERE character_id=? AND event_active=1",
          nowEpoch, characterId);
      return new ActionResult(true, "ok", Map.of("EventActive", false));
    }
    if (row.eventActive() != 1) {
      return new ActionResult(false, "event_inactive", Map.of("EventActive", false));
    }
    if (op == OP_LUCKY_CHANGE_NUMBER) {
      int num = Math.max(1, Math.min(99, arg));
      int updated = exec(conn, "UPDATE e2_lucky_state SET lucky_number=?,updated_at=? WHERE character_id=? AND event_active=1",
          num, nowEpoch, characterId);
      return updated == 1 ? new ActionResult(true, "ok", Map.of("Number", num))
          : new ActionResult(false, "event_inactive", Map.of("EventActive", false));
    }
    if (op == OP_LUCKY_DRAW || op == OP_LUCKY_DRAW_LANTERN) {
      return applyLuckyDrawTx(conn, characterId, op, row, nowEpoch);
    }
    if (op == OP_LUCKY_FIX_AFFIX || op == OP_LUCKY_REROLL_AFFIX) {
      return applyLuckyAffixTx(conn, characterId, op, row, nowEpoch);
    }
    return new ActionResult(false, "unsupported", Map.of());
  }

  private static ActionResult applyLuckyDrawTx(
      Connection conn, long characterId, int op, LuckyRow row, long nowEpoch) throws SQLException {
    boolean lantern = op == OP_LUCKY_DRAW_LANTERN;
    int draws = lantern ? row.lanternDraws() : row.drawCount();
    int maxDraws = lantern ? MAX_LANTERN_DRAWS : MAX_LUCKY_DRAWS;
    if (draws >= maxDraws) {
      return new ActionResult(false, "draw_limit_reached", Map.of("DrawCount", draws, "MaxDraws", maxDraws));
    }
    int score = lantern ? row.lanternScore() : row.score();
    if (score > MAX_SCORE_HEADROOM) {
      return new ActionResult(false, "score_overflow", Map.of());
    }
    int gain = 10 + deterministicRoll(characterId, row.drawCount() + row.lanternDraws(), op) % 90;
    String sql = lantern
        ? "UPDATE e2_lucky_state SET lantern_draws=lantern_draws+1,lantern_score=lantern_score+?,updated_at=? WHERE character_id=? AND event_active=1 AND lantern_draws<? AND lantern_score<=?"
        : "UPDATE e2_lucky_state SET draw_count=draw_count+1,score=score+?,updated_at=? WHERE character_id=? AND event_active=1 AND draw_count<? AND score<=?";
    if (exec(conn, sql, gain, nowEpoch, characterId, maxDraws, MAX_SCORE_HEADROOM) != 1) {
      return new ActionResult(false, "draw_limit_reached", Map.of("DrawCount", draws, "MaxDraws", maxDraws));
    }
    return new ActionResult(true, "ok", Map.of("Gain", gain, "Score", score + gain));
  }

  private static ActionResult applyLuckyAffixTx(
      Connection conn, long characterId, int op, LuckyRow row, long nowEpoch) throws SQLException {
    if (op == OP_LUCKY_FIX_AFFIX) {
      if (row.affixFixed() == 1) {
        return new ActionResult(false, "affix_already_fixed", Map.of("IsFixed", true, "AffixSeed", row.affixSeed()));
      }
      int nextSeed = row.affixSeed() != 0 ? row.affixSeed()
          : deterministicRoll(characterId, row.drawCount() + row.lanternDraws() + 1, op);
      int updated = exec(conn, "UPDATE e2_lucky_state SET affix_fixed=1,affix_seed=?,updated_at=? WHERE character_id=? AND event_active=1 AND affix_fixed=0",
          nextSeed, nowEpoch, characterId);
      return updated == 1 ? new ActionResult(true, "ok", Map.of("IsFixed", true, "AffixSeed", nextSeed))
          : new ActionResult(false, "affix_already_fixed", Map.of("IsFixed", true, "AffixSeed", row.affixSeed()));
    }
    int rollSeed = row.drawCount() + row.lanternDraws() + Math.abs(row.affixSeed() % 10000) + 1;
    int nextSeed = deterministicRoll(characterId, rollSeed, op);
    int updated = exec(conn, "UPDATE e2_lucky_state SET affix_fixed=0,affix_seed=?,updated_at=? WHERE character_id=? AND event_active=1",
        nextSeed, nowEpoch, characterId);
    return updated == 1 ? new ActionResult(true, "ok", Map.of("IsFixed", false, "AffixSeed", nextSeed))
        : new ActionResult(false, "event_inactive", Map.of("EventActive", false));
  }

  private static LuckyRow loadLuckyRow(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT event_active,draw_count,lantern_draws,score,lantern_score,affix_fixed,affix_seed FROM e2_lucky_state WHERE character_id=?";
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

  public static ActionResult handleSpecialAttackOp(
      Database db, long characterId, int opcode, int targetSerial, long nowEpoch)
      throws SQLException {
    if (characterId <= 0L) {
      return new ActionResult(false, "invalid_character", Map.of());
    }
    if (opcode != OP_SPECIAL_START && opcode != OP_SPECIAL_ACTIVATE && opcode != OP_SPECIAL_INACTIVATE) {
      return new ActionResult(false, "unsupported", Map.of());
    }
    if (opcode == OP_SPECIAL_START && targetSerial <= 0) {
      return new ActionResult(false, "invalid_target", Map.of());
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      if (!requireCharacterIfTablePresent(conn, characterId)) {
        return new ActionResult(false, "unknown_character", Map.of());
      }
      ensureSchema(conn);
      ActionResult gate = applySpecialAttackTx(conn, characterId, opcode, targetSerial, nowEpoch);
      if (gate != null) {
        return gate;
      }
      ActionResult result = specialAttackState(conn, characterId);
      tx.commit();
      return result;
    }
  }

  private static ActionResult applySpecialAttackTx(
      Connection conn, long characterId, int opcode, int targetSerial, long nowEpoch) throws SQLException {
    SpecialRow current = loadSpecialRow(conn, characterId);
    if (opcode == OP_SPECIAL_ACTIVATE) {
      if (current == null || (current.active() == 0 && current.targetSerial() <= 0)) {
        return new ActionResult(false, "special_not_started", Map.of());
      }
      exec(conn, "UPDATE e2_special_attack_state SET active=1,updated_at=? WHERE character_id=?", nowEpoch, characterId);
      return null;
    }
    if (opcode == OP_SPECIAL_START) {
      if (current != null && current.triggerCount() >= Integer.MAX_VALUE) {
        return new ActionResult(false, "trigger_limit_reached", Map.of());
      }
      if (current != null && current.active() == 1 && nowEpoch <= current.updatedAt()) {
        return new ActionResult(false, "special_cooldown_active", Map.of());
      }
    }
    exec(conn, "INSERT OR IGNORE INTO e2_special_attack_state(character_id,updated_at) VALUES(?,?)", characterId, nowEpoch);
    if (opcode == OP_SPECIAL_INACTIVATE) {
      exec(conn, "UPDATE e2_special_attack_state SET active=0,target_serial=0,updated_at=? WHERE character_id=?", nowEpoch, characterId);
      return null;
    }
    exec(conn, "UPDATE e2_special_attack_state SET active=1,target_serial=?,trigger_count=trigger_count+1,updated_at=? WHERE character_id=? AND trigger_count<?",
        targetSerial, nowEpoch, characterId, Integer.MAX_VALUE);
    return null;
  }

  private static SpecialRow loadSpecialRow(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT active,target_serial,trigger_count,updated_at FROM e2_special_attack_state WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new SpecialRow(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getLong(4)) : null;
      }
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

  private static ActionResult specialAttackState(Connection conn, long characterId) throws SQLException {
    String sql = "SELECT target_serial,trigger_count FROM e2_special_attack_state WHERE character_id=?";
    try (PreparedStatement query = conn.prepareStatement(sql)) {
      query.setLong(1, characterId);
      try (ResultSet state = query.executeQuery()) {
        if (!state.next()) {
          throw new SQLException("Special attack state missing after update");
        }
        return new ActionResult(true, "ok",
            Map.of("TargetSerial", state.getInt(1), "TriggerCount", state.getInt(2)));
      }
    }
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
    int len = Math.min(r.remaining(), 128);
    byte[] buf = r.bytes(len);
    return new String(buf, StandardCharsets.UTF_8).replace("\0", "").trim();
  }
}
