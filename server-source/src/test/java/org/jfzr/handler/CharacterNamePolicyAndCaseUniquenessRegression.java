// 【模块职责】验证共享命名策略（敏感词/NPC 忽略大小写拦截）与创角/改名/DAO/恢复全链路大小写查重契约。
// 【上游入口与下游输出】直接调用 CharacterLifecycle、CharacterDao 与 P12WaveRouter，在隔离临时 SQLite 库验证正反场景。
// 【线程模型与不变量】每次运行使用独立临时目录与 EmbeddedChannel，覆盖新建库与跳过 nocase 索引的存量冲突库。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 CharacterNamePolicy、CharacterLifecycle、CharacterDao 或改名查重后运行本回归。
package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class CharacterNamePolicyAndCaseUniquenessRegression {
  private static final int OP_CREATE_REPLY = 1230;
  private static int assertions;

  private CharacterNamePolicyAndCaseUniquenessRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("char-name-policy-reg-");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    Path dbPath = workDir.resolve("fresh.db");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty(
        "jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    try {
      try (GameContext ctx = openMinimalContext(ServerConfig.load())) {
        GameHandler game = new GameHandler(ctx);
        verifyCreationBadWordsAndNpcPolicy(ctx, game);
        verifyDaoCaseInsensitiveChecks(ctx);
      }
      verifyLegacyConflictDbRestoreAndRename(workDir);
      System.out.println(
          "{\"characterNamePolicyAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      deleteTree(workDir);
    }
  }

  private static void verifyCreationBadWordsAndNpcPolicy(GameContext ctx, GameHandler game)
      throws Exception {
    String login = "policy_acc";
    long accountId = ctx.accounts().findOrCreate(login, "").id();
    byte[] expectedNg = CreateReplyBuilder.buildNg(6);
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = new Session("policy-session", channel, Stage.GAME);
      session.account(login);
      session.accountId(accountId);

      // 1. 敏感词拦截（中英文/大小写混合）
      for (String bad : List.of("gmHero", "ADMIN01", "官方客服", "系统公告")) {
        check(!CharacterLifecycle.isValidCharacterName(bad), "bad word rejected: " + bad);
        drainPackets(channel);
        int slot = CharacterLifecycle.availableCreationSlot(game, session, login, bad, 1);
        check(slot == -1, "bad word slot == -1: " + bad);
        check(
            hasExactPayload(drainPackets(channel), OP_CREATE_REPLY, expectedNg),
            "bad word emits NG(6): " + bad);
      }
      check(countCharacters(ctx.database()) == 0, "no rows inserted after bad word rejections");

      // 2. FixedNpcInfo 表缺失时，合法名（含 _/-/日文/韩文）全部放行
      for (String good : List.of("Hero_01", "Hero-99", "剑魂01", "ヒーロー", "영웅1")) {
        check(CharacterLifecycle.isValidCharacterName(good), "valid name allowed: " + good);
        drainPackets(channel);
        int slot = CharacterLifecycle.availableCreationSlot(game, session, login, good, 1);
        check(slot >= 0, "valid name returns slot >= 0 when FixedNpcInfo absent: " + good);
        check(drainPackets(channel).isEmpty(), "valid name emits zero NG packets: " + good);
      }

      // 3. 预置 FixedNpcInfo 后拦截精确与大小写变体 NPC 重名
      try (Connection conn = ctx.database().open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE IF NOT EXISTS FixedNpcInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Name_cn TEXT)");
        st.execute("INSERT INTO FixedNpcInfo(row_id, Id, Name_cn) VALUES(1, 'NPC_FOX', '风狐导师')");
        st.execute("INSERT INTO FixedNpcInfo(row_id, Id, Name_cn) VALUES(2, 'NPC_KLARA', 'Klara')");
      }
      for (String npcName : List.of("风狐导师", "klara", "KLARA")) {
        drainPackets(channel);
        int slot = CharacterLifecycle.availableCreationSlot(game, session, login, npcName, 1);
        check(slot == -1, "NPC name rejected with slot == -1: " + npcName);
        check(
            hasExactPayload(drainPackets(channel), OP_CREATE_REPLY, expectedNg),
            "NPC name emits NG(6): " + npcName);
      }
      check(countCharacters(ctx.database()) == 0, "no rows inserted after NPC rejections");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDaoCaseInsensitiveChecks(GameContext ctx) {
    String loginA = "case_dao_a";
    String loginB = "case_dao_b";
    long accAId = ctx.accounts().findOrCreate(loginA, "").id();
    long accBId = ctx.accounts().findOrCreate(loginB, "").id();
    CharacterDao dao = ctx.characters();

    CharacterDao.Character hero = dao.create(loginA, 0, "Hero", 1, 1, null, null);
    check(hero != null, "create Hero succeeds");
    check(dao.nameExists(loginB, "hero"), "nameExists(loginB, hero) == true");
    check(dao.nameExists(loginB, "HERO"), "nameExists(loginB, HERO) == true");
    check(dao.nameExistsForAccount(accBId, "hero"), "nameExistsForAccount(accB, hero) == true");

    check(dao.markDeleted(loginA, "Hero"), "soft-delete Hero succeeds");
    check(dao.nameExists(loginA, "hero"), "same-account cooldown nameExists(loginA, hero) == true");
    check(
        dao.nameExists(" " + loginA.toUpperCase(Locale.ROOT) + " ", "HERO"),
        "same-account cooldown nameExists(UPPER+spaces, HERO) == true");
    check(
        dao.nameExistsForAccount(accAId, "hero"),
        "same-account cooldown nameExistsForAccount(accA, hero) == true");
    check(!dao.nameExists(loginB, "hero"), "other account not blocked by soft-deleted Hero");
  }

  private static void verifyLegacyConflictDbRestoreAndRename(Path workDir) throws Exception {
    Path legacyDbPath = workDir.resolve("legacy-conflict.db");
    try (Database db = new Database(legacyDbPath.toString())) {
      seedLegacyConflictDatabase(db);
      db.applySchema();
      check(!hasIndex(db, "idx_character_active_name_nocase"), "nocase index skipped on legacy DB");

      CharacterDao dao = new CharacterDao(db);
      check(dao.markDeleted("legacy_b", "legacydup"), "markDeleted legacydup succeeds");
      check(
          !dao.restore("legacy_b", "legacydup"),
          "restore(legacy_b, legacydup) blocked by active LegacyDup");
      check(
          queryString(db, "SELECT delete_at FROM game_character WHERE id = 2") != null,
          "blocked restore preserves delete_at");

      // 账号 C 持有改名卡，尝试改名为 LEGACYDUP 必须返回 ERR_DUPLICATE_NAME(3) 且不扣卡
      Session sessionC = new Session("legacy-c", null, Stage.GAME);
      sessionC.account("legacy_c");
      sessionC.characterId(3);
      Map<String, Object> dupRes = dispatchRename(db, sessionC, "LEGACYDUP");
      check(((Number) dupRes.get("Result")).intValue() == 3, "legacy rename returns ERR_DUPLICATE_NAME(3)");
      check(ticketCount(db, 3) == 1, "rejected rename preserves rename ticket");
      check(
          "OtherHero".equals(queryString(db, "SELECT name FROM game_character WHERE id = 3")),
          "rejected rename preserves character name");

      // 同一角色原地调整大小写（OtherHero -> otherhero）不被自身阻塞
      Map<String, Object> selfCaseRes = dispatchRename(db, sessionC, "otherhero");
      check(((Number) selfCaseRes.get("Result")).intValue() == 0, "self case-change rename succeeds");
      check(
          "otherhero".equals(queryString(db, "SELECT name FROM game_character WHERE id = 3")),
          "self case-change updates name to otherhero");
      check(ticketCount(db, 3) == 0, "successful self case-change consumes ticket");

      P12WaveRouter.shutdownBatchEngine(db);
    }
  }

  private static void seedLegacyConflictDatabase(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account (id INTEGER PRIMARY KEY AUTOINCREMENT, login TEXT NOT NULL UNIQUE,"
              + " password_hash TEXT NOT NULL DEFAULT '', publisher TEXT NOT NULL DEFAULT 'tencent',"
              + " banned INTEGER NOT NULL DEFAULT 0, cash_point INTEGER NOT NULL DEFAULT 0,"
              + " created_at TEXT NOT NULL DEFAULT (datetime('now')), last_login_at TEXT)");
      st.execute(
          "CREATE TABLE game_character (id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " account_id INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,"
              + " slot_index INTEGER NOT NULL, name TEXT NOT NULL, class_id INTEGER NOT NULL DEFAULT 0,"
              + " level INTEGER NOT NULL DEFAULT 1, exp INTEGER NOT NULL DEFAULT 0,"
              + " gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, raw_blob BLOB,"
              + " part_head INTEGER NOT NULL DEFAULT 0, part_upper INTEGER NOT NULL DEFAULT 0,"
              + " part_lower INTEGER NOT NULL DEFAULT 0, part_hand INTEGER NOT NULL DEFAULT 0,"
              + " part_foot INTEGER NOT NULL DEFAULT 0, part_face INTEGER NOT NULL DEFAULT 0,"
              + " part_eye INTEGER NOT NULL DEFAULT 0, color_head INTEGER NOT NULL DEFAULT 0,"
              + " color_upper INTEGER NOT NULL DEFAULT 0, color_lower INTEGER NOT NULL DEFAULT 0,"
              + " color_hand INTEGER NOT NULL DEFAULT 0, color_foot INTEGER NOT NULL DEFAULT 0,"
              + " color_face INTEGER NOT NULL DEFAULT 0, color_eye INTEGER NOT NULL DEFAULT 0,"
              + " gender INTEGER NOT NULL DEFAULT 0, delete_at TEXT,"
              + " created_at TEXT NOT NULL DEFAULT (datetime('now')),"
              + " updated_at TEXT NOT NULL DEFAULT (datetime('now')),"
              + " UNIQUE(account_id, slot_index))");
      st.execute(
          "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + " character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0,"
              + " slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, item_row_id INTEGER NOT NULL DEFAULT 0,"
              + " stack_count INTEGER NOT NULL DEFAULT 1, enhance_level INTEGER NOT NULL DEFAULT 0,"
              + " equipped INTEGER NOT NULL DEFAULT 0, item_serial INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT INTO account(id, login) VALUES (1, 'legacy_a'), (2, 'legacy_b'), (3, 'legacy_c')");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name) VALUES (1, 1, 0, 'LegacyDup')");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name) VALUES (2, 2, 0, 'legacydup')");
      st.execute("INSERT INTO game_character(id, account_id, slot_index, name) VALUES (3, 3, 0, 'OtherHero')");
      st.execute(
          "INSERT INTO character_inventory(character_id, tab, slot_index, item_id, stack_count, equipped) "
              + "VALUES (3, 0, 0, '"
              + P12TownConvenienceService.RENAME_TICKET_BIND
              + "', 1, 0)");
    }
  }

  private static Map<String, Object> dispatchRename(Database db, Session session, String newName) {
    byte[] body =
        new PacketWriter()
            .u32(0)
            .u16(0)
            .bytes(RoleListBuilder.wstr(newName))
            .u8(1)
            .toByteArray();
    int opcode = P12InventoryTransformService.OP_REQUEST_RENAME;
    List<Packet> sink = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), sink::add);
    check(handled && sink.size() == 1, "rename dispatch produced 1 S2C reply");
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.get(0).body());
  }

  private static GameContext openMinimalContext(ServerConfig config) throws Exception {
    Database database = new Database(config.databasePath(), config.soloBalance());
    try {
      database.applySchema();
      try (var input = Database.class.getResourceAsStream("/gameplay_defaults.sql");
          var connection = database.open();
          var schema = connection.createStatement()) {
        check(input != null, "missing /gameplay_defaults.sql");
        schema.executeUpdate(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        schema.execute(
            "CREATE TABLE IF NOT EXISTS ClassInfo ("
                + "Id TEXT PRIMARY KEY, ClassType INTEGER, IsCreateableClass TEXT)");
        schema.execute(
            "INSERT OR REPLACE INTO ClassInfo(Id, ClassType, IsCreateableClass) "
                + "VALUES('WARRIOR', 1, 'true')");
      }
      var constructor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      constructor.setAccessible(true);
      return constructor.newInstance(config, database);
    } catch (Exception failure) {
      database.close();
      throw failure;
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof Packet p) {
        packets.add(p);
      } else if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            int opcode = buf.getUnsignedShortLE(4);
            byte[] body = new byte[buf.readableBytes() - 6];
            buf.getBytes(6, body);
            packets.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static boolean hasExactPayload(List<Packet> packets, int opcode, byte[] expected) {
    for (Packet p : packets) {
      if (p.opcode() == opcode && Arrays.equals(p.body(), expected)) {
        return true;
      }
    }
    return false;
  }

  private static int countCharacters(Database db) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM game_character");
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static int ticketCount(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ?")) {
      ps.setInt(1, characterId);
      ps.setString(2, P12TownConvenienceService.RENAME_TICKET_BIND);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static boolean hasIndex(Database db, String indexName) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT 1 FROM sqlite_master WHERE type = 'index' AND name = ?")) {
      ps.setString(1, indexName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    assertions++;
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
