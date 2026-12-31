// 【模块职责】提供独立 SQLite 成就进度/领奖引擎以及 PetitionSystem 4 项工单操作。
// 【上游入口与下游输出】可由任务、战斗结算及路由层调用；状态与发奖在同一 SQLite 事务内原子提交。
// 【线程模型与不变量】所有变更通过 WriteTxn 幂等落库，禁止重复领取成就或越权关闭他人工单。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增成就定义保持稳定键，修改工单状态须校验归属与状态机。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.util.TextSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Standalone SQLite-persisted Achievement progress/claim engine and PetitionSystem (submit, list,
 * status, close) service.
 */
public final class AchievementAndPetitionService {
  private static final Logger log = LoggerFactory.getLogger(AchievementAndPetitionService.class);
  public record AchievementDef(
      String id, String title, int targetProgress, long rewardGold, String rewardItem, int rewardQty) {}

  public record AchievementView(
      String id, String title, int progress, int target, boolean completed, boolean claimed) {}

  public record PetitionTicket(
      long id, long owner, long createdAt, String title, String content,
      int category, String status, String resolution) {}

  private static final int MAX_PETITION_TITLE_CODE_POINTS = 120;
  private static final int MAX_PETITION_TITLE_UTF8_BYTES = 360;
  private static final int MAX_PETITION_CONTENT_CODE_POINTS = 2000;
  private static final int MAX_PETITION_CONTENT_UTF8_BYTES = 6000;
  private static final int MAX_PETITION_RESOLUTION_CODE_POINTS = 500;
  private static final int MAX_PETITION_RESOLUTION_UTF8_BYTES = 1500;

  private static final String TICKET_SELECT =
      "SELECT t.id,t.owner,t.created,t.title,t.content,t.category,"
          + "COALESCE(s.status,'OPEN'),COALESCE(s.resolution,'') "
          + "FROM p9_tickets t LEFT JOIN p9_petition_status s ON s.ticket_id=t.id ";

  private static final List<AchievementDef> DEFAULT_ACHIEVEMENTS =
      List.of(
          new AchievementDef("ACH_FIRST_FISH", "初试垂钓", 1, 500L, "P9_Essence", 2),
          new AchievementDef("ACH_ANGLER_10", "垂钓达人", 10, 3000L, "P9_Essence", 5),
          new AchievementDef("ACH_FIRST_HARVEST", "家园初收", 1, 500L, "P9_Essence", 2),
          new AchievementDef("ACH_MENTOR_GRAD", "桃李满门", 1, 5000L, "P9_Essence", 10));

  private static final long PETITION_COOLDOWN_SECONDS = 60L;
  private static final int PETITION_MAX_OPEN_PER_OWNER = 20;
  private static final int PETITION_MAX_DAILY_PER_OWNER = 50;
  private static final long PETITION_DAILY_WINDOW_SECONDS = 86_400L;
  private static final WeakHashMap<Database, SchemaGate> SCHEMA_GATES = new WeakHashMap<>();

  private static final class SchemaGate {
    private volatile boolean initialized;

    void ensure(Database db) throws SQLException {
      if (initialized || db.isReadOnlySnapshot()) {
        return;
      }
      synchronized (this) {
        if (initialized) {
          return;
        }
        try (Connection conn = db.open();
            WriteTxn tx = new WriteTxn(conn)) {
          ensureSchema(conn);
          tx.commit();
        }
        initialized = true;
      }
    }
  }

  private AchievementAndPetitionService() {}

  private static void ensureSchemaOnce(Database db) throws SQLException {
    SchemaGate gate;
    synchronized (SCHEMA_GATES) {
      gate = SCHEMA_GATES.computeIfAbsent(db, ignored -> new SchemaGate());
    }
    gate.ensure(db);
  }

