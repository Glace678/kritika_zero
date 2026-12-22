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
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.Database;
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

  public record ActionResult(boolean accepted, String reason, Map<String, Object> fields) {}
  public record ContractRow(String contractId, String kind, String status, long expiresAt) {}
  public record LuckyRankRow(int rank, long characterId, int score, int drawCount, int lastNumber) {}
  public record CardPanelState(int totalTypes, int totalCards, int pendingRedraws, List<Phase9CollectionActivities.CardRecord> cards) {}
  public record UserReportRow(long reportId, long reporterId, String targetName, int category, String status) {}
  public record CashInputRow(long inputId, long characterId, String productKey, String inputCode, int quantity, String status) {}

  private ContractAndLuckyService() {}

  public static boolean supports(int opcode) { return SUPPORTED_OPCODES.contains(opcode); }
  public static void ensureSchema(Database db) throws SQLException {
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) { ensureSchema(conn); tx.commit(); }
  }

  public static void ensureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS e2_contracts (character_id INTEGER NOT NULL,"
          + "contract_id TEXT NOT NULL, kind TEXT NOT NULL, status TEXT NOT NULL,"
          + "expires_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,"
          + "PRIMARY KEY(character_id, contract_id))");
      st.execute("CREATE TABLE IF NOT EXISTS e2_lucky_state (character_id INTEGER PRIMARY KEY,"
          + "lucky_number INTEGER NOT NULL DEFAULT 7, score INTEGER NOT NULL DEFAULT 0,"
          + "draw_count INTEGER NOT NULL DEFAULT 0, lantern_score INTEGER NOT NULL DEFAULT 0,"
          + "lantern_draws INTEGER NOT NULL DEFAULT 0, affix_fixed INTEGER NOT NULL DEFAULT 0,"
          + "affix_seed INTEGER NOT NULL DEFAULT 0, event_active INTEGER NOT NULL DEFAULT 1,"
          + "updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS e2_deadly_skill_state (character_id INTEGER PRIMARY KEY,"
          + "gauge_point INTEGER NOT NULL DEFAULT 0, max_point INTEGER NOT NULL DEFAULT 100,"
          + "mode_active INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS e2_servant_state (character_id INTEGER PRIMARY KEY,"
          + "mounted INTEGER NOT NULL DEFAULT 0, vehicle_hash INTEGER NOT NULL DEFAULT 0,"
          + "updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS e2_special_attack_state (character_id INTEGER PRIMARY KEY,"
          + "active INTEGER NOT NULL DEFAULT 0, target_serial INTEGER NOT NULL DEFAULT 0,"
          + "trigger_count INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS e2_user_reports (report_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "reporter_id INTEGER NOT NULL, target_name TEXT NOT NULL, category INTEGER NOT NULL,"
          + "reason TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL,"
          + "UNIQUE(reporter_id, target_name, category))");
      st.execute("CREATE TABLE IF NOT EXISTS e2_cash_item_inputs (input_id INTEGER PRIMARY KEY AUTOINCREMENT,"
          + "character_id INTEGER NOT NULL, product_key TEXT NOT NULL, input_code TEXT NOT NULL,"
          + "quantity INTEGER NOT NULL CHECK(quantity > 0), status TEXT NOT NULL, created_at INTEGER NOT NULL,"
          + "UNIQUE(character_id, input_code))");
    }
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
    if (characterId <= 0L || contractId == null || contractId.isBlank() || expiresAt <= nowEpoch) {
      return false;
    }
    String safeKind = kind == null || kind.isBlank() ? "CONTRACT" : kind;
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      exec(conn, "INSERT INTO e2_contracts(character_id,contract_id,kind,status,expires_at,updated_at)"
          + " VALUES(?,?,?,'ACTIVE',?,?) ON CONFLICT(character_id,contract_id) DO UPDATE SET"
          + " kind=excluded.kind,status='ACTIVE',expires_at=excluded.expires_at,updated_at=excluded.updated_at",
          characterId, contractId, safeKind, expiresAt, nowEpoch);
      tx.commit();
      return true;
    }
  }

  public static ActionResult handleContractOp(Database db, long characterId, int opcode,
      String contractId, long nowEpoch) throws SQLException {
    if (characterId <= 0L || contractId == null || contractId.isBlank()) {
      return new ActionResult(false, "invalid_contract", Map.of());
    }
    boolean isExpire = opcode == OP_CONTRACT_EXPIRED || opcode == OP_ITEM_PERIOD_EXPIRED;
    String nextStatus = isExpire ? "EXPIRED" : "REMOVED";
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      int updated = exec(conn, "UPDATE e2_contracts SET status=?,updated_at=? WHERE character_id=? AND contract_id=?",
          nextStatus, nowEpoch, characterId, contractId);
      tx.commit();
      return updated == 0 ? new ActionResult(false, "not_found", Map.of("ContractId", contractId))
          : new ActionResult(true, nextStatus, Map.of("ContractId", contractId, "Status", nextStatus));
    }
  }

  public static List<ContractRow> listContracts(Database db, long characterId, long nowEpoch)
      throws SQLException {
    try (Connection conn = db.open()) {
      if (!tableExists(conn, "e2_contracts")) { return List.of(); }
      String sql = "SELECT contract_id,kind,status,expires_at FROM e2_contracts"
          + " WHERE character_id=? ORDER BY expires_at ASC, contract_id ASC";
      List<ContractRow> out = new ArrayList<>();
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) {
            String st = rs.getString(3);
            long exp = rs.getLong(4);
            if ("ACTIVE".equals(st) && exp <= nowEpoch) { st = "EXPIRED"; }
            out.add(new ContractRow(rs.getString(1), rs.getString(2), st, exp));
          }
        }
      }
      return List.copyOf(out);
    }
  }

  public static ActionResult handleLuckyOp(
      Database db, long characterId, int opcode, int arg, long nowEpoch) throws SQLException {
    if (opcode == OP_LUCKY_RANK_INFO || opcode == OP_LUCKY_LANTERN_RANK) {
      List<LuckyRankRow> board = luckyLeaderboard(db, opcode == OP_LUCKY_LANTERN_RANK, 20);
      return new ActionResult(true, "rank", Map.of("Rows", board, "Count", board.size()));
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      exec(conn, "INSERT OR IGNORE INTO e2_lucky_state(character_id,updated_at) VALUES(?,?)", characterId, nowEpoch);
      Map<String, Object> fields = applyLuckyTx(conn, characterId, opcode, arg, nowEpoch);
      tx.commit();
      return new ActionResult(true, "ok", fields);
    }
  }

  private static Map<String, Object> applyLuckyTx(
      Connection conn, long characterId, int op, int arg, long nowEpoch) throws SQLException {
    Map<String, Object> out = new LinkedHashMap<>();
    if (op == OP_LUCKY_CHANGE_NUMBER) {
      int num = Math.max(1, Math.min(99, arg));
      exec(conn, "UPDATE e2_lucky_state SET lucky_number=?,updated_at=? WHERE character_id=?",
          num, nowEpoch, characterId);
      out.put("Number", num);
      return out;
    }
    if (op == OP_LUCKY_DRAW || op == OP_LUCKY_DRAW_LANTERN) {
      int seed = readInt(conn, "SELECT draw_count + lantern_draws FROM e2_lucky_state WHERE character_id=?", characterId);
      int gain = 10 + deterministicRoll(characterId, seed, op) % 90;
      String sql = op == OP_LUCKY_DRAW
          ? "UPDATE e2_lucky_state SET draw_count=draw_count+1,score=score+?,updated_at=? WHERE character_id=?"
          : "UPDATE e2_lucky_state SET lantern_draws=lantern_draws+1,lantern_score=lantern_score+?,updated_at=? WHERE character_id=?";
      exec(conn, sql, gain, nowEpoch, characterId);
      out.put("Gain", gain);
      out.put("Score", readInt(conn, op == OP_LUCKY_DRAW
          ? "SELECT score FROM e2_lucky_state WHERE character_id=?"
          : "SELECT lantern_score FROM e2_lucky_state WHERE character_id=?", characterId));
      return out;
    }
    if (op == OP_LUCKY_FIX_AFFIX || op == OP_LUCKY_REROLL_AFFIX) {
      int fixed = op == OP_LUCKY_FIX_AFFIX ? 1 : 0;
      int nextSeed = op == OP_LUCKY_REROLL_AFFIX ? deterministicRoll(characterId, arg, op) : arg;
      exec(conn, "UPDATE e2_lucky_state SET affix_fixed=?,affix_seed=?,updated_at=? WHERE character_id=?",
          fixed, nextSeed, nowEpoch, characterId);
      out.put("IsFixed", fixed == 1);
      out.put("AffixSeed", nextSeed);
      return out;
    }
    exec(conn, "UPDATE e2_lucky_state SET event_active=0,updated_at=? WHERE character_id=?", nowEpoch, characterId);
    out.put("EventActive", false);
    return out;
  }

  public static List<LuckyRankRow> luckyLeaderboard(Database db, boolean lantern, int limit)
      throws SQLException {
    try (Connection conn = db.open()) {
      if (!tableExists(conn, "e2_lucky_state") || limit <= 0) { return List.of(); }
      String scoreCol = lantern ? "lantern_score" : "score";
      String drawCol = lantern ? "lantern_draws" : "draw_count";
      String sql = "SELECT character_id," + scoreCol + "," + drawCol + ",lucky_number FROM e2_lucky_state"
          + " WHERE " + drawCol + ">0 ORDER BY " + scoreCol + " DESC, updated_at ASC LIMIT ?";
      List<LuckyRankRow> out = new ArrayList<>();
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setInt(1, limit);
        try (ResultSet rs = ps.executeQuery()) {
          int rank = 1;
          while (rs.next()) {
            out.add(new LuckyRankRow(rank++, rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)));
          }
        }
      }
      return List.copyOf(out);
    }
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
    if (mount && vehicleHash == 0) {
      return new ActionResult(false, "invalid_vehicle", Map.of());
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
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
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      exec(conn, "INSERT OR IGNORE INTO e2_special_attack_state(character_id,updated_at) VALUES(?,?)",
          characterId, nowEpoch);
      if (opcode == OP_SPECIAL_ACTIVATE) {
        exec(conn, "UPDATE e2_special_attack_state SET active=1,updated_at=? WHERE character_id=?",
            nowEpoch, characterId);
      } else if (opcode == OP_SPECIAL_INACTIVATE) {
        exec(conn, "UPDATE e2_special_attack_state SET active=0,target_serial=0,updated_at=? WHERE character_id=?",
            nowEpoch, characterId);
      } else {
        exec(conn, "UPDATE e2_special_attack_state SET active=1,target_serial=?,trigger_count=trigger_count+1,"
            + "updated_at=? WHERE character_id=?", targetSerial, nowEpoch, characterId);
      }
      int count = readInt(conn, "SELECT trigger_count FROM e2_special_attack_state WHERE character_id=?", characterId);
      tx.commit();
      return new ActionResult(true, "ok", Map.of("TargetSerial", targetSerial, "TriggerCount", count));
    }
  }

  public static CardPanelState queryCardPanels(Database db, long accountId) throws SQLException {
    List<Phase9CollectionActivities.CardRecord> cards = Phase9CollectionActivities.listCards(db, accountId);
    int totalCards = 0;
    for (Phase9CollectionActivities.CardRecord c : cards) { totalCards += c.count(); }
    int pending;
    try (Connection conn = db.open()) {
      pending = tableExists(conn, "account_login_redraw_card")
          ? readInt(conn, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=? AND expiration_time IS NULL", accountId)
          : 0;
    }
    return new CardPanelState(cards.size(), totalCards, pending, cards);
  }

  public static ActionResult submitUserReport(
      Database db, long reporterId, String targetName, int category, String reason, long nowEpoch)
      throws SQLException {
    if (reporterId <= 0L || targetName == null || targetName.isBlank() || reason == null || reason.isBlank()) {
      return new ActionResult(false, "invalid_report", Map.of());
    }
    String safeReason = reason.length() > 512 ? reason.substring(0, 512) : reason;
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      String sql = "INSERT OR IGNORE INTO e2_user_reports(reporter_id,target_name,category,reason,status,created_at)"
          + " VALUES(?,?,?,?,'OPEN',?)";
      int inserted;
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, reporterId); ps.setString(2, targetName.trim()); ps.setInt(3, category);
        ps.setString(4, safeReason); ps.setLong(5, nowEpoch);
        inserted = ps.executeUpdate();
      }
      tx.commit();
      return inserted == 0 ? new ActionResult(false, "duplicate_report", Map.of())
          : new ActionResult(true, "submitted", Map.of("TargetName", targetName.trim(), "Category", category));
    }
  }

  public static ActionResult submitCashItemInput(Database db, long characterId, String productKey,
      String inputCode, int quantity, long nowEpoch) throws SQLException {
    if (characterId <= 0L || productKey == null || productKey.isBlank()
        || inputCode == null || inputCode.isBlank() || quantity <= 0 || quantity > 999) {
      return new ActionResult(false, "invalid_input", Map.of());
    }
    try (Connection conn = db.open(); WriteTxn tx = new WriteTxn(conn)) {
      ensureSchema(conn);
      String sql = "INSERT OR IGNORE INTO e2_cash_item_inputs(character_id,product_key,input_code,quantity,status,created_at)"
          + " VALUES(?,?,?,?,'RECORDED',?)";
      int inserted;
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, characterId); ps.setString(2, productKey.trim()); ps.setString(3, inputCode.trim());
        ps.setInt(4, quantity); ps.setLong(5, nowEpoch);
        inserted = ps.executeUpdate();
      }
      tx.commit();
      return inserted == 0 ? new ActionResult(false, "duplicate_code", Map.of())
          : new ActionResult(true, "recorded", Map.of("ProductKey", productKey.trim(), "Quantity", quantity));
    }
  }

  public static List<UserReportRow> listReports(Database db, long reporterId) throws SQLException {
    try (Connection conn = db.open()) {
      if (!tableExists(conn, "e2_user_reports")) { return List.of(); }
      List<UserReportRow> out = new ArrayList<>();
      try (PreparedStatement ps = conn.prepareStatement("SELECT report_id,reporter_id,target_name,category,status FROM e2_user_reports WHERE reporter_id=? ORDER BY report_id")) {
        ps.setLong(1, reporterId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) { out.add(new UserReportRow(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getInt(4), rs.getString(5))); }
        }
      }
      return List.copyOf(out);
    }
  }

  public static List<CashInputRow> listCashItemInputs(Database db, long characterId) throws SQLException {
    try (Connection conn = db.open()) {
      if (!tableExists(conn, "e2_cash_item_inputs")) { return List.of(); }
      List<CashInputRow> out = new ArrayList<>();
      try (PreparedStatement ps = conn.prepareStatement("SELECT input_id,character_id,product_key,input_code,quantity,status FROM e2_cash_item_inputs WHERE character_id=? ORDER BY input_id")) {
        ps.setLong(1, characterId);
        try (ResultSet rs = ps.executeQuery()) {
          while (rs.next()) { out.add(new CashInputRow(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getInt(5), rs.getString(6))); }
        }
      }
      return List.copyOf(out);
    }
  }

  private static int exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) { ps.setObject(i + 1, args[i]); }
      return ps.executeUpdate();
    }
  }

  private static int readInt(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) { ps.setObject(i + 1, args[i]); }
      try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getInt(1) : 0; }
    }
  }

  private static boolean tableExists(Connection conn, String table) throws SQLException {
    return readInt(conn, "SELECT count(*) FROM sqlite_master WHERE type='table' AND name=?", table) == 1;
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
