// 【模块职责】验证选角前全局门禁放行白名单、拦截非白名单路由及已选角正常分发。
// 【上游入口与下游输出】经真实 GameHandler.onPacket 与 FeatureCommandRouter 入口在隔离临时 SQLite 上核验。
// 【线程模型与不变量】单 JVM 嵌入式通道顺序执行；未选角会话不得进入 prepareSession 或写入 character_id=0。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时隔离数据库，不触碰正式存档或网络端口。
package org.jfzr.handler;

import static org.jfzr.handler.OpcodeCatalog.*;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class PreCharacterGateRegression {
  private static final int OP_P12_BINARY = 0xA177;
  private static final int OP_COMBAT_STATUS_BUFF = 2408;

  private PreCharacterGateRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("pre-char-gate-");
    Path dbPath = tempDir.resolve("fixture.db");
    Path resRoot = Path.of("resource-minimal").toAbsolutePath();
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", resRoot.toString());
    System.setProperty("jfzr.keepalive.enabled", "false");
    ServerConfig config = ServerConfig.load();
    try (Database db = new Database(dbPath.toString(), config.soloBalance())) {
      db.applySchema();
      bootstrapMinimalTables(db);
      try (GameContext ctx = openTestContext(config, db)) {
        var account = new AccountDao(db).findOrCreate("gate_fixture_acc", "");
        CharacterDao.Character actor =
            new CharacterDao(db).create(account.id(), 0, "GateFixtureHero", 11);
        check(actor.id() > 0, "fixture character creation failed");
        GameHandler handler = new GameHandler(ctx);
        try {
          verifyPreCharacterBlocked(ctx, handler, db, account.id());
          verifyDefenseInDepth(ctx, handler, db, account.id());
          verifyPreCharacterWhitelist(ctx, handler, account.id(), actor);
          verifyPostCharacterAllowed(ctx, handler, db, account.id(), actor);
        } finally {
          P12WaveRouter.shutdownBatchEngine(db);
        }
      }
    }
    System.out.println("PASS: PreCharacterGateRegression");
  }

  private static void bootstrapMinimalTables(Database db) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT, DefaultStage TEXT)");
      stmt.execute(
          "INSERT INTO ClassInfo(ClassType, Id, DefaultStage)"
              + " VALUES ('11', 'WARRIOR', 'FixtureStage')");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS StageInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, StageType TEXT,"
              + " DefaultSector TEXT, ClearExp INTEGER, ClearGold INTEGER)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS Quest("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS gameplay_setting(key TEXT PRIMARY KEY, value TEXT)");
      stmt.execute(
          "INSERT OR IGNORE INTO gameplay_setting(key, value) VALUES ('default_village', 'FixtureVillage')");
      stmt.execute(
          "CREATE TABLE IF NOT EXISTS class_skill("
              + "class_code TEXT, skill_id TEXT, source TEXT, sort_idx INTEGER)");
    }
  }

  private static GameContext openTestContext(ServerConfig config, Database db) throws Exception {
    var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static void verifyPreCharacterBlocked(
      GameContext ctx, GameHandler handler, Database db, long accountId) throws Exception {
    check(
        "binary".equals(GameHandler.buildRoutes().resolve(OP_P12_BINARY, true, false).name()),
        "OP_P12_BINARY must resolve to binary route");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newPreCharacterSession(channel, "pre-blocked", accountId);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);
      handler.onPacket(session, new Packet(OP_P12_BINARY, new byte[0]));
      handler.onPacket(session, new Packet(OP_STAGE_ENTER, new byte[0]));
      handler.onPacket(session, new Packet(OP_TOWN_SERVICE, new byte[0]));
      handler.onPacket(session, new Packet(OP_SYNC_PROGRESS, new byte[4]));
      handler.onPacket(session, new Packet(OP_COMBAT_STATUS_BUFF, new byte[0]));

      List<byte[]> outbound = drainOutbound(channel);
      check(outbound.isEmpty(), "blocked pre-character packets must produce zero outbound frames");
      check(!session.keepAliveStarted(), "blocked packets must not enter prepareSession");
      check(session.currentStage() == null || session.currentStage().isEmpty(),
          "blocked OP_STAGE_ENTER must not mutate currentStage");
      check(!session.villageEntry(), "blocked OP_STAGE_ENTER must not mutate villageEntry");
      check(!session.enter151Pending(), "blocked OP_STAGE_ENTER must not mutate enter151Pending");
      check(P12SocialService.currentPartyRoster(0) == null,
          "blocked P12 packet must not mutate character_id=0 roster");
      check(P12WaveRouter.batchEngineFor(db) == null,
          "blocked P12 packet must not initialize batch engine");
      check(countCharacterZeroRows(db) == 0,
          "blocked P12 packet must not write character_id=0 rows");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyDefenseInDepth(
      GameContext ctx, GameHandler handler, Database db, long accountId) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newPreCharacterSession(channel, "pre-direct", accountId);
      FeatureCommandRouter.serviceRequest(handler, session, new Packet(OP_TOWN_SERVICE, new byte[0]));
      FeatureCommandRouter.binaryRequest(
          handler, session, new Packet(OP_P12_BINARY, new byte[0]));
      FeatureCommandRouter.onSyncProgress(handler, session, new Packet(OP_SYNC_PROGRESS, new byte[4]));

      List<byte[]> outbound = drainOutbound(channel);
      check(outbound.isEmpty(), "direct FeatureCommandRouter guards must emit zero outbound frames");
      check(P12SocialService.currentPartyRoster(0) == null,
          "direct binaryRequest guard must not mutate character_id=0 roster");
      check(countCharacterZeroRows(db) == 0,
          "direct binaryRequest guard must not write character_id=0 rows");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyPreCharacterWhitelist(
      GameContext ctx, GameHandler handler, long accountId, CharacterDao.Character actor) {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newPreCharacterSession(channel, "pre-allow", accountId);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);
      handler.onPacket(session, new Packet(OP_REQUEST_SERVER_TIME, new byte[0]));
      check(session.keepAliveStarted(), "whitelisted OP_REQUEST_SERVER_TIME must reach prepareSession");
      check(!drainOutbound(channel).isEmpty(),
          "whitelisted OP_REQUEST_SERVER_TIME must emit server clock reply");

      handler.onPacket(session, new Packet(OP_LIST_PLAYERS, new byte[0]));
      check(!drainOutbound(channel).isEmpty(),
          "whitelisted OP_LIST_PLAYERS must emit role list frames");

      handler.onPacket(session, new Packet(OP_SELECT_PLAYER, encodeWString(actor.name())));
      check(session.characterId() == actor.id(),
          "whitelisted OP_SELECT_PLAYER must select fixture character");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyPostCharacterAllowed(
      GameContext ctx,
      GameHandler handler,
      Database db,
      long accountId,
      CharacterDao.Character actor) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session session = newPreCharacterSession(channel, "post-char", accountId);
      ctx.sessions().add(session);
      ctx.sessions().claimAccountOwnership(session);
      session.selectCharacter(actor);
      int charId = Math.toIntExact(actor.id());

      handler.onPacket(session, new Packet(OP_SYNC_PROGRESS, new byte[4]));
      check(session.keepAliveStarted(), "post-character OP_SYNC_PROGRESS must reach prepareSession");
      check(!drainOutbound(channel).isEmpty(),
          "post-character OP_SYNC_PROGRESS must emit sync reply");

      handler.onPacket(session, new Packet(OP_P12_BINARY, new byte[0]));
      P12WaveRouter.flushBatchEngine(db);
      check(!drainOutbound(channel).isEmpty(),
          "post-character P12 binary opcode must dispatch and reply");

      handler.onPacket(session, new Packet(OP_TOWN_SERVICE, new byte[0]));
      handler.onPacket(session, new Packet(OP_STAGE_ENTER, new byte[0]));
      handler.onPacket(session, new Packet(OP_COMBAT_STATUS_BUFF, new byte[0]));
      drainOutbound(channel);
      check(countCharacterZeroRows(db) == 0,
          "post-character traffic must not write character_id=0 rows");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static Session newPreCharacterSession(
      EmbeddedChannel channel, String id, long accountId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account("gate_fixture_acc");
    session.accountId(accountId);
    check(session.characterId() == -1, "new session must start with characterId == -1");
    return session;
  }

  private static byte[] encodeWString(String text) {
    byte[] utf16 = text.getBytes(StandardCharsets.UTF_16LE);
    ByteBuffer buf = ByteBuffer.allocate(2 + utf16.length).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort((short) text.length());
    buf.put(utf16);
    return buf.array();
  }

  private static List<byte[]> drainOutbound(EmbeddedChannel channel) {
    List<byte[]> frames = new ArrayList<>();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] bytes = new byte[buf.readableBytes()];
          buf.readBytes(bytes);
          frames.add(bytes);
        } finally {
          buf.release();
        }
      }
    }
    return frames;
  }

  private static long countCharacterZeroRows(Database db) throws Exception {
    try (var conn = db.open(); var stmt = conn.createStatement()) {
      try (var rs = stmt.executeQuery(
          "SELECT name FROM sqlite_master WHERE type='table' AND name='p12_party_roster'")) {
        if (!rs.next()) {
          return 0L;
        }
      }
      try (var rs = stmt.executeQuery(
          "SELECT count(*) FROM p12_party_roster WHERE character_id = 0")) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