  public static void ensureSchema(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_achievement_def (
            achievement_id TEXT PRIMARY KEY,
            title TEXT NOT NULL,
            target_progress INTEGER NOT NULL CHECK(target_progress > 0),
            reward_gold INTEGER NOT NULL DEFAULT 0 CHECK(reward_gold >= 0),
            reward_item TEXT NOT NULL DEFAULT '',
            reward_qty INTEGER NOT NULL DEFAULT 0 CHECK(reward_qty >= 0)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p12_achievement_progress (
            character_id INTEGER NOT NULL,
            achievement_id TEXT NOT NULL,
            progress INTEGER NOT NULL DEFAULT 0 CHECK(progress >= 0),
            claimed INTEGER NOT NULL DEFAULT 0 CHECK(claimed IN (0, 1)),
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (character_id, achievement_id)
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p9_tickets (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            owner INTEGER NOT NULL,
            created INTEGER NOT NULL,
            title TEXT NOT NULL,
            content TEXT NOT NULL,
            category INTEGER NOT NULL
          )
          """);
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p9_petition_status (
            ticket_id INTEGER PRIMARY KEY,
            status TEXT NOT NULL DEFAULT 'OPEN' CHECK(status IN ('OPEN', 'IN_REVIEW', 'CLOSED')),
            resolution TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL
          )
          """);
      st.execute(
          "CREATE INDEX IF NOT EXISTS idx_p9_tickets_owner_created ON p9_tickets(owner, created)");
    }
    seedDefaults(connection);
  }

  private static void seedDefaults(Connection connection) throws SQLException {
    String sql =
        "INSERT OR IGNORE INTO p12_achievement_def"
            + "(achievement_id,title,target_progress,reward_gold,reward_item,reward_qty) "
            + "VALUES(?,?,?,?,?,?)";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (AchievementDef def : DEFAULT_ACHIEVEMENTS) {
        ps.setString(1, def.id());
        ps.setString(2, def.title());
        ps.setInt(3, def.targetProgress());
        ps.setLong(4, def.rewardGold());
        ps.setString(5, def.rewardItem());
        ps.setInt(6, def.rewardQty());
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  private static void validateDefinition(AchievementDef def) {
    if (def == null
        || isInvalidRequiredText(def.id())
        || isInvalidRequiredText(def.title())
        || def.rewardItem() == null
        || def.rewardItem().indexOf('\0') >= 0
        || def.targetProgress() <= 0
        || def.rewardGold() < 0
        || def.rewardGold() > Integer.MAX_VALUE
        || def.rewardQty() < 0
        || def.rewardItem().isBlank() != (def.rewardQty() == 0)) {
      throw new IllegalArgumentException("Invalid achievement definition");
    }
  }

  private static boolean isInvalidRequiredText(String value) {
    return value == null || value.isBlank() || value.indexOf('\0') >= 0;
  }

  private static boolean characterExists(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement("SELECT 1 FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void requireCharacterExists(Connection conn, long characterId) throws SQLException {
    if (!characterExists(conn, characterId)) {
      throw new IllegalArgumentException("Unknown character: " + characterId);
    }
  }

  public static void registerDefinition(Database db, AchievementDef def) throws Exception {
    if (db == null) {
      throw new IllegalArgumentException("Invalid achievement definition");
    }
    validateDefinition(def);
    ensureSchemaOnce(db);
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      String sql =
          "INSERT INTO p12_achievement_def(achievement_id,title,target_progress,reward_gold,reward_item,reward_qty) "
              + "VALUES(?,?,?,?,?,?) ON CONFLICT(achievement_id) DO UPDATE SET "
              + "title=excluded.title,target_progress=excluded.target_progress,"
              + "reward_gold=excluded.reward_gold,reward_item=excluded.reward_item,reward_qty=excluded.reward_qty";
      exec(conn, sql, def.id(), def.title(), def.targetProgress(),
          def.rewardGold(), def.rewardItem(), def.rewardQty());
      tx.commit();
    }
  }

  public static AchievementView recordProgress(
      Database db, long characterId, String achievementId, int delta) throws Exception {
    if (db == null || characterId <= 0 || achievementId == null || achievementId.isBlank() || delta <= 0) {
      throw new IllegalArgumentException("Invalid achievement progress update");
    }
    ensureSchemaOnce(db);
    long now = Instant.now().getEpochSecond();
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      requireCharacterExists(conn, characterId);
      AchievementDef def = loadDef(conn, achievementId);
      exec(
          conn,
          "INSERT INTO p12_achievement_progress(character_id,achievement_id,progress,claimed,updated_at) "
              + "VALUES(?,?,?,0,?) ON CONFLICT(character_id,achievement_id) DO UPDATE SET "
              + "progress=min(?,progress+excluded.progress),updated_at=excluded.updated_at",
          characterId, achievementId, Math.min(def.targetProgress(), delta), now, def.targetProgress());
      AchievementView view = loadView(conn, characterId, def);
      tx.commit();
      return view;
    }
  }

  public static List<AchievementView> listAchievements(Database db, long characterId) throws Exception {
    if (db == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid character id");
    }
    ensureSchemaOnce(db);
    try (Connection conn = db.open()) {
      List<AchievementDef> defs = listDefs(conn);
      List<AchievementView> out = new ArrayList<>(defs.size());
      for (AchievementDef def : defs) {
        out.add(loadView(conn, characterId, def));
      }
      return List.copyOf(out);
    }
  }

  public static boolean claimReward(Database db, long characterId, String achievementId)
      throws Exception {
    if (db == null || characterId <= 0 || achievementId == null || achievementId.isBlank()) {
      throw new IllegalArgumentException("Invalid achievement claim");
    }
    ensureSchemaOnce(db);
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      AchievementDef def = loadDef(conn, achievementId);
      if (!characterExists(conn, characterId)) {
        log.warn("Achievement claim rejected for missing character (characterId={}, achievementId={})",
            characterId, achievementId);
        return false;
      }
      int updated = exec(
          conn,
          "UPDATE p12_achievement_progress SET claimed=1,updated_at=? "
              + "WHERE character_id=? AND achievement_id=? AND progress>=? AND claimed=0",
          Instant.now().getEpochSecond(), characterId, achievementId, def.targetProgress());
      if (updated != 1) {
        return false;
      }
      if (def.rewardGold() > 0) {
        int goldUpdated = exec(
            conn,
            "UPDATE game_character SET gold=gold+? WHERE id=? AND gold+?<=2147483647",
            def.rewardGold(), characterId, def.rewardGold());
        if (goldUpdated != 1) {
          log.warn("Achievement gold update affected {} rows; rolling back claim (characterId={}, achievementId={})",
              goldUpdated, characterId, achievementId);
          return false;
        }
      }
      if (!def.rewardItem().isBlank() && def.rewardQty() > 0) {
        grantGoods(conn, characterId, def.rewardItem(), def.rewardQty());
      }
      tx.commit();
      return true;
    }
  }

  public static PetitionTicket submitPetition(
      Database db, long owner, String title, String content, int category) throws Exception {
    if (db == null || owner <= 0 || title == null || title.isBlank() || content == null || content.isBlank()) {
      throw new IllegalArgumentException("Invalid petition submission");
    }
    if (category < 0 || category > 100) {
      throw new IllegalArgumentException("Petition field out of bounds");
    }
    TextSanitizer.validateText(title, MAX_PETITION_TITLE_CODE_POINTS, MAX_PETITION_TITLE_UTF8_BYTES);
    TextSanitizer.validateText(
        content, MAX_PETITION_CONTENT_CODE_POINTS, MAX_PETITION_CONTENT_UTF8_BYTES, true);
    ensureSchemaOnce(db);
    String cleanTitle = title.trim();
    String cleanContent = content.trim();
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      long now = Instant.now().getEpochSecond();
      verifyPetitionOwnerAndQuota(conn, owner, now);
      exec(
          conn,
          "INSERT INTO p9_tickets(owner,created,title,content,category) VALUES(?,?,?,?,?)",
          owner,
          now,
          cleanTitle,
          cleanContent,
          category);
      long ticketId = scalar(conn, "SELECT last_insert_rowid()");
      exec(conn, "INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) VALUES(?,'OPEN','',?)",
          ticketId, now);
      tx.commit();
      return new PetitionTicket(ticketId, owner, now, cleanTitle, cleanContent, category, "OPEN", "");
    }
  }

  private static void verifyPetitionOwnerAndQuota(Connection conn, long owner, long now)
      throws SQLException {
    if (scalar(conn, "SELECT COUNT(*) FROM game_character WHERE id=?", owner) == 0) {
      throw new IllegalArgumentException("Petition owner character not found");
    }
    if (scalar(conn, "SELECT COUNT(*) FROM p9_tickets WHERE owner=? AND created>?",
            owner, now - PETITION_COOLDOWN_SECONDS) > 0) {
      throw new IllegalStateException("Petition cooldown active");
    }
    long openCount =
        scalar(
            conn,
            "SELECT COUNT(*) FROM p9_tickets t LEFT JOIN p9_petition_status s ON s.ticket_id=t.id "
                + "WHERE t.owner=? AND COALESCE(s.status,'OPEN') IN ('OPEN','IN_REVIEW')",
            owner);
    if (openCount >= PETITION_MAX_OPEN_PER_OWNER) {
      throw new IllegalStateException("Too many open petitions");
    }
    long dailyCount =
        scalar(
            conn,
            "SELECT COUNT(*) FROM p9_tickets WHERE owner=? AND created>?",
            owner,
            now - PETITION_DAILY_WINDOW_SECONDS);
    if (dailyCount >= PETITION_MAX_DAILY_PER_OWNER) {
      throw new IllegalStateException("Daily petition limit exceeded");
    }
  }

  public static List<PetitionTicket> listPetitions(Database db, long owner, boolean includeClosed)
      throws Exception {
    return listPetitions(db, owner, includeClosed, false);
  }

  public static List<PetitionTicket> listPetitions(
      Database db, long owner, boolean includeClosed, boolean isGm) throws Exception {
    if (db == null || owner < 0 || (!isGm && owner == 0)) {
      throw new IllegalArgumentException("Invalid petition owner filter");
    }
    ensureSchemaOnce(db);
    try (Connection conn = db.open()) {
      String sql = TICKET_SELECT + buildListWhere(owner, includeClosed) + " ORDER BY t.id DESC LIMIT 100";
      return queryTickets(conn, sql, owner);
    }
  }

  public static PetitionTicket getPetitionStatus(Database db, long requesterId, long ticketId, boolean isGm)
      throws Exception {
    if (db == null || ticketId <= 0 || (!isGm && requesterId <= 0)) {
      throw new IllegalArgumentException("Invalid petition status lookup");
    }
    ensureSchemaOnce(db);
    try (Connection conn = db.open()) {
      return loadAuthorizedTicket(conn, requesterId, ticketId, isGm);
    }
  }

  public static PetitionTicket closePetition(
      Database db, long requesterId, long ticketId, String resolution, boolean isGm) throws Exception {
    if (db == null || ticketId <= 0 || (!isGm && requesterId <= 0)) {
      throw new IllegalArgumentException("Invalid petition close request");
    }
    if (resolution != null && TextSanitizer.hasDisallowedCodePoint(resolution, true)) {
      throw new IllegalArgumentException("Resolution contains disallowed character");
    }
    String text = resolution == null ? "" : resolution.trim();
    TextSanitizer.validateText(
        text, MAX_PETITION_RESOLUTION_CODE_POINTS, MAX_PETITION_RESOLUTION_UTF8_BYTES, true);
    ensureSchemaOnce(db);
    try (Connection conn = db.open();
        WriteTxn tx = new WriteTxn(conn)) {
      PetitionTicket existing = loadAuthorizedTicket(conn, requesterId, ticketId, isGm);
      if ("CLOSED".equals(existing.status())) {
        return existing;
      }
      int updated =
          exec(
              conn,
              "INSERT INTO p9_petition_status(ticket_id,status,resolution,updated_at) VALUES(?,'CLOSED',?,?) "
                  + "ON CONFLICT(ticket_id) DO UPDATE SET status='CLOSED',resolution=excluded.resolution,"
                  + "updated_at=excluded.updated_at WHERE p9_petition_status.status!='CLOSED'",
              ticketId,
              text,
              Instant.now().getEpochSecond());
      if (updated == 0) {
        return loadAuthorizedTicket(conn, requesterId, ticketId, isGm);
      }
      tx.commit();
      return new PetitionTicket(
          existing.id(), existing.owner(), existing.createdAt(), existing.title(),
          existing.content(), existing.category(), "CLOSED", text);
    }
  }

  private static PetitionTicket loadAuthorizedTicket(
      Connection conn, long requesterId, long ticketId, boolean isGm) throws SQLException {
    List<PetitionTicket> rows = queryTickets(conn, TICKET_SELECT + "WHERE t.id=?", ticketId);
    if (rows.isEmpty()) {
      throw new IllegalArgumentException("Petition not found");
    }
    PetitionTicket ticket = rows.getFirst();
    if (!isGm && ticket.owner() != requesterId) {
      throw new IllegalArgumentException("Petition access denied");
    }
    return ticket;
  }

  private static String buildListWhere(long owner, boolean includeClosed) {
    if (owner > 0 && includeClosed) {
      return "WHERE t.owner=?";
    }
    if (owner > 0) {
      return "WHERE t.owner=? AND COALESCE(s.status,'OPEN')!='CLOSED'";
    }
    return includeClosed ? "" : "WHERE COALESCE(s.status,'OPEN')!='CLOSED'";
  }

  private static List<PetitionTicket> queryTickets(Connection conn, String sql, long param)
      throws SQLException {
    List<PetitionTicket> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (param > 0) {
        ps.setLong(1, param);
      }
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(readTicket(rs));
        }
      }
    }
    return List.copyOf(out);
  }

  private static PetitionTicket readTicket(ResultSet rs) throws SQLException {
    return new PetitionTicket(
        rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4),
        rs.getString(5), rs.getInt(6), rs.getString(7), rs.getString(8));
  }

  private static AchievementDef loadDef(Connection conn, String id) throws SQLException {
    String sql =
        "SELECT achievement_id,title,target_progress,reward_gold,reward_item,reward_qty "
            + "FROM p12_achievement_def WHERE achievement_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, id);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Unknown achievement: " + id);
        }
        return new AchievementDef(
            rs.getString(1), rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getString(5), rs.getInt(6));
      }
    }
  }

  private static List<AchievementDef> listDefs(Connection conn) throws SQLException {
    List<AchievementDef> out = new ArrayList<>();
    String sql =
        "SELECT achievement_id,title,target_progress,reward_gold,reward_item,reward_qty "
            + "FROM p12_achievement_def ORDER BY achievement_id";
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      while (rs.next()) {
        out.add(
            new AchievementDef(
                rs.getString(1), rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getString(5), rs.getInt(6)));
      }
    }
    return out;
  }

  private static AchievementView loadView(Connection conn, long characterId, AchievementDef def)
      throws SQLException {
    int progress = 0;
    boolean claimed = false;
    String sql =
        "SELECT progress,claimed FROM p12_achievement_progress WHERE character_id=? AND achievement_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, def.id());
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          progress = rs.getInt(1);
          claimed = rs.getInt(2) == 1;
        }
      }
    }
    return new AchievementView(
        def.id(), def.title(), progress, def.targetProgress(), progress >= def.targetProgress(), claimed);
  }

  private static void grantGoods(Connection conn, long owner, String item, int qty) throws SQLException {
    exec(
        conn,
        "CREATE TABLE IF NOT EXISTS p9_goods(owner INTEGER,item TEXT,n INTEGER CHECK(n>=0),PRIMARY KEY(owner,item))");
    exec(
        conn,
        "INSERT INTO p9_goods VALUES(?,?,?) ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
        owner, item, qty);
  }

  private static int exec(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static long scalar(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new SQLException("Expected scalar row");
        }
        return rs.getLong(1);
      }
    }
  }
}
